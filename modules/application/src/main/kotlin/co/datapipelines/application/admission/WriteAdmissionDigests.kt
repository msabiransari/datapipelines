package co.datapipelines.application.admission

import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.WriteAdmissionCommand
import java.nio.charset.StandardCharsets
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Domain-separated keyed HMAC-SHA256 digests for write fences, command identities, and command digests
 * (#1285 §A.2.2, following the V67 keyed digest pattern with a distinct deployment subkey).
 *
 * Every ordered field is encoded as length-prefixed UTF-8 with a distinct null marker byte (`0x00` for null,
 * `0x01` followed by `<byte-len>:<utf8-bytes>` for present values). Raw retry keys, payloads, and credentials
 * are never persisted.
 */
class WriteAdmissionDigests(
    key: ByteArray,
) {
    private val keySpec: SecretKeySpec

    /** Stable fingerprint of this deployment's admission subkey, used to block activation on key mismatch. */
    val keyPin: Digest32

    init {
        require(key.size >= MIN_KEY_BYTES) { "Write admission subkey must be at least $MIN_KEY_BYTES bytes" }
        keySpec = SecretKeySpec(key.copyOf(), HMAC_SHA256)
        keyPin = computeDigest(KEY_PIN_DOMAIN, listOf("v1"))
    }

    /** Verifies this digest instance matches an expected [pinnedKeyId]; returns false on mismatch. */
    fun matchesKeyPin(pinnedKeyId: Digest32): Boolean = keyPin == pinnedKeyId

    /** Returns the lowercase 64-char hex representation of [keyPin] (safe for modules without `:modules:authorization`). */
    fun keyPinHex(): String = keyPin.hex()

    /** Derives a stable, domain-separated fence key for [target]. */
    fun fenceKey(target: FenceTarget): Digest32 {
        val fields =
            buildList {
                add(target.authorityNamespace)
                add(target.dimension.wire)
                add(target.stableIds.size.toString())
                addAll(target.stableIds)
            }
        return computeDigest(FENCE_DOMAIN, fields)
    }

    /**
     * Derives the unique `command_id` binding caller kind and ID, client, effective subject, actor,
     * operation ID, and opaque retry key. Independent callers and actors occupy distinct namespaces.
     */
    fun commandId(command: WriteAdmissionCommand): Digest32 {
        val auth = command.authority
        return computeDigest(
            COMMAND_ID_DOMAIN,
            listOf(
                auth.callerKind.wire,
                auth.callerId,
                auth.clientId,
                auth.subjectId,
                auth.actorId,
                auth.operationId,
                command.retryKey,
            ),
        )
    }

    /**
     * Derives `command_digest` bound to [commandId], all immutable authority/resource/datasource/channel/
     * grant/session/scope pins, method, concrete target, canonical typed inputs, and canonical payload.
     * Excludes generated timestamps, decision ID, and volatile proofs.
     */
    fun commandDigest(
        commandId: Digest32,
        command: WriteAdmissionCommand,
    ): Digest32 {
        val auth = command.authority
        val fields =
            mutableListOf<String?>(
                commandId.hex(),
                auth.callerKind.wire,
                auth.callerId,
                auth.clientId,
                auth.subjectId,
                auth.subjectKind.wire,
                auth.acting.toString(),
                auth.actorId,
                auth.channel.wire,
                auth.audience,
                auth.scope.wire,
                auth.tenantId,
                auth.workspaceId,
                auth.resourceWorkspaceId,
                auth.datasourceId,
                auth.operationId,
                auth.version.toString(),
                auth.resourceId,
                auth.resourceVersion.toString(),
                auth.policyId,
                auth.policyVersion.toString(),
                auth.roleId,
                auth.action,
                auth.grantRevision.toString(),
                auth.sid?.toString(),
                auth.sessionRevision?.toString(),
                auth.contextRevision?.toString(),
                command.method,
                command.concreteTarget,
            )
        appendCanonical(fields, command.inputs)
        val payload = command.payload
        if (payload == null) {
            fields += PAYLOAD_ABSENT
        } else {
            fields += PAYLOAD_PRESENT
            appendCanonical(fields, payload)
        }
        return computeDigest(COMMAND_DIGEST_DOMAIN, fields)
    }

    /**
     * The same length-prefixed keyed encoding under another namespace (#1286 transitions). Only `transition-` domains
     * are accepted, so a transition digest can never equal an admission, fence or key-pin digest.
     */
    internal fun namespacedDigest(
        domain: String,
        fields: List<String?>,
    ): Digest32 {
        require(domain.startsWith(TRANSITION_DOMAIN_PREFIX)) { "Namespaced digests use the transition- domains only" }
        return computeDigest(domain, fields)
    }

    /** The canonical field encoding of [value], as the command digest appends it. */
    internal fun canonicalFields(value: CanonicalValue): List<String?> = mutableListOf<String?>().also { appendCanonical(it, value) }

    private fun appendCanonical(
        out: MutableList<String?>,
        value: CanonicalValue,
    ) {
        when (value) {
            CanonicalValue.Null -> {
                out += "type:null"
            }

            is CanonicalValue.Bool -> {
                out += "type:bool"
                out += value.value.toString()
            }

            is CanonicalValue.Integer -> {
                out += "type:int"
                out += value.value.toString()
            }

            is CanonicalValue.Decimal -> {
                out += "type:dec"
                out += value.canonicalText()
            }

            is CanonicalValue.Text -> {
                out += "type:str"
                out += value.value
            }

            is CanonicalValue.Bytes -> {
                out += "type:bytes"
                out += HexFormat.of().formatHex(value.copyBytes())
            }

            is CanonicalValue.Timestamp -> {
                out += "type:ts"
                out += value.value.toString()
            }

            is CanonicalValue.Array -> {
                out += "type:arr"
                out += value.elements.size.toString()
                for (element in value.elements) {
                    appendCanonical(out, element)
                }
            }

            is CanonicalValue.Obj -> {
                out += "type:obj"
                val sorted = value.entries.toSortedMap()
                out += sorted.size.toString()
                for ((key, entryValue) in sorted) {
                    out += key
                    appendCanonical(out, entryValue)
                }
            }
        }
    }

    private fun computeDigest(
        domain: String,
        fields: List<String?>,
    ): Digest32 {
        val mac = Mac.getInstance(HMAC_SHA256)
        mac.init(keySpec)
        updateField(mac, domain)
        for (field in fields) {
            updateField(mac, field)
        }
        return Digest32.of(mac.doFinal())
    }

    private fun updateField(
        mac: Mac,
        value: String?,
    ) {
        if (value == null) {
            mac.update(NULL_MARKER)
            return
        }
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        mac.update(PRESENT_MARKER)
        mac.update(bytes.size.toString().toByteArray(StandardCharsets.US_ASCII))
        mac.update(SEPARATOR)
        mac.update(bytes)
    }

    companion object {
        /** Distinct `JwtService.deriveSubkey` label for write admission digests (separate from V67). */
        const val SUBKEY_LABEL = "write-admission-v1"

        private const val HMAC_SHA256 = "HmacSHA256"
        private const val MIN_KEY_BYTES = 32
        private const val KEY_PIN_DOMAIN = "write-admission-key-pin-v1"
        private const val FENCE_DOMAIN = "write-fence-v1"
        private const val COMMAND_ID_DOMAIN = "write-command-id-v1"
        private const val COMMAND_DIGEST_DOMAIN = "write-command-digest-v1"
        private const val TRANSITION_DOMAIN_PREFIX = "transition-"
        private const val PAYLOAD_ABSENT = "payload:absent"
        private const val PAYLOAD_PRESENT = "payload:present"
        private val NULL_MARKER = byteArrayOf(0x00)
        private val PRESENT_MARKER = byteArrayOf(0x01)
        private val SEPARATOR = byteArrayOf(':'.code.toByte())
    }
}
