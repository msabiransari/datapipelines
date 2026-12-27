package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.dependencies.StatementBoundReached
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.application.promotion.DesignPromotableFamily
import co.datapipelines.application.promotion.PromotionPayloadJson
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.application.promotion.RegistryPromotionPinView
import co.datapipelines.dependencies.Capabilities
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.Edge
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.LayeredPromotionPinView
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.LocalRequirement
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.LookupScope
import co.datapipelines.dependencies.Node
import co.datapipelines.dependencies.ObjectAddress
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PinSendResolution
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.PromotionPinResolver
import co.datapipelines.dependencies.Relationship
import co.datapipelines.dependencies.Resolution
import co.datapipelines.dependencies.ResolvedIdentity
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.Selector
import co.datapipelines.dependencies.VersionInfo
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Bounded source reads for one promotion press, dispatched through [PromotableFamilyRegistry] and seamlessly
 * reading staged versions (`promotion_staged_version`) on intermediate hops (`A -> B -> C`) (#1291 A1/A4).
 */
class PromotionSourceReads(
    private val storedReleases: PromotionStoredReleases,
    private val walk: ReleasePlanningWalk,
    private val ceiling: StatementCeiling,
    private val transactions: TransactionOperations = TransactionOperations.withoutTransaction(),
    private val statementLimit: Duration? = null,
) {
    /** Bounded source projection for every registered portable family in rank order; [unread] ones stay empty. */
    fun projection(
        workspaceId: UUID,
        deadline: Deadline,
        progress: ReadProgress = ReadProgress.NONE,
        unread: Set<FamilyKey> = emptySet(),
    ): PromotionStoredReleases.Projection =
        storedReleases.projection(workspaceId, progress, unread) { family, read -> bounded(family, deadline, read) }

    /** The source of ONE press in [workspaceId], walked as [actor]. */
    fun forPress(
        workspaceId: UUID,
        actor: UUID,
    ): PromotionSource =
        object : PromotionSource {
            override fun exists(
                family: FamilyKey,
                name: String,
                deadline: Deadline,
            ): Boolean =
                bounded(family, deadline) {
                    storedReleases.exists(workspaceId, family, name)
                }

            override fun releases(
                family: FamilyKey,
                id: String,
                deadline: Deadline,
                progress: ReadProgress,
            ): List<SourceRelease> =
                bounded(family, deadline) {
                    storedReleases.releases(workspaceId, family, id, progress).map {
                        progress.unit()
                        SourceRelease(it.version, it.bodyHash, it.name)
                    }
                }

            override fun snapshot(
                family: FamilyKey,
                key: String,
                version: Int,
                deadline: Deadline,
            ): GraphSnapshot {
                val stagedSnap =
                    boundedNullable(family, deadline) {
                        stagedSnapshotOrNull(workspaceId, family, key, version)
                    }
                if (stagedSnap != null) return stagedSnap
                val legacy = ReleaseFamily.fromWireOrNull(family.wire)
                return if (legacy != null) {
                    walk.snapshot(ReleaseNodeIdentity(workspaceId, legacy, key, version), actor, deadline)
                } else {
                    walk.snapshot(
                        workspaceId = workspaceId,
                        family = family,
                        lookupKey = key,
                        version = version,
                        errorPrefix = errorPrefixOf(family),
                        actor = actor,
                        deadline = deadline,
                    )
                }
            }
        }

    /**
     * If `(family, key, version)` exists in `promotion_staged_version`, builds its [GraphSnapshot] directly from the
     * family's codec + `declaredPins` + `requirements` resolved against the workspace's eligible + staged view.
     */
    @Suppress("UNCHECKED_CAST")
    private fun stagedSnapshotOrNull(
        workspaceId: UUID,
        family: FamilyKey,
        lookupKey: String,
        version: Int,
    ): GraphSnapshot? {
        val stagedRepo = storedReleases.stagedVersions ?: return null
        val direct = stagedRepo.findExact(workspaceId, family, PromotionIdentities.logicalKeyOf(family, lookupKey), version)
        val record = direct ?: stagedRepo.findByName(workspaceId, family, lookupKey).firstOrNull { it.version == version } ?: return null
        val registry = storedReleases.registry
        val promotable = registry.requirePortable(family) as PromotableFamily<Any>
        val scope = OwnerScope.Workspace(workspaceId)
        val definition = promotable.decode(record.portableBytes, record.formatVersion, PromotionWireLimits.CODEC)
        val view = LayeredPromotionPinView(RegistryPromotionPinView(registry, scope), stagedRepo.toOverlayPinEntries(workspaceId))
        val lookupScope = LookupScope(workspaceId)
        val rootId = "n0"
        val nodes = mutableListOf(buildStagedRootNode(rootId, family, scope, lookupScope, lookupKey, version, record, promotable))
        val edges = mutableListOf<Edge>()
        val nextIdx =
            appendStagedPinNodes(
                rootId,
                family,
                scope,
                lookupScope,
                registry,
                view,
                promotable.declaredPins(scope, definition),
                nodes,
                edges,
                1,
            )
        appendStagedDatasourceNodes(rootId, family, lookupScope, promotable.requirements(scope, definition), nodes, edges, nextIdx)
        return GraphSnapshot(
            schemaVersion = GraphSnapshot.SCHEMA_VERSION,
            roots = listOf(rootId),
            nodes = nodes,
            edges = edges,
            diagnostics = emptyList(),
            complete = true,
            acyclic = true,
            dependencyFirst = nodes.map { it.nodeId }.reversed(),
            observedAt = Instant.now(),
            internalFingerprint = "staged-${record.bodyHash}",
        )
    }

    @Suppress("LongParameterList")
    private fun buildStagedRootNode(
        rootId: String,
        family: FamilyKey,
        scope: OwnerScope,
        lookupScope: LookupScope,
        lookupKey: String,
        version: Int,
        record: co.datapipelines.application.promotion.StagedVersionRecord,
        promotable: PromotableFamily<Any>,
    ): Node =
        Node(
            nodeId = rootId,
            identity = ResolvedIdentity(family, scope, PromotionIdentities.legacyIdOf(family, record.canonicalIdentity), version),
            requestedAddress = ObjectAddress(family, lookupScope, lookupKey),
            requestedSelector = Selector.ExactVersion(version),
            name = record.logicalName,
            displayName = record.displayName,
            subtype = null,
            versionInfo = VersionInfo.Artifact(version),
            resolution = Resolution.RESOLVED,
            lifecycle = Lifecycle.RELEASED,
            operational = null,
            capabilities = promotable.descriptor.capabilities,
            currentVersion = null,
            bodyHash = record.bodyHash,
            generation = null,
            observations = emptyList(),
        )

    @Suppress("LongParameterList")
    private fun appendStagedPinNodes(
        rootId: String,
        family: FamilyKey,
        scope: OwnerScope,
        lookupScope: LookupScope,
        registry: PromotableFamilyRegistry,
        view: LayeredPromotionPinView,
        pins: List<co.datapipelines.dependencies.DeclaredPin>,
        nodes: MutableList<Node>,
        edges: MutableList<Edge>,
        startIdx: Int,
    ): Int {
        var nextIdx = startIdx
        pins.forEach { pin ->
            val nodeId = "n${nextIdx++}"
            val resolvedKey = view.resolveIdentity(pin.family, pin.lookupKey, pin.directKey)
            val resolvedRel = resolvedKey?.let { view.findVerifiedRelease(pin.family, it, pin.version) }
            val resolved = resolvedKey != null && resolvedRel != null
            val pinLegacyId = resolvedKey?.let { PromotionIdentities.legacyIdOf(pin.family, it.key) }
            nodes +=
                Node(
                    nodeId = nodeId,
                    identity = if (resolved) ResolvedIdentity(pin.family, scope, pinLegacyId!!, pin.version) else null,
                    requestedAddress = ObjectAddress(pin.family, lookupScope, pin.lookupKey),
                    requestedSelector = Selector.ExactVersion(pin.version),
                    name = pin.lookupKey,
                    displayName = pin.lookupKey,
                    subtype = null,
                    versionInfo = if (resolved) VersionInfo.Artifact(pin.version) else null,
                    resolution = if (resolved) Resolution.RESOLVED else Resolution.MISSING,
                    lifecycle = if (resolved) Lifecycle.RELEASED else null,
                    operational = null,
                    capabilities = registry.descriptor(pin.family)?.capabilities ?: Capabilities.NONE,
                    currentVersion = null,
                    bodyHash = resolvedRel?.bodyHash,
                    generation = null,
                    observations = emptyList(),
                )
            edges +=
                Edge(
                    edgeId = "e${edges.size}",
                    fromNodeId = rootId,
                    toNodeId = nodeId,
                    relationship = Relationship.between(family, pin.family) ?: Relationship.PIPELINE_PIN,
                    sourcePath = null,
                    requestedSelector = Selector.ExactVersion(pin.version),
                    resolvedVersion = if (resolved) pin.version else null,
                    constraints = emptyList(),
                )
        }
        return nextIdx
    }

    @Suppress("LongParameterList")
    private fun appendStagedDatasourceNodes(
        rootId: String,
        family: FamilyKey,
        lookupScope: LookupScope,
        requirements: List<LocalRequirement>,
        nodes: MutableList<Node>,
        edges: MutableList<Edge>,
        startIdx: Int,
    ) {
        var nextIdx = startIdx
        requirements.filter { it.kind == LocalRequirement.KIND_DATASOURCE }.forEach { req ->
            val nodeId = "n${nextIdx++}"
            nodes +=
                Node(
                    nodeId = nodeId,
                    identity = null,
                    requestedAddress = ObjectAddress(FamilyKey.DATASOURCE, lookupScope, req.name),
                    requestedSelector = Selector.Entity,
                    name = req.name,
                    displayName = req.name,
                    subtype = null,
                    versionInfo = null,
                    resolution = Resolution.MISSING,
                    lifecycle = null,
                    operational = null,
                    capabilities = Capabilities.NONE,
                    currentVersion = null,
                    bodyHash = null,
                    generation = null,
                    observations = emptyList(),
                )
            edges +=
                Edge(
                    edgeId = "e${edges.size}",
                    fromNodeId = rootId,
                    toNodeId = nodeId,
                    relationship = Relationship.between(family, FamilyKey.DATASOURCE) ?: Relationship.DATASOURCE,
                    sourcePath = null,
                    requestedSelector = Selector.Entity,
                    resolvedVersion = null,
                    constraints = emptyList(),
                )
        }
    }

    private fun errorPrefixOf(family: FamilyKey): String = PromotionFamilies.errorPrefix(family, storedReleases.registry)

    private fun <T : Any> bounded(
        family: FamilyKey,
        deadline: Deadline,
        read: () -> T,
    ): T = checkNotNull(boundedNullable(family, deadline, read)) { "a planner read answers a value" }

    @Suppress("ThrowsCount")
    private fun <T : Any> boundedNullable(
        family: FamilyKey,
        deadline: Deadline,
        read: () -> T?,
    ): T? {
        if (deadline.expired()) throw DeadlineExceeded(family)
        val bound = statementLimit?.let(deadline::withStatementLimit) ?: deadline
        val value =
            try {
                transactions.execute { ceiling.within(bound::statementBound, read) }
            } catch (reached: StatementBoundReached) {
                val ended = DeadlineExceeded(family).apply { initCause(reached) }
                throw if (deadline.expired()) {
                    ended
                } else {
                    ReleasePlanningWalk.metadataUnavailable(errorPrefixOf(family), ended)
                }
            }
        if (deadline.expired()) throw DeadlineExceeded(family)
        return value
    }
}

/**
 * Builds envelope v1 [PromotionWire.StepEntry] payloads for ANY registered portable family directly through its
 * registered codec and storage port (including onward re-encoding from `promotion_staged_version`, #1291 A1/A4).
 */
class PromotionStepPayloads(
    private val registry: PromotableFamilyRegistry,
    private val stagedVersions: PromotionStagedVersionRepository? = null,
) {
    /** Reads the released or staged definition of `(family, key, version)` for sender exposure comparison. */
    fun readDefinition(
        workspaceId: UUID,
        family: FamilyKey,
        key: LogicalObjectKey,
        version: Int,
    ): Any? = readTypedDefinition(registry.requirePortable(family), workspaceId, key, version)

    /** Builds one envelope v1 [PromotionWire.StepEntry] at [formatVersion], re-encoding solely via the family codec. */
    fun stepEntryOf(
        workspaceId: UUID,
        family: FamilyKey,
        release: PlannedRelease,
        formatVersion: Int,
    ): PromotionWire.StepEntry {
        val promotable = registry.requirePortable(family)
        return buildStepEntry(promotable, workspaceId, release, formatVersion)
            ?: throw PromotionFamilies.notFound(family, "${release.name}@${release.version}", registry)
    }

    /** In-process helper building a [GenericPromotionStep] for unit/extension harnesses. */
    fun stepOf(
        workspaceId: UUID,
        workspaceName: String,
        sourceEnv: String,
        runId: String,
        step: PlannedStep,
    ): GenericPromotionStep {
        val entries = step.releases.map { genericEntryOf(workspaceId, step.family, it) }
        return GenericPromotionStep(sourceEnv, workspaceName, runId, step.family, entries.first().formatVersion, entries)
    }

    /** Builds a [GenericStepEntry] for [release] of [family]. */
    fun genericEntryOf(
        workspaceId: UUID,
        family: FamilyKey,
        release: PlannedRelease,
    ): GenericStepEntry =
        encodedGeneric(registry.requirePortable(family), workspaceId, release)
            ?: throw PromotionFamilies.notFound(family, "${release.name}@${release.version}", registry)

    private fun <T : Any> readTypedDefinition(
        family: PromotableFamily<T>,
        workspaceId: UUID,
        key: LogicalObjectKey,
        version: Int,
    ): T? {
        val scope = OwnerScope.Workspace(workspaceId)
        val live = checkNotNull(family.storage).readReleased(scope, ScopedObjectKey(scope, key), version)
        if (live != null) return live
        val staged = stagedVersions?.findExact(workspaceId, family.descriptor.key, key, version) ?: return null
        return family.decode(staged.portableBytes, staged.formatVersion, PromotionWireLimits.CODEC)
    }

    private fun <T : Any> buildStepEntry(
        family: PromotableFamily<T>,
        workspaceId: UUID,
        release: PlannedRelease,
        formatVersion: Int,
    ): PromotionWire.StepEntry? {
        val scope = OwnerScope.Workspace(workspaceId)
        val key = PromotionIdentities.logicalKeyOf(family.descriptor.key, release.id)
        val stored = readTypedDefinition(family, workspaceId, key, release.version) ?: return null
        if (family is DesignPromotableFamily) {
            val overlay = stagedVersions?.let { StagedDesignPins(workspaceId, it) }
            family.validateTransfer(workspaceId, stored as PortableDesign, overlay)
        }
        val canonicalKey = family.identity(scope, stored).key
        val payloadBytes = family.encode(stored, formatVersion)
        val bodyHash = release.bodyHash.ifBlank { family.digest(stored, formatVersion) }
        val wirePins = resolveWirePins(family, scope, stored, release)
        return PromotionWire.StepEntry(
            identity = canonicalKey.components,
            version = release.version,
            bodyHash = bodyHash,
            payload = PromotionPayloadJson.read(payloadBytes),
            pins = wirePins,
        )
    }

    private fun <T : Any> resolveWirePins(
        family: PromotableFamily<T>,
        scope: OwnerScope.Workspace,
        stored: T,
        release: PlannedRelease,
    ): List<PromotionWire.StepPin> {
        val declared = family.declaredPins(scope, stored)
        if (declared.isEmpty()) return emptyList()
        val view =
            LayeredPromotionPinView(
                RegistryPromotionPinView(registry, scope),
                stagedVersions?.toOverlayPinEntries(scope.workspaceId).orEmpty(),
            )
        return when (val resolved = PromotionPinResolver.resolveForSend(view, declared)) {
            is PinSendResolution.Resolved -> {
                resolved.pins
                    .map { pin ->
                        PromotionWire.StepPin(
                            family = pin.wirePin.family.wire,
                            identity = pin.wirePin.identity.components,
                            version = pin.wirePin.version,
                            bodyHash = pin.wirePin.bodyHash,
                        )
                    }.sortedWith(
                        compareBy<PromotionWire.StepPin> { it.family }
                            .thenBy { LogicalObjectKey(it.identity) }
                            .thenBy { it.version },
                    )
            }

            else -> {
                release.pins.map { pin ->
                    PromotionWire.StepPin(
                        family = pin.family.wire,
                        identity = PromotionIdentities.logicalKeyOf(pin.family, pin.id).components,
                        version = pin.version,
                        bodyHash = pin.bodyHash,
                    )
                }
            }
        }
    }

    private fun <T : Any> encodedGeneric(
        family: PromotableFamily<T>,
        workspaceId: UUID,
        release: PlannedRelease,
    ): GenericStepEntry? {
        val scope = OwnerScope.Workspace(workspaceId)
        val key = PromotionIdentities.logicalKeyOf(family.descriptor.key, release.id)
        val stored = readTypedDefinition(family, workspaceId, key, release.version) ?: return null
        val format = checkNotNull(family.descriptor.highestFormatVersion())
        return GenericStepEntry(
            key = family.identity(scope, stored).key,
            legacyId = release.id,
            name = release.name,
            version = release.version,
            formatVersion = format,
            bodyHash = family.digest(stored, format),
            payloadBytes = family.encode(stored, format),
            pins = release.pins,
        )
    }
}
