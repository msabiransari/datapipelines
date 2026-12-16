package co.datapipelines.promotionfixture

import co.datapipelines.dependencies.ActivationConstraints
import co.datapipelines.dependencies.Capabilities
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.DependencyProvider
import co.datapipelines.dependencies.ExactPin
import co.datapipelines.dependencies.ExtensionAdapterConfig
import co.datapipelines.dependencies.ExtensionStorageAdapterFactory
import co.datapipelines.dependencies.ExtensionStorageBridge
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GroupingPolicy
import co.datapipelines.dependencies.ImpactFacts
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.LocalRequirement
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.LookupScope
import co.datapipelines.dependencies.NodeFacts
import co.datapipelines.dependencies.ObjectAddress
import co.datapipelines.dependencies.ObjectRequest
import co.datapipelines.dependencies.Outcome
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PortableDigests
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableStoragePort
import co.datapipelines.dependencies.PromotionCapability
import co.datapipelines.dependencies.Reference
import co.datapipelines.dependencies.Relationship
import co.datapipelines.dependencies.ReleaseCapability
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.dependencies.ResolvedIdentity
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.Selector
import co.datapipelines.dependencies.SelectorKind
import co.datapipelines.dependencies.TransferClassification
import co.datapipelines.dependencies.VersionInfo
import java.nio.charset.StandardCharsets

/**
 * Immutable released definition for the synthetic rank-7 `composite_rule` promotion test family (#1290 P01a A4).
 *
 * Uses a two-component logical identity `(namespace, ruleCode)` so ambiguous delimiter pairs such as
 * `("a/b", "c")` and `("a", "b/c")` stay strictly separate under [LogicalObjectKey].
 */
data class CompositeRuleDefinition(
    val namespace: String,
    val ruleCode: String,
    val displayName: String,
    val version: Int,
    val pipelineName: String,
    val pipelineVersion: Int,
    val pipelineBodyHash: String,
    val datasourceName: String,
    val expression: String,
) {
    init {
        require(namespace.isNotBlank()) { "namespace must not be blank" }
        require(ruleCode.isNotBlank()) { "ruleCode must not be blank" }
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        require(version >= 1) { "version must be positive, got $version" }
        require(pipelineName.isNotBlank()) { "pipelineName must not be blank" }
        require(pipelineVersion >= 1) { "pipelineVersion must be positive, got $pipelineVersion" }
        require(pipelineBodyHash.isNotBlank()) { "pipelineBodyHash must not be blank" }
        require(datasourceName.isNotBlank()) { "datasourceName must not be blank" }
        require(expression.isNotBlank()) { "expression must not be blank" }
    }

    /** Unambiguous two-component logical key `(namespace, ruleCode)`. */
    val logicalKey: LogicalObjectKey get() = LogicalObjectKey.of(namespace, ruleCode)

    /** Human-readable composite label (never used as a collision-prone storage key). */
    val logicalName: String get() = "$namespace::$ruleCode"
}

/**
 * Synthetic rank-7 portable family (`composite_rule`) depending ONLY on `:modules:dependency-contract`.
 *
 * Demonstrates composite-key identity, bounded allowlisted codec rejecting local fields and unknown formats,
 * deterministic SHA-256 content digest, exact pipeline pin, target-local datasource requirement, conservative
 * impact/activation facts, and neutral [PromotableStoragePort] construction through [ExtensionStorageAdapterFactory].
 */
class CompositeRuleFamily(
    storageFactory: ExtensionStorageAdapterFactory,
) : PromotableFamily<CompositeRuleDefinition> {
    override val descriptor: PromotableFamilyDescriptor = DESCRIPTOR

    override val storage: PromotableStoragePort<CompositeRuleDefinition> =
        storageFactory.create(
            ExtensionAdapterConfig(
                conflictCode = DESCRIPTOR.errorCode("version_conflict"),
                identityOf = ::identity,
                versionOf = ::version,
                nameOf = ::name,
                displayNameOf = ::displayName,
                decode = { bytes -> decode(bytes, FORMAT_V1) },
                encode = { def -> encode(def, FORMAT_V1) },
                validate = { _, def -> validateDefinition(def) },
            ),
        )

    override fun identity(
        scope: OwnerScope,
        definition: CompositeRuleDefinition,
    ): ScopedObjectKey = ScopedObjectKey(scope, definition.logicalKey)

    override fun version(definition: CompositeRuleDefinition): Int = definition.version

    override fun name(definition: CompositeRuleDefinition): String = definition.logicalName

    override fun displayName(definition: CompositeRuleDefinition): String = definition.displayName

    override fun encode(
        definition: CompositeRuleDefinition,
        formatVersion: Int,
    ): ByteArray {
        requireFormatV1(formatVersion)
        return CompositeRuleCodec.encode(definition)
    }

    override fun decode(
        bytes: ByteArray,
        formatVersion: Int,
        limits: CodecLimits,
    ): CompositeRuleDefinition {
        requireFormatV1(formatVersion)
        return CompositeRuleCodec.decode(bytes, limits)
    }

    override fun digest(
        definition: CompositeRuleDefinition,
        formatVersion: Int,
    ): String {
        requireFormatV1(formatVersion)
        return PortableDigests.sha256Hex(CompositeRuleCodec.canonicalDigestInput(definition))
    }

    override fun pins(
        scope: OwnerScope,
        definition: CompositeRuleDefinition,
    ): List<ExactPin> =
        listOf(
            ExactPin(
                family = FamilyKey.PIPELINE,
                key = ScopedObjectKey(scope, LogicalObjectKey.of(definition.pipelineName)),
                lookupKey = definition.pipelineName,
                version = definition.pipelineVersion,
                bodyHash = definition.pipelineBodyHash,
            ),
        )

    override fun requirements(
        scope: OwnerScope,
        definition: CompositeRuleDefinition,
    ): List<LocalRequirement> =
        listOf(
            LocalRequirement(
                kind = LocalRequirement.KIND_DATASOURCE,
                name = definition.datasourceName,
            ),
        )

    override fun impact(
        scope: OwnerScope,
        definition: CompositeRuleDefinition,
    ): ImpactFacts = ImpactFacts(changedDependencies = pins(scope, definition), uncertain = true)

    override fun activation(
        scope: OwnerScope,
        definition: CompositeRuleDefinition,
    ): ActivationConstraints = ActivationConstraints.CONSERVATIVE

    private fun validateDefinition(definition: CompositeRuleDefinition) {
        require(definition.expression.length <= MAX_EXPRESSION_LENGTH) {
            "composite_rule expression exceeds $MAX_EXPRESSION_LENGTH characters"
        }
    }

    private fun requireFormatV1(formatVersion: Int) {
        require(formatVersion == FORMAT_V1) {
            "unsupported format version $formatVersion for family '${DESCRIPTOR.key}' (supported: [$FORMAT_V1])"
        }
    }

    companion object {
        const val FORMAT_V1: Int = 1
        const val RANK: Int = 7
        const val MAX_EXPRESSION_LENGTH: Int = 4096

        val KEY: FamilyKey = FamilyKey("composite_rule")

        val DESCRIPTOR: PromotableFamilyDescriptor =
            PromotableFamilyDescriptor(
                key = KEY,
                classification = TransferClassification.PORTABLE,
                capabilities = Capabilities(ReleaseCapability.ARTIFACT_RELEASE, PromotionCapability.VERSIONED_ARTIFACT),
                rank = RANK,
                label = "Composite rule",
                pluralLabel = "Composite rules",
                supportedFormatVersions = setOf(FORMAT_V1),
                errorPrefix = "composite_rule",
                supportedPinTargets = setOf(FamilyKey.PIPELINE),
                groupingPolicy = GroupingPolicy.SINGLE_OBJECT,
            )

        /** Builds the dependency-graph [FamilyDescriptor] for `composite_rule` over a neutral [ExtensionStorageBridge]. */
        fun graphDescriptor(storage: ExtensionStorageBridge): FamilyDescriptor<CompositeRuleDefinition> =
            FamilyDescriptor(
                key = KEY,
                rootSelectors = setOf(SelectorKind.EXACT_VERSION),
                capabilities = DESCRIPTOR.capabilities,
                extractorSchemaVersion = 1,
                provider = CompositeRuleGraphProvider(storage),
                safeSummary = FamilyDescriptor.NO_SAFE_SUMMARY,
            )
    }
}

/**
 * Dependency-graph provider for the synthetic rank-7 `composite_rule` family backed by [ExtensionStorageBridge].
 */
private class CompositeRuleGraphProvider(
    private val storage: ExtensionStorageBridge,
) : DependencyProvider<CompositeRuleDefinition> {
    override fun resolveMany(
        requests: List<ObjectRequest>,
        context: ResolveContext,
    ): Map<ObjectRequest, Outcome<CompositeRuleDefinition>> {
        val scope = OwnerScope.Workspace(context.workspaceId)
        return requests.associateWith { req -> resolveOne(req, scope) }
    }

    private fun resolveOne(
        req: ObjectRequest,
        scope: OwnerScope,
    ): Outcome<CompositeRuleDefinition> {
        val exact = req.selector as? Selector.ExactVersion ?: return Outcome.Unsupported
        val logical = LogicalObjectKey.decodeOrNull(req.address.lookupKey) ?: return Outcome.Missing
        val scoped = ScopedObjectKey(scope, logical)
        val bytes = storage.readReleasedBytes(scope, scoped, exact.number) ?: return Outcome.Missing
        val def = CompositeRuleCodec.decode(bytes, CodecLimits.DEFAULT)
        val storedHash = PortableDigests.sha256Hex(CompositeRuleCodec.canonicalDigestInput(def))
        val identity =
            ResolvedIdentity(
                family = CompositeRuleFamily.KEY,
                ownerScope = scope,
                stableEntityId = logical.encode(),
                artifactVersion = def.version,
            )
        val facts =
            NodeFacts(
                name = def.logicalName,
                versionInfo = VersionInfo.Artifact(def.version),
                lifecycle = Lifecycle.RELEASED,
                displayName = def.displayName,
                bodyHash = storedHash,
            )
        return Outcome.Resolved(identity, facts, def)
    }

    override fun outgoing(resolved: Outcome.Resolved<CompositeRuleDefinition>): List<Reference> {
        val def = resolved.body
        val wsScope =
            when (val owner = resolved.identity.ownerScope) {
                is OwnerScope.Workspace -> LookupScope(owner.workspaceId)
                OwnerScope.Deployment -> error("workspace scope required")
            }
        val pipelineReq =
            ObjectRequest(
                address = ObjectAddress(FamilyKey.PIPELINE, wsScope, def.pipelineName),
                selector = Selector.ExactVersion(def.pipelineVersion),
            )
        val datasourceReq =
            ObjectRequest(
                address = ObjectAddress(FamilyKey.DATASOURCE, wsScope, def.datasourceName),
                selector = Selector.Entity,
            )
        return listOf(
            Reference(pipelineReq, Relationship.PIPELINE_PIN, "/pipeline", spelledName = def.pipelineName),
            Reference(datasourceReq, Relationship.DATASOURCE, "/datasource", spelledName = def.datasourceName),
        )
    }
}

/**
 * Pure Kotlin/JDK allowlisted, depth- and byte-bounded JSON object codec for [CompositeRuleDefinition].
 * Keeps `:modules:promotion-test-family` free of Jackson, Spring, and JDBC dependencies.
 */
internal object CompositeRuleCodec {
    private val ALLOWED_FIELDS: Set<String> =
        setOf(
            "namespace",
            "rule_code",
            "display_name",
            "version",
            "pipeline_name",
            "pipeline_version",
            "pipeline_body_hash",
            "datasource_name",
            "expression",
        )

    fun encode(definition: CompositeRuleDefinition): ByteArray {
        val fields =
            listOf(
                "datasource_name" to jsonString(definition.datasourceName),
                "display_name" to jsonString(definition.displayName),
                "expression" to jsonString(definition.expression),
                "namespace" to jsonString(definition.namespace),
                "pipeline_body_hash" to jsonString(definition.pipelineBodyHash),
                "pipeline_name" to jsonString(definition.pipelineName),
                "pipeline_version" to definition.pipelineVersion.toString(),
                "rule_code" to jsonString(definition.ruleCode),
                "version" to definition.version.toString(),
            )
        val json = fields.joinToString(prefix = "{", postfix = "}", separator = ",") { (k, v) -> "\"$k\":$v" }
        return json.toByteArray(StandardCharsets.UTF_8)
    }

    fun canonicalDigestInput(definition: CompositeRuleDefinition): ByteArray {
        val canonical =
            listOf(
                "datasource_name" to jsonString(definition.datasourceName),
                "display_name" to jsonString(definition.displayName),
                "expression" to jsonString(definition.expression),
                "namespace" to jsonString(definition.namespace),
                "pipeline_body_hash" to jsonString(definition.pipelineBodyHash),
                "pipeline_name" to jsonString(definition.pipelineName),
                "pipeline_version" to definition.pipelineVersion.toString(),
                "rule_code" to jsonString(definition.ruleCode),
            ).joinToString(prefix = "{", postfix = "}", separator = ",") { (k, v) -> "\"$k\":$v" }
        return canonical.toByteArray(StandardCharsets.UTF_8)
    }

    fun decode(
        bytes: ByteArray,
        limits: CodecLimits,
    ): CompositeRuleDefinition {
        require(bytes.isNotEmpty()) { "encoded payload must not be empty" }
        require(bytes.size <= limits.maxBytes) {
            "encoded payload (${bytes.size} bytes) exceeds codec limit (${limits.maxBytes} bytes)"
        }
        require(limits.maxDepth >= 1) { "maxDepth must be positive" }
        val text = String(bytes, StandardCharsets.UTF_8)
        val parsed = FlatJsonObjectParser(text).parse()
        val unknown = parsed.keys.filter { it !in ALLOWED_FIELDS }.sorted()
        require(unknown.isEmpty()) { "undeclared payload fields rejected: ${unknown.joinToString()}" }
        return CompositeRuleDefinition(
            namespace = requireString(parsed, "namespace"),
            ruleCode = requireString(parsed, "rule_code"),
            displayName = requireString(parsed, "display_name"),
            version = requireInt(parsed, "version"),
            pipelineName = requireString(parsed, "pipeline_name"),
            pipelineVersion = requireInt(parsed, "pipeline_version"),
            pipelineBodyHash = requireString(parsed, "pipeline_body_hash"),
            datasourceName = requireString(parsed, "datasource_name"),
            expression = requireString(parsed, "expression"),
        )
    }

    private fun requireString(
        map: Map<String, Any>,
        field: String,
    ): String = (map[field] as? String)?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("missing string field '$field'")

    private fun requireInt(
        map: Map<String, Any>,
        field: String,
    ): Int = (map[field] as? Int)?.takeIf { it >= 1 } ?: throw IllegalArgumentException("missing positive int field '$field'")

    private fun jsonString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }
}

/** Strict single-level JSON object parser rejecting nested objects, duplicate keys, and trailing tokens. */
private class FlatJsonObjectParser(
    private val text: String,
) {
    private var pos = 0

    fun parse(): Map<String, Any> {
        skipWhitespace()
        expect('{')
        skipWhitespace()
        val result = linkedMapOf<String, Any>()
        if (peek() != '}') {
            while (true) {
                skipWhitespace()
                val key = readString()
                require(key !in result) { "duplicate JSON field '$key'" }
                skipWhitespace()
                expect(':')
                skipWhitespace()
                result[key] = readScalar()
                skipWhitespace()
                if (peek() == ',') {
                    pos++
                } else {
                    break
                }
            }
        }
        expect('}')
        skipWhitespace()
        require(pos == text.length) { "trailing content after JSON object at index $pos" }
        return result
    }

    private fun readScalar(): Any =
        when (peek()) {
            '"' -> readString()
            in '0'..'9' -> readPositiveInt()
            else -> throw IllegalArgumentException("unsupported JSON value at index $pos")
        }

    private fun readString(): String {
        expect('"')
        val sb = StringBuilder()
        while (pos < text.length) {
            val ch = text[pos++]
            when (ch) {
                '"' -> return sb.toString()
                '\\' -> sb.append(readEscapedChar())
                else -> sb.append(ch)
            }
        }
        throw IllegalArgumentException("unterminated JSON string")
    }

    private fun readEscapedChar(): Char {
        require(pos < text.length) { "unterminated JSON escape" }
        return when (val esc = text[pos++]) {
            '"', '\\', '/' -> esc
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            else -> throw IllegalArgumentException("unsupported JSON escape '\\$esc'")
        }
    }

    private fun readPositiveInt(): Int {
        val start = pos
        while (pos < text.length && text[pos] in '0'..'9') pos++
        val token = text.substring(start, pos)
        return token.toIntOrNull() ?: throw IllegalArgumentException("invalid integer '$token'")
    }

    private fun skipWhitespace() {
        while (pos < text.length && text[pos].isWhitespace()) pos++
    }

    private fun peek(): Char {
        require(pos < text.length) { "unexpected end of JSON at index $pos" }
        return text[pos]
    }

    private fun expect(expected: Char) {
        val actual = peek()
        require(actual == expected) { "expected '$expected' at index $pos, found '$actual'" }
        pos++
    }
}
