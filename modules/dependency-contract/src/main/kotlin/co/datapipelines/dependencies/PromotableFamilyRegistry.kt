package co.datapipelines.dependencies

/**
 * The ONE startup-validated registry of release/graph declarations and promotion family capabilities. The dependency
 * graph's [FamilyRegistry] is a projection of it ([toGraphRegistry]), never a second authority.
 *
 * Validation runs BEFORE map construction:
 * - Independent [declarations] and actual [providers] must match 1-to-1 with zero duplicates, missing or stray entries.
 * - [graphDescriptors] must also match 1-to-1 on key and capability pair (optional only for a read-only assembly).
 * - Keys and positive ranks must be unique.
 * - Capabilities, format versions, grouping policies and storage ports must match `PORTABLE` vs `LOCAL_ONLY`.
 * - Every `supportedPinTargets` entry must reference a registered `PORTABLE` family (never unregistered or `LOCAL_ONLY`).
 * - When `requireBuiltIns = true`, all eight families of [EXPECTED_BUILT_INS] must be present with their capabilities.
 * - When `requireUsableStorage = true` (production), every portable family's storage must be save-capable and every
 *   declared family must carry its graph descriptor.
 */
@Suppress("TooManyFunctions") // cohesive registry query and validation surface
class PromotableFamilyRegistry private constructor(
    private val byKey: Map<FamilyKey, PromotableFamily<*>>,
    private val descriptorsByKey: Map<FamilyKey, PromotableFamilyDescriptor>,
    private val graphByKey: Map<FamilyKey, FamilyDescriptor<*>>,
) {
    /** All registered families in ascending rank order. */
    val all: List<PromotableFamily<*>> = byKey.values.sortedBy { it.descriptor.rank }

    /** All `PORTABLE` families in ascending rank order. */
    val portable: List<PromotableFamily<*>> =
        all.filter { it.descriptor.classification == TransferClassification.PORTABLE }

    /** All `LOCAL_ONLY` families in ascending rank order. */
    val localOnly: List<PromotableFamily<*>> =
        all.filter { it.descriptor.classification == TransferClassification.LOCAL_ONLY }

    /** All registered family keys in ascending rank order. */
    val keys: Set<FamilyKey> = all.mapTo(LinkedHashSet()) { it.descriptor.key }

    /** Registered `PORTABLE` family keys in ascending rank order. */
    val portableKeys: List<FamilyKey> = portable.map { it.descriptor.key }

    /** Registered `LOCAL_ONLY` family keys in ascending rank order. */
    val localOnlyKeys: Set<FamilyKey> = localOnly.mapTo(LinkedHashSet()) { it.descriptor.key }

    operator fun get(key: FamilyKey): PromotableFamily<*>? = byKey[key]

    fun descriptor(key: FamilyKey): PromotableFamilyDescriptor? = descriptorsByKey[key]

    fun graphDescriptor(key: FamilyKey): FamilyDescriptor<*>? = graphByKey[key]

    fun isPortable(key: FamilyKey): Boolean = descriptorsByKey[key]?.classification == TransferClassification.PORTABLE

    fun isLocalOnly(key: FamilyKey): Boolean = descriptorsByKey[key]?.classification == TransferClassification.LOCAL_ONLY

    fun require(key: FamilyKey): PromotableFamily<*> = byKey[key] ?: throw IllegalArgumentException("unregistered family: '$key'")

    /** Returns the portable family for [key], refusing unregistered and `LOCAL_ONLY` keys explicitly. */
    fun requirePortable(key: FamilyKey): PromotableFamily<*> {
        val family = require(key)
        require(family.descriptor.classification == TransferClassification.PORTABLE) {
            "family '$key' is LOCAL_ONLY and cannot be selected, exported or transferred"
        }
        return family
    }

    /** Returns the positive rank of [key], throwing when unregistered. */
    fun rankOf(key: FamilyKey): Int = require(key).descriptor.rank

    /**
     * Validates that a portable pin from [from] to [to] is permitted: both must be registered `PORTABLE` families and
     * [to] must appear in [from]'s declared `supportedPinTargets`. Refuses unregistered targets and `LOCAL_ONLY` targets.
     */
    fun validatePin(
        from: FamilyKey,
        to: FamilyKey,
    ) {
        val source = requirePortable(from)
        val target = descriptorsByKey[to]
        require(target != null) { "pin target '$to' from '$from' is not a registered family" }
        require(target.classification == TransferClassification.PORTABLE) {
            "pin target '$to' from '$from' is LOCAL_ONLY and cannot be pinned as a portable dependency"
        }
        require(to in source.descriptor.supportedPinTargets) {
            "family '$from' does not support portable pins to '$to'"
        }
    }

    /** Highest common positive format version supported by this registry and [peerFormats] for [key], or null if none. */
    fun negotiateFormat(
        key: FamilyKey,
        peerFormats: Set<Int>,
    ): Int? {
        val supported = requirePortable(key).descriptor.supportedFormatVersions
        return supported.intersect(peerFormats).maxOrNull()
    }

    /** Projects the registered graph descriptors into a [FamilyRegistry] (when graph descriptors were supplied). */
    fun toGraphRegistry(): FamilyRegistry {
        require(graphByKey.isNotEmpty()) { "no graph descriptors were assembled with this registry" }
        return FamilyRegistry.assemble(graphByKey.values, descriptorsByKey.mapValues { it.value.capabilities })
    }

    companion object {
        private val ARTIFACT = Capabilities(ReleaseCapability.ARTIFACT_RELEASE, PromotionCapability.VERSIONED_ARTIFACT)

        /** The eight System families every production assembly must declare, each with its exact capability pair. */
        val EXPECTED_BUILT_INS: Map<FamilyKey, Capabilities> =
            linkedMapOf(
                FamilyKey.TEMPLATE to ARTIFACT,
                FamilyKey.PARAMETER_SET to ARTIFACT,
                FamilyKey.PIPELINE to ARTIFACT,
                FamilyKey.VISUALIZATION to ARTIFACT,
                FamilyKey.DASHBOARD to ARTIFACT,
                FamilyKey.API_ENDPOINT to ARTIFACT,
                FamilyKey.SCHEDULE to Capabilities.NONE,
                FamilyKey.DATASOURCE to Capabilities.NONE,
            )

        /**
         * Validates independent [declarations], [providers] and [graphDescriptors] before constructing maps.
         * Set [requireBuiltIns] to `true` for production assemblies so all eight built-in families are guaranteed, and
         * [requireUsableStorage] to `true` so a read-only storage port or a missing graph descriptor fails startup.
         */
        fun assemble(
            declarations: Collection<PromotableFamilyDescriptor>,
            providers: Collection<PromotableFamily<*>>,
            graphDescriptors: Collection<FamilyDescriptor<*>> = emptyList(),
            requireBuiltIns: Boolean = true,
            requireUsableStorage: Boolean = false,
        ): PromotableFamilyRegistry {
            val declKeys = checkNoDuplicateKeys("declaration", declarations.map { it.key })
            val providerKeys = checkNoDuplicateKeys("provider", providers.map { it.key })
            checkDeclaredMatchesProvided(declKeys, providerKeys)
            checkUniqueRanks(declarations)

            val declByKey = LinkedHashMap<FamilyKey, PromotableFamilyDescriptor>(declarations.size)
            declarations.forEach { declByKey[it.key] = it }

            val provByKey = LinkedHashMap<FamilyKey, PromotableFamily<*>>(providers.size)
            providers.forEach { provider ->
                val expected = declByKey.getValue(provider.descriptor.key)
                require(provider.descriptor == expected) {
                    "provider for family '${provider.descriptor.key}' disagrees with its declaration"
                }
                checkStorageConsistency(provider)
                if (requireUsableStorage) checkUsableStorage(provider)
                provByKey[provider.descriptor.key] = provider
            }

            if (requireBuiltIns) checkBuiltIns(declByKey)
            checkPinTargets(declByKey)

            val graphMap = validateGraphDescriptors(declByKey, graphDescriptors, required = requireUsableStorage)
            return PromotableFamilyRegistry(provByKey, declByKey, graphMap)
        }

        private val PromotableFamily<*>.key: FamilyKey get() = descriptor.key

        private fun checkNoDuplicateKeys(
            kind: String,
            keys: List<FamilyKey>,
        ): Set<FamilyKey> {
            val seen = LinkedHashSet<FamilyKey>(keys.size)
            val duplicates = LinkedHashSet<FamilyKey>()
            for (key in keys) {
                if (!seen.add(key)) duplicates += key
            }
            require(duplicates.isEmpty()) {
                "duplicate family $kind: ${duplicates.joinToString { it.wire }}"
            }
            return seen
        }

        private fun checkDeclaredMatchesProvided(
            declared: Set<FamilyKey>,
            provided: Set<FamilyKey>,
        ) {
            val missing = declared - provided
            require(missing.isEmpty()) {
                "declared family missing provider: ${missing.joinToString { it.wire }}"
            }
            val stray = provided - declared
            require(stray.isEmpty()) {
                "undeclared family provider: ${stray.joinToString { it.wire }}"
            }
        }

        private fun checkUniqueRanks(declarations: Collection<PromotableFamilyDescriptor>) {
            val seenRanks = HashMap<Int, FamilyKey>(declarations.size)
            for (decl in declarations) {
                val previous = seenRanks.put(decl.rank, decl.key)
                require(previous == null) {
                    "duplicate family rank ${decl.rank} shared by '${previous?.wire}' and '${decl.key.wire}'"
                }
            }
        }

        private fun checkStorageConsistency(provider: PromotableFamily<*>) {
            val desc = provider.descriptor
            when (desc.classification) {
                TransferClassification.PORTABLE -> {
                    require(provider.storage != null) {
                        "portable family '${desc.key}' must provide a non-null storage port"
                    }
                }

                TransferClassification.LOCAL_ONLY -> {
                    require(provider.storage == null) {
                        "local-only family '${desc.key}' must not provide a storage port"
                    }
                }
            }
        }

        private fun checkUsableStorage(provider: PromotableFamily<*>) {
            val desc = provider.descriptor
            if (desc.classification != TransferClassification.PORTABLE) return
            require(provider.storage?.isSaveCapable == true) {
                "portable family '${desc.key}' provides a read-only storage port: its save hooks are not wired"
            }
            require(desc.highestFormatVersion() != null) {
                "portable family '${desc.key}' declares no usable format version"
            }
        }

        private fun checkBuiltIns(declByKey: Map<FamilyKey, PromotableFamilyDescriptor>) {
            val missing = EXPECTED_BUILT_INS.keys - declByKey.keys
            require(missing.isEmpty()) {
                "missing required built-in family declarations: ${missing.joinToString { it.wire }}"
            }
            EXPECTED_BUILT_INS.forEach { (key, expectedCaps) ->
                val actual = declByKey.getValue(key)
                require(actual.capabilities == expectedCaps) {
                    "built-in family '$key' declares ${actual.capabilities}, expected $expectedCaps"
                }
                val expectedClass =
                    if (expectedCaps.promotion == PromotionCapability.VERSIONED_ARTIFACT) {
                        TransferClassification.PORTABLE
                    } else {
                        TransferClassification.LOCAL_ONLY
                    }
                require(actual.classification == expectedClass) {
                    "built-in family '$key' declares ${actual.classification}, expected $expectedClass"
                }
            }
        }

        private fun checkPinTargets(declByKey: Map<FamilyKey, PromotableFamilyDescriptor>) {
            for (decl in declByKey.values) {
                for (target in decl.supportedPinTargets) {
                    val targetDecl =
                        requireNotNull(declByKey[target]) {
                            "family '${decl.key}' declares unregistered pin target '${target.wire}'"
                        }
                    require(targetDecl.classification == TransferClassification.PORTABLE) {
                        "family '${decl.key}' declares LOCAL_ONLY pin target '${target.wire}'"
                    }
                }
            }
        }

        private fun validateGraphDescriptors(
            declByKey: Map<FamilyKey, PromotableFamilyDescriptor>,
            graphDescriptors: Collection<FamilyDescriptor<*>>,
            required: Boolean,
        ): Map<FamilyKey, FamilyDescriptor<*>> {
            if (graphDescriptors.isEmpty() && !required) return emptyMap()
            val graphKeys = checkNoDuplicateKeys("registration", graphDescriptors.map { it.key })
            val missing = declByKey.keys - graphKeys
            require(missing.isEmpty()) {
                "declared family missing graph descriptor: ${missing.joinToString { it.wire }}"
            }
            val stray = graphKeys - declByKey.keys
            require(stray.isEmpty()) {
                "undeclared graph descriptor: ${stray.joinToString { it.wire }}"
            }
            val map = LinkedHashMap<FamilyKey, FamilyDescriptor<*>>(graphDescriptors.size)
            for (descriptor in graphDescriptors) {
                val expected = declByKey.getValue(descriptor.key)
                require(descriptor.capabilities == expected.capabilities) {
                    "graph descriptor '${descriptor.key}' declares ${descriptor.capabilities}, " +
                        "expected ${expected.capabilities}"
                }
                map[descriptor.key] = descriptor
            }
            return map
        }
    }
}
