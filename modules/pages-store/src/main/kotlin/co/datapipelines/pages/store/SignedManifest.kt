package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
import org.erdtman.jcs.JsonCanonicalizer
import org.jose4j.jwa.AlgorithmConstraints
import org.jose4j.jws.AlgorithmIdentifiers
import org.jose4j.jws.JsonWebSignature
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.HexFormat
import java.util.UUID

/** One archived object of a B 328 manifest. A directory has no versions. An object store always reports a real one. */
internal data class ManifestObjectRef(
    val key: String,
    val versionId: String?,
    val sha256: String,
) {
    init {
        require(key.isNotBlank() && SHA256_HEX.matches(sha256))
        require(versionId == null || versionId.isNotBlank())
    }

    fun toMap(): Map<String, Any?> = mapOf("key" to key, "version_id" to versionId, "sha256" to sha256)
}

internal data class ManifestReceiptsSummary(
    val firstSequence: Long,
    val lastSequence: Long,
    val sha256: String,
) {
    init {
        require(firstSequence >= 0L && lastSequence >= firstSequence && SHA256_HEX.matches(sha256))
    }

    fun toMap(): Map<String, Any> =
        mapOf(
            "first_sequence" to firstSequence.toString(),
            "last_sequence" to lastSequence.toString(),
            "sha256" to sha256,
        )
}

internal data class ManifestParticipant(
    val role: String,
    val bindingId: UUID?,
    val generation: Long,
    val systemIdentifier: String,
    val timeline: Long,
    val startLsn: String,
    val endLsn: String,
    val objects: List<ManifestObjectRef>,
    val receipts: ManifestReceiptsSummary?,
) {
    init {
        require(role == "metadata" || role == "content")
        require((role == "metadata") == (bindingId == null))
        require(generation >= 0L && timeline > 0L)
        require(systemIdentifier.toULongOrNull()?.toString() == systemIdentifier && systemIdentifier != "0")
        require(Lsn.parse(endLsn) >= Lsn.parse(startLsn))
        require(objects.isNotEmpty() && objects.zipWithNext().all { (a, b) -> a.key < b.key })
    }

    fun toMap(): Map<String, Any?> =
        mapOf(
            "role" to role,
            "binding_id" to bindingId?.toString(),
            "generation" to generation.toString(),
            "system_identifier" to systemIdentifier,
            "timeline" to timeline.toString(),
            "start_lsn" to startLsn,
            "end_lsn" to endLsn,
            "objects" to objects.map { it.toMap() },
            "receipts" to (receipts?.toMap() ?: emptyList<Any>()),
        )
}

internal data class BackupManifestPayload(
    val installationId: UUID,
    val workspaceId: UUID,
    val headEpoch: Long,
    val sequence: Long,
    val operationId: UUID,
    val headDigest: String,
    val previousDigest: String?,
    val participants: List<ManifestParticipant>,
) {
    init {
        require(headEpoch >= 0L && sequence >= 0L && SHA256_HEX.matches(headDigest))
        require(previousDigest == null || SHA256_HEX.matches(previousDigest))
        require(participants.isNotEmpty())
        require(participants == sortedParticipants(participants))
    }

    fun toMap(): Map<String, Any?> =
        mapOf(
            "format" to FORMAT_V1,
            "installation_id" to installationId.toString(),
            "workspace_id" to workspaceId.toString(),
            "head_epoch" to headEpoch.toString(),
            "sequence" to sequence.toString(),
            "operation_id" to operationId.toString(),
            "head_digest" to headDigest,
            "previous_digest" to previousDigest,
            "participants" to participants.map { it.toMap() },
        )

    companion object {
        const val FORMAT_V1 = 1L

        fun sortedParticipants(items: List<ManifestParticipant>): List<ManifestParticipant> =
            items.sortedWith(compareBy<ManifestParticipant>({ it.role }, { it.bindingId?.toString().orEmpty() }))
    }
}

internal data class VerifiedManifest(
    val keyId: String,
    val jwsBytes: ByteArray,
    val jwsSha256: String,
    val payload: BackupManifestPayload,
)

internal object SignedManifest {
    private const val JWS_PART_COUNT = 3
    private val HEX = HexFormat.of()
    private val TOP_KEYS =
        setOf(
            "format",
            "installation_id",
            "workspace_id",
            "head_epoch",
            "sequence",
            "operation_id",
            "head_digest",
            "previous_digest",
            "participants",
        )
    private val PARTICIPANT_KEYS =
        setOf(
            "role",
            "binding_id",
            "generation",
            "system_identifier",
            "timeline",
            "start_lsn",
            "end_lsn",
            "objects",
            "receipts",
        )
    private val OBJECT_KEYS = setOf("key", "version_id", "sha256")
    private val RECEIPT_KEYS = setOf("first_sequence", "last_sequence", "sha256")

    fun canonicalBytes(payload: BackupManifestPayload): ByteArray = canonicalJson(payload.toMap())

    /** RFC 8785 bytes of one closed document. */
    fun canonicalJson(fields: Map<String, Any?>): ByteArray =
        JsonCanonicalizer(WitnessCoordinates.encode(fields).decodeToString()).encodedUTF8

    fun sign(
        payload: BackupManifestPayload,
        keyId: String,
        privateKey: PrivateKey,
    ): ByteArray {
        require(keyId.isNotBlank())
        val canonical = canonicalBytes(payload)
        val jws = JsonWebSignature()
        jws.algorithmHeaderValue = AlgorithmIdentifiers.EDDSA
        jws.keyIdHeaderValue = keyId
        jws.payloadBytes = canonical
        jws.key = privateKey
        return jws.compactSerialization.toByteArray(Charsets.UTF_8)
    }

    fun verify(
        jwsBytes: ByteArray,
        verificationKeys: Map<String, PublicKey>,
    ): VerifiedManifest {
        val compact = jwsBytes.toString(Charsets.UTF_8).trimEnd('\n')
        require(compact.toByteArray(Charsets.UTF_8).contentEquals(jwsBytes))
        val parts = compact.split('.')
        require(parts.size == JWS_PART_COUNT && parts.all { it.isNotEmpty() })
        val jws = JsonWebSignature()
        jws.setAlgorithmConstraints(AlgorithmConstraints(AlgorithmConstraints.ConstraintType.PERMIT, AlgorithmIdentifiers.EDDSA))
        jws.compactSerialization = compact
        require(jws.algorithmHeaderValue == AlgorithmIdentifiers.EDDSA)
        val kid = requireNotNull(jws.keyIdHeaderValue).also { require(it.isNotBlank()) }
        val publicKey = requireNotNull(verificationKeys[kid]) { "Unknown backup verification kid" }
        jws.key = publicKey
        check(jws.verifySignature()) { "Invalid EdDSA manifest signature" }
        val payloadBytes = jws.payloadBytes
        val canonicalCheck = JsonCanonicalizer(payloadBytes.decodeToString()).encodedUTF8
        check(canonicalCheck.contentEquals(payloadBytes)) { "Noncanonical RFC 8785 manifest payload" }
        val payload = decodePayload(payloadBytes)
        return VerifiedManifest(kid, jwsBytes.copyOf(), sha256Hex(jwsBytes), payload)
    }

    fun decodePrivateKey(rawBytes: ByteArray): PrivateKey {
        val der = stripPemIfPresent(rawBytes, "PRIVATE KEY")
        return KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(der))
    }

    fun decodePublicKeyBase64(encoded: String): PublicKey {
        val bytes = Base64.getDecoder().decode(encoded)
        return KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(bytes))
    }

    fun sha256Hex(bytes: ByteArray): String = HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun stripPemIfPresent(
        rawBytes: ByteArray,
        label: String,
    ): ByteArray {
        val text = rawBytes.decodeToString().trim()
        val header = "-----BEGIN $label-----"
        val footer = "-----END $label-----"
        if (!text.startsWith(header)) return rawBytes
        val body = text.removePrefix(header).removeSuffix(footer).replace(Regex("\\s+"), "")
        return Base64.getDecoder().decode(body)
    }

    private fun decodePayload(bytes: ByteArray): BackupManifestPayload {
        val root = WitnessCoordinates.document(bytes)
        require(root.keys == TOP_KEYS && root["format"] == BackupManifestPayload.FORMAT_V1)
        val prev = root["previous_digest"]
        val previousDigest =
            when (prev) {
                null -> null
                is String -> prev.also { require(SHA256_HEX.matches(it)) }
                else -> throw IllegalArgumentException("Invalid previous_digest")
            }
        val rawParticipants = requireNotNull(root["participants"] as? List<*>)
        val participants = rawParticipants.map { decodeParticipant(requireNotNull(it as? Map<*, *>)) }
        return BackupManifestPayload(
            installationId = root.uuid("installation_id"),
            workspaceId = root.uuid("workspace_id"),
            headEpoch = root.nonNegCounter("head_epoch"),
            sequence = root.nonNegCounter("sequence"),
            operationId = root.uuid("operation_id"),
            headDigest = root.text("head_digest"),
            previousDigest = previousDigest,
            participants = participants,
        )
    }

    private fun decodeParticipant(map: Map<*, *>): ManifestParticipant {
        require(map.keys == PARTICIPANT_KEYS)
        val bindingRaw = map["binding_id"]
        val bindingId = if (bindingRaw == null) null else parseCanonicalUuid(requireNotNull(bindingRaw as? String))
        val objects =
            requireNotNull(map["objects"] as? List<*>).map { entry ->
                val obj = requireNotNull(entry as? Map<*, *>)
                require(obj.keys == OBJECT_KEYS)
                val version = obj["version_id"]
                require(version == null || version is String)
                ManifestObjectRef(obj.text("key"), version, obj.text("sha256"))
            }
        val receipts = decodeReceipts(map["receipts"])
        return ManifestParticipant(
            role = map.text("role"),
            bindingId = bindingId,
            generation = map.nonNegCounter("generation"),
            systemIdentifier = map.text("system_identifier"),
            timeline = map.nonNegCounter("timeline"),
            startLsn = map.text("start_lsn"),
            endLsn = map.text("end_lsn"),
            objects = objects,
            receipts = receipts,
        )
    }

    private fun decodeReceipts(raw: Any?): ManifestReceiptsSummary? =
        when (raw) {
            is List<*> -> {
                require(raw.isEmpty())
                null
            }

            is Map<*, *> -> {
                require(raw.keys == RECEIPT_KEYS)
                ManifestReceiptsSummary(
                    firstSequence = raw.nonNegCounter("first_sequence"),
                    lastSequence = raw.nonNegCounter("last_sequence"),
                    sha256 = raw.text("sha256"),
                )
            }

            else -> {
                throw IllegalArgumentException("Invalid receipts field")
            }
        }

    private fun Map<*, *>.text(key: String): String = requireNotNull(this[key] as? String).also { require(it.isNotBlank()) }

    private fun Map<*, *>.uuid(key: String): UUID = parseCanonicalUuid(text(key))

    private fun Map<*, *>.nonNegCounter(key: String): Long {
        val raw = text(key)
        require(raw == "0" || (raw.all { it in '0'..'9' } && raw[0] != '0'))
        return raw.toLong().also { require(it >= 0L) }
    }

    private fun parseCanonicalUuid(raw: String): UUID = UUID.fromString(raw).also { require(it.toString() == raw) }
}

private val SHA256_HEX = Regex("[0-9a-f]{64}")
