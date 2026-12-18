package co.datapipelines.application.registry

import co.datapipelines.auth.business.BusinessDigestSupport
import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.ser.std.StdSerializer
import com.fasterxml.jackson.module.kotlin.kotlinModule
import java.time.Instant
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Hashes used by the registry's command receipts (#1293 round 2, R2-D9). */
object RegistryDigests {
    fun sha256Hex(value: String): String = BusinessDigestSupport.sha256Hex(value)
}

/**
 * The canonical form of a registry command (#1293 round 2, R2-D9): every property of the command value, read by
 * Jackson from the value itself so that a property added later cannot be left out, except the idempotency key and the
 * correlation id. Object keys are sorted; lists keep their order. A secret enters only as HMAC-SHA-256 under a key
 * derived for this purpose, never raw and never as a bare hash.
 */
class RegistryRequestDigester(
    hmacKey: ByteArray,
) {
    private val key: ByteArray = hmacKey.copyOf()

    init {
        require(key.size >= MIN_KEY_BYTES) { "The request digest key must have at least $MIN_KEY_BYTES bytes" }
    }

    /**
     * The 64-hex digest of [command] as [kind] on [targetId] (null for a create). [without] names fields left out: the
     * change an approval binds is the request without the approval's own id, as `#1292`'s change digest is.
     */
    fun digest(
        kind: String,
        targetId: String?,
        command: Any,
        without: Set<String> = emptySet(),
    ): String {
        val tree = canonicalTree(kind, targetId, command, without)
        return RegistryDigests.sha256Hex(CANONICAL.writeValueAsString(tree))
    }

    /** The command's canonical tree; exposed for the tests that enumerate what the digest covers. */
    internal fun canonicalTree(
        kind: String,
        targetId: String?,
        command: Any,
        without: Set<String> = emptySet(),
    ): JsonNode {
        val body = MAPPER.valueToTree<JsonNode>(command)
        require(body is ObjectNode) { "A registry command must be an object" }
        (EXCLUDED + without).forEach(body::remove)
        val root = JsonNodeFactory.instance.objectNode()
        root.put("command", kind)
        root.put("target", targetId)
        root.set<JsonNode>("request", sealSecrets(body))
        return sorted(root)
    }

    private fun sealSecrets(node: JsonNode): JsonNode {
        if (node is ObjectNode) {
            node.fieldNames().asSequence().toList().forEach { name ->
                val value = node.get(name)
                if (name in SECRET_FIELDS && value != null && !value.isNull) {
                    node.put(name, "hmac-sha256:" + hmacHex(value.asText()))
                } else if (value != null) {
                    node.set<JsonNode>(name, sealSecrets(value))
                }
            }
        } else if (node is ArrayNode) {
            for (index in 0 until node.size()) node.set(index, sealSecrets(node.get(index)))
        }
        return node
    }

    private fun hmacHex(secret: String): String {
        val mac = Mac.getInstance(HMAC_SHA256)
        mac.init(SecretKeySpec(key, HMAC_SHA256))
        return mac.doFinal(secret.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun sorted(node: JsonNode): JsonNode =
        when (node) {
            is ObjectNode -> {
                val out = JsonNodeFactory.instance.objectNode()
                node
                    .fieldNames()
                    .asSequence()
                    .sorted()
                    .forEach { out.set<JsonNode>(it, sorted(node.get(it))) }
                out
            }

            is ArrayNode -> {
                JsonNodeFactory.instance.arrayNode().also { out -> node.forEach { out.add(sorted(it)) } }
            }

            else -> {
                node
            }
        }

    override fun toString(): String = "RegistryRequestDigester(key=[redacted])"

    companion object {
        /** The label of the derived key (`JwtService.deriveSubkey`). */
        const val SUBKEY_LABEL = "dp.registry.request-digest.v1"

        /** Properties that never enter a digest: the retry identity and the request's correlation id. */
        val EXCLUDED: Set<String> = setOf("idempotencyKey", "correlationId")

        /** Properties that enter a digest only as an HMAC. */
        val SECRET_FIELDS: Set<String> = setOf("clientSecret")

        private const val MIN_KEY_BYTES = 32
        private const val HMAC_SHA256 = "HmacSHA256"

        private val MAPPER: ObjectMapper =
            JsonMapper
                .builder()
                .addModule(kotlinModule())
                .addModule(SimpleModule().addSerializer(Instant::class.java, InstantText))
                .build()

        private val CANONICAL: ObjectMapper = JsonMapper.builder().build()
    }

    private object InstantText : StdSerializer<Instant>(Instant::class.java) {
        override fun serialize(
            value: Instant,
            gen: JsonGenerator,
            provider: SerializerProvider,
        ) {
            gen.writeString(value.toString())
        }
    }
}

/** The identity key of one registry command (#1293 round 2, R2-D9): 64 hex, scoped to who asks and what. */
object RegistryIdentityKeys {
    /** System: user id, command kind, target id and the trimmed `Idempotency-Key`. */
    fun system(
        userId: UUID,
        kind: String,
        targetId: String?,
        idempotencyKey: String,
    ): String =
        RegistryDigests.sha256Hex(listOf("system", userId.toString(), kind, targetId.orEmpty(), idempotencyKey.trim()).joinToString("|"))

    /** Business: caller, client, scope kind, tenant, command kind, target id and the trimmed key (as `CommandAttempt.identityKey`). */
    @Suppress("LongParameterList")
    fun business(
        callerPrincipalId: UUID,
        clientId: UUID,
        scopeKind: String,
        tenantId: UUID?,
        kind: String,
        targetId: String?,
        idempotencyKey: String,
    ): String =
        RegistryDigests.sha256Hex(
            listOf(
                callerPrincipalId.toString(),
                clientId.toString(),
                "",
                scopeKind,
                tenantId?.toString().orEmpty(),
                kind,
                targetId.orEmpty(),
                idempotencyKey.trim(),
            ).joinToString("|"),
        )
}
