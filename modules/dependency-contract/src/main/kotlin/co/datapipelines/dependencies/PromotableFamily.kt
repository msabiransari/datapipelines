package co.datapipelines.dependencies

/** Explicit transfer classification of a registered family: never inferred by table scanning. */
enum class TransferClassification(
    val wire: String,
) {
    PORTABLE("portable"),
    LOCAL_ONLY("local_only"),
}

/** Step grouping policy for a family during promotion planning and receive validation. */
enum class GroupingPolicy(
    val wire: String,
) {
    /** One logical object per step; two objects of this family are never tied together. */
    SINGLE_OBJECT("single_object"),

    /** Strongly connected objects of this same family may travel together in one atomic step. */
    SAME_FAMILY_TIED("same_family_tied"),

    /** Non-transferable (`LOCAL_ONLY`) family with no step grouping. */
    NONE("none"),
}

/** Bounds enforced before allocation during [PromotableFamily.decode]. */
data class CodecLimits(
    val maxBytes: Int = DEFAULT_MAX_BYTES,
    val maxDepth: Int = DEFAULT_MAX_DEPTH,
    val maxComponents: Int = DEFAULT_MAX_COMPONENTS,
) {
    init {
        require(maxBytes > 0) { "maxBytes must be positive, got $maxBytes" }
        require(maxDepth > 0) { "maxDepth must be positive, got $maxDepth" }
        require(maxComponents > 0) { "maxComponents must be positive, got $maxComponents" }
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 4 * 1024 * 1024
        const val DEFAULT_MAX_DEPTH = 64
        const val DEFAULT_MAX_COMPONENTS = 16
        val DEFAULT = CodecLimits()
    }
}

/** Exact dependency pin extracted from an immutable released definition. */
data class ExactPin(
    val family: FamilyKey,
    val key: ScopedObjectKey,
    val lookupKey: String,
    val version: Int,
    val bodyHash: String,
) {
    init {
        require(lookupKey.isNotEmpty()) { "pin lookupKey must not be empty" }
        require(version >= 1) { "pin version must be positive, got $version" }
        require(bodyHash.isNotEmpty()) { "pin bodyHash must not be empty" }
    }
}

/** A logical target-local requirement (such as a datasource or lake reference) resolved on the target, never exported. */
data class LocalRequirement(
    val kind: String,
    val name: String,
) {
    init {
        require(kind.isNotBlank()) { "local requirement kind must not be blank" }
        require(name.isNotBlank()) { "local requirement name must not be blank" }
    }

    companion object {
        const val KIND_DATASOURCE = "datasource"
        const val KIND_LAKE_TABLE = "lake_table"
        const val KIND_CLIENT_CAPABILITY = "client_capability"
    }
}

/**
 * Typed authorization-impact facts reported by a family for a released definition.
 *
 * Missing evidence always maps to [uncertain] = `true`; no implicit unchanged-access result is inferred here.
 */
data class ImpactFacts(
    val bindings: List<String> = emptyList(),
    val changedDependencies: List<ExactPin> = emptyList(),
    val policyReferences: List<String> = emptyList(),
    val uncertain: Boolean = true,
    val notes: List<String> = emptyList(),
) {
    companion object {
        /** Conservative default when impact cannot be proven unchanged from the definition alone. */
        val UNCERTAIN = ImpactFacts(uncertain = true)
    }
}

/**
 * Typed activation constraints reported by a family for a released definition.
 *
 * No activation decision is made in P01a; downstream transport (#1291) and impact/activation (#1297/#1298) consume
 * these facts together with local target bindings.
 */
data class ActivationConstraints(
    val requiresApproval: Boolean = true,
    val routinePresentationOnly: Boolean = false,
    val stickyPointer: Boolean = true,
    val firstInstallSelectsHighest: Boolean = true,
    val notes: List<String> = emptyList(),
) {
    companion object {
        val CONSERVATIVE = ActivationConstraints(requiresApproval = true)
    }
}

/**
 * Declarative metadata for one registered family, validated at startup before map construction.
 *
 * Portable families declare `PORTABLE`, release+promotion capabilities, a unique positive [rank], at least one
 * positive format version in [supportedFormatVersions], a non-NONE [groupingPolicy], and registered portable
 * [supportedPinTargets]. Local-only families declare `LOCAL_ONLY`, `Capabilities.NONE`, empty format versions,
 * `GroupingPolicy.NONE`, and empty pin targets.
 */
data class PromotableFamilyDescriptor(
    val key: FamilyKey,
    val classification: TransferClassification,
    val capabilities: Capabilities,
    val rank: Int,
    val label: String,
    val pluralLabel: String,
    val supportedFormatVersions: Set<Int>,
    val errorPrefix: String,
    val supportedPinTargets: Set<FamilyKey>,
    val groupingPolicy: GroupingPolicy,
    val sidecarFields: Set<String> = emptySet(),
    val conflictErrorCode: String? = null,
    val notFoundErrorCode: String? = null,
    val checksNameHeld: Boolean = false,
    val checksPinNames: Boolean = false,
    /** Registered transport capability constraints advertised in envelope v1 inventory (e.g. endpoint methods/body modes). */
    val transportCapabilities: Map<String, Any> = emptyMap(),
) {
    init {
        require(rank >= 1) { "family $key rank must be positive, got $rank" }
        require(label.isNotBlank()) { "family $key label must not be blank" }
        require(pluralLabel.isNotBlank()) { "family $key pluralLabel must not be blank" }
        require(ERROR_PREFIX.matches(errorPrefix)) { "family $key errorPrefix must be snake_case, got '$errorPrefix'" }
        require(supportedFormatVersions.all { it >= 1 }) {
            "family $key format versions must be positive: $supportedFormatVersions"
        }
        when (classification) {
            TransferClassification.PORTABLE -> {
                require(capabilities.release == ReleaseCapability.ARTIFACT_RELEASE) {
                    "portable family $key must declare ARTIFACT_RELEASE capability"
                }
                require(capabilities.promotion == PromotionCapability.VERSIONED_ARTIFACT) {
                    "portable family $key must declare VERSIONED_ARTIFACT capability"
                }
                require(supportedFormatVersions.isNotEmpty()) {
                    "portable family $key must declare at least one positive format version"
                }
                require(groupingPolicy != GroupingPolicy.NONE) {
                    "portable family $key must declare a transfer grouping policy"
                }
            }

            TransferClassification.LOCAL_ONLY -> {
                require(capabilities == Capabilities.NONE) {
                    "local-only family $key must declare Capabilities.NONE, got $capabilities"
                }
                require(supportedFormatVersions.isEmpty()) {
                    "local-only family $key must not declare portable format versions: $supportedFormatVersions"
                }
                require(groupingPolicy == GroupingPolicy.NONE) {
                    "local-only family $key must declare GroupingPolicy.NONE, got $groupingPolicy"
                }
                require(supportedPinTargets.isEmpty()) {
                    "local-only family $key must not declare portable pin targets: $supportedPinTargets"
                }
            }
        }
    }

    /** Formats a family-prefixed error code using [errorPrefix] and [suffix]. */
    fun errorCode(suffix: String): String = "$errorPrefix.$suffix"

    /** The family's refusal of a stored version number holding other content: its declared code, else its prefixed one. */
    fun conflictCode(): String = conflictErrorCode ?: errorCode("version_conflict")

    /** Highest declared format version for this family, or null when `LOCAL_ONLY`. */
    fun highestFormatVersion(): Int? = supportedFormatVersions.maxOrNull()

    companion object {
        private val ERROR_PREFIX = Regex("[a-z][a-z0-9_]{0,63}")
    }
}

/**
 * The neutral, shared promotion family contract (design record §8, P01a #1290, consumed by #1291 and #1297).
 *
 * One explicit module contribution implements this interface per family, with [T] as the family's immutable released
 * definition type. Native domain types stay encapsulated inside each provider.
 */
@Suppress("TooManyFunctions") // frozen P01a contract surface covering identity, codec, digest, graph, impact, and activation
interface PromotableFamily<T : Any> {
    val descriptor: PromotableFamilyDescriptor

    /** Scoped logical object identity with ordered UTF-8 components (version stays a separate positive number). */
    fun identity(
        scope: OwnerScope,
        definition: T,
    ): ScopedObjectKey

    /** Positive release version number carried by [definition]. */
    fun version(definition: T): Int

    /** Logical display/lookup name of [definition]. */
    fun name(definition: T): String

    /** Human-facing display label of [definition]; defaults to [name]. */
    fun displayName(definition: T): String = name(definition)

    /** Deterministic allowlisted portable encoding of [definition] at [formatVersion]. */
    fun encode(
        definition: T,
        formatVersion: Int,
    ): ByteArray

    /** Bounded decoding of [bytes] at [formatVersion], rejecting undeclared fields, unknown versions and oversize input. */
    fun decode(
        bytes: ByteArray,
        formatVersion: Int,
        limits: CodecLimits = CodecLimits.DEFAULT,
    ): T

    /** Recomputed content digest for [definition] at [formatVersion] (legacy body_hash for built-ins, SHA-256 for new). */
    fun digest(
        definition: T,
        formatVersion: Int,
    ): String

    /** Exact portable dependency pins declared by [definition]. */
    fun pins(
        scope: OwnerScope,
        definition: T,
    ): List<ExactPin>

    /**
     * Pure body-derived dependency references extracted from [definition] with zero repository or database calls
     * (#1291 D1). Built-in families override this directly; extensions whose [pins] is already pure inherit this
     * default projection without edits.
     */
    fun declaredPins(
        scope: OwnerScope,
        definition: T,
    ): List<DeclaredPin> =
        pins(scope, definition).map { pin ->
            DeclaredPin(
                family = pin.family,
                lookupKey = pin.lookupKey,
                version = pin.version,
                directKey = null,
                assertedBodyHash = pin.bodyHash.takeUnless { it == PromotionPinResolver.UNRESOLVED_HASH },
            )
        }

    /** Logical target-local requirements (datasources, lake tables, capabilities) resolved on target, never exported. */
    fun requirements(
        scope: OwnerScope,
        definition: T,
    ): List<LocalRequirement>

    /** Neutral storage port for portable families; strictly `null` for `LOCAL_ONLY` families. */
    val storage: PromotableStoragePort<T>?

    /** Typed authorization impact facts; missing evidence reports `uncertain = true`. */
    fun impact(
        scope: OwnerScope,
        definition: T,
    ): ImpactFacts

    /** Typed activation constraints; makes no activation decision here. */
    fun activation(
        scope: OwnerScope,
        definition: T,
    ): ActivationConstraints

    /**
     * Returns `true` only when [incoming] differs from [previous] solely in descriptor-allowed presentation fields
     * (display label/description) with identical executable content, pins, scope, outputs, bindings and cache policy
     * (#1291 A4 rule 2). Conservative default is `false`.
     */
    fun isPresentationOnlyChange(
        previous: T,
        incoming: T,
    ): Boolean = false
}

/**
 * Standard non-transferable [PromotableFamily] implementation for `LOCAL_ONLY` declarations (`schedule`, `datasource`).
 * Refuses every transfer operation unconditionally while participating in the dependency graph via its `FamilyDescriptor`.
 */
class LocalOnlyPromotableFamily(
    override val descriptor: PromotableFamilyDescriptor,
) : PromotableFamily<Any> {
    init {
        require(descriptor.classification == TransferClassification.LOCAL_ONLY) {
            "LocalOnlyPromotableFamily requires LOCAL_ONLY classification, got ${descriptor.classification}"
        }
    }

    override val storage: PromotableStoragePort<Any>? get() = null

    override fun identity(
        scope: OwnerScope,
        definition: Any,
    ): ScopedObjectKey = refuse()

    override fun version(definition: Any): Int = refuse()

    override fun name(definition: Any): String = refuse()

    override fun encode(
        definition: Any,
        formatVersion: Int,
    ): ByteArray = refuse()

    override fun decode(
        bytes: ByteArray,
        formatVersion: Int,
        limits: CodecLimits,
    ): Any = refuse()

    override fun digest(
        definition: Any,
        formatVersion: Int,
    ): String = refuse()

    override fun pins(
        scope: OwnerScope,
        definition: Any,
    ): List<ExactPin> = refuse()

    override fun declaredPins(
        scope: OwnerScope,
        definition: Any,
    ): List<DeclaredPin> = refuse()

    override fun requirements(
        scope: OwnerScope,
        definition: Any,
    ): List<LocalRequirement> = refuse()

    override fun impact(
        scope: OwnerScope,
        definition: Any,
    ): ImpactFacts = ImpactFacts.UNCERTAIN

    override fun activation(
        scope: OwnerScope,
        definition: Any,
    ): ActivationConstraints = ActivationConstraints.CONSERVATIVE

    private fun refuse(): Nothing =
        throw UnsupportedOperationException("family '${descriptor.key}' is LOCAL_ONLY and cannot be exported or transferred")
}
