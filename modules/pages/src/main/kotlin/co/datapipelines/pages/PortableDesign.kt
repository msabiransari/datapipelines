package co.datapipelines.pages

import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.body.StructuredBody
import co.datapipelines.typesystem.body.StructuredBodyDecoder
import co.datapipelines.typesystem.body.StructuredBodyDecoding
import co.datapipelines.typesystem.body.StructuredBodyLimits
import co.datapipelines.typesystem.body.StructuredBodyRefusalReason
import java.security.MessageDigest

/** The workspace and physical identity are supplied by the receiver. No local grant or compiled plan travels. */
class PortableDesign private constructor(
    val kind: DesignKind,
    val version: Int,
    val name: String,
    val schemaFormat: Int,
    private val canonical: ByteArray,
    private val payload: ByteArray,
    pins: List<DesignPin>,
) {
    val pins: List<DesignPin> = java.util.List.copyOf(pins)
    val definition: ByteArray get() = canonical.copyOf()

    private fun members() = objectBody(canonical, StructuredBodyLimits(LimitSetting.MAX_DESIGN_BYTES.ceiling))

    val localRequirements: List<Pair<String, String>>
        get() {
            if (kind == DesignKind.SHAPE) return emptyList()
            val page = members()
            return buildList {
                add("site" to requireNotNull(page["site"] as? String))
                add("policy" to requireNotNull(page["access_policy"] as? String))
                val logo = page["logo"] as? Map<*, *>
                (logo?.get("site_asset") as? String)?.let { add("site_asset" to it) }
                DesignFormat.retained(kind, schemaFormat, canonical).sorted().forEach { add("catalog" to it) }
            }
        }

    fun sameBehavior(other: PortableDesign): Boolean {
        if (kind != other.kind || name != other.name || pins != other.pins) return false
        if (kind == DesignKind.SHAPE) return digest == other.digest
        return behavior(members()) == behavior(other.members())
    }

    private fun behavior(body: Map<String, Any?>): Map<String, Any?> {
        val metadata = requireNotNull(body["metadata"] as? Map<*, *>)
        return body - "title" + ("metadata" to metadata.filterKeys { it != "description" })
    }

    val digest: String = MessageDigest.getInstance("SHA-256").digest(canonical).joinToString("") { "%02x".format(it) }

    fun encode(format: Int): ByteArray {
        require(format in DesignFormat.formats.getValue(kind.name.lowercase()))
        if (format < schemaFormat) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INCOMPATIBLE, "This release needs page format 2")
        }
        return payload.copyOf()
    }

    /** Recompile with the destination's exact resolver before admitting either ordinary or staged bytes. */
    fun verify(candidate: CompileResult.Compiled) {
        require(candidate.design.kind == kind && canonical.contentEquals(candidate.design.canonical))
        require(candidate.pins == pins)
    }

    companion object {
        private const val MAX_MEMBER_LENGTH = 64
        private val PAGE_KEYS =
            setOf("name", "site", "route", "title", "metadata", "layout", "theme", "slots", "parameters", "bindings", "access_policy")
        private val SHAPE_KEYS = setOf("name", "fields", "projections")

        fun released(row: DesignVersion): PortableDesign {
            require(row.status == DesignStatus.RELEASED)
            val body = objectBody(row.canonical, StructuredBodyLimits(LimitSetting.MAX_DESIGN_BYTES.ceiling))
            val kind = row.head.address.kind
            val design = build(kind, row.version, body, row.pins, row.schemaFormat)
            require(design.name == row.head.name && design.schemaFormat == row.schemaFormat)
            return design
        }

        fun decode(
            kind: DesignKind,
            payload: ByteArray,
            format: Int,
            maxBytes: Int,
            maxDepth: Int,
        ): PortableDesign {
            require(format in DesignFormat.formats.getValue(kind.name.lowercase()))
            val root = objectBody(payload, StructuredBodyLimits(maxBytes.toLong(), maxDepth.coerceAtMost(StructuredBodyLimits.MAX_DEPTH)))
            val expected = setOf("version", "definition", "pins")
            require(root.keys == expected) {
                val member = (root.keys - expected).firstOrNull()?.take(MAX_MEMBER_LENGTH)?.filter { it.isLetterOrDigit() || it == '_' }
                "Unexpected design member: $member"
            }
            val version = Math.toIntExact(requireNotNull(root["version"] as? Long))
            val body = requireNotNull(root["definition"] as? Map<*, *>)
            val pins = requireNotNull(root["pins"] as? List<*>).map(::pin)
            return build(kind, version, body, pins, format)
        }

        private fun build(
            kind: DesignKind,
            version: Int,
            body: Map<*, *>,
            pins: List<DesignPin>,
            format: Int,
        ): PortableDesign {
            require(version in 1 until Int.MAX_VALUE)
            val name = requireNotNull(body["name"] as? String)
            require(name.isNotBlank())
            if (kind == DesignKind.PAGE) {
                require(body.keys.containsAll(PAGE_KEYS) && (body.keys - PAGE_KEYS).all { it == "logo" || it == "demo" })
            } else {
                require(body.keys == SHAPE_KEYS && pins.isEmpty())
            }
            val stored = if (body["demo"] == null) 1 else 2
            require(stored <= format)
            val canonical = canonical(body)
            require(canonical.size <= LimitSetting.MAX_DESIGN_BYTES.ceiling)
            val payload = canonical(mapOf("version" to version, "definition" to body, "pins" to pins.map(::portable)))
            return PortableDesign(kind, version, name, stored, canonical, payload, pins)
        }

        private fun canonical(value: Map<*, *>): ByteArray {
            val members = value.entries.associate { requireNotNull(it.key as? String) to it.value }
            return requireNotNull(StructuredBody.ObjectRoot(members).canonical()).toByteArray()
        }

        private fun objectBody(
            bytes: ByteArray,
            limits: StructuredBodyLimits,
        ): Map<String, Any?> {
            val decoded = StructuredBodyDecoder(limits).decode(bytes)
            require(decoded is StructuredBodyDecoding.Decoded) {
                when ((decoded as StructuredBodyDecoding.Refused).refusal.reason) {
                    StructuredBodyRefusalReason.TOO_MANY_BYTES -> "Design exceeds bytes limit"
                    StructuredBodyRefusalReason.TOO_DEEP -> "Design exceeds depth limit"
                    else -> "Invalid design body"
                }
            }
            val body = decoded.body
            return requireNotNull((body as? StructuredBody.ObjectRoot)?.members)
        }

        private fun portable(pin: DesignPin): Map<String, Any> {
            require(pin.released && pin.family in setOf("shape", "pipeline") && pin.version > 0)
            require(pin.name.isNotEmpty() && HASH.matches(pin.digest))
            return mapOf("family" to pin.family, "name" to pin.name, "version" to pin.version, "body_hash" to pin.digest)
        }

        private val HASH = Regex("[0-9a-f]{64}")

        private fun pin(raw: Any?): DesignPin {
            val fields = requireNotNull(raw as? Map<*, *>)
            require(fields.keys == setOf("family", "name", "version", "body_hash"))
            return DesignPin(
                requireNotNull(fields["family"] as? String),
                requireNotNull(fields["name"] as? String),
                Math.toIntExact(requireNotNull(fields["version"] as? Long)),
                true,
                requireNotNull(fields["body_hash"] as? String),
            )
        }
    }
}
