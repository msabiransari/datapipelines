package co.datapipelines.application.pages

import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignAdmission
import co.datapipelines.pages.DesignHead
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignReferences
import co.datapipelines.pages.DesignRepository
import co.datapipelines.pages.DesignResolver
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.EditorialRecordRepository
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.SiteRetention
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.typesystem.DatapipelinesException
import java.sql.Connection
import java.util.UUID

/** Only the two family services own the public release verb. */
@RequiresOptIn(message = "Release through the family's release service", level = RequiresOptIn.Level.ERROR)
@Target(AnnotationTarget.FUNCTION)
annotation class DesignReleaseEntry

/** Access to this command is private to the authenticated orchestration layer. No operator route in P2. */
data class DesignEdit(
    val address: DesignAddress,
    val actor: UUID,
    val expectedDigest: String?,
    /** The edit names a design that must already exist in its workspace; only a create may introduce an identifier. */
    val existing: Boolean = false,
)

/**
 * Result of a coupled page design + optional site exposure transition committed in ONE
 * [DesignWriter] reservation, SQL transaction, and workspace receipt (#1354-r2.5).
 */
data class CoupledPageTransition(
    val head: DesignHead,
    val exposedVersion: Int?,
    val siteRevision: Long?,
    val committedSiteRevision: Long?,
    val unmetRequirements: List<String> = emptyList(),
)

/** Site-coupling hook executed inside the SAME database connection/transaction as the design transition. */
data class CoupledSiteTransitionPlan(
    val preProbeCheck: (Connection) -> Unit = {},
    val previewCheck: (Connection, CompileResult.Compiled) -> Unit = { _, _ -> },
    val applyInTransaction: (Connection, CompileResult.Compiled, DesignHead) -> CoupledPageTransition,
)

/** One authoritative validation per command. No caller-provided compiled plan crosses a write boundary. */
class DesignCommands(
    private val writer: DesignWriter,
    private val compilation: DesignCompilation,
    private val admission: DesignAdmission,
    private val authoring: Boolean,
    private val selection: ProtectedSelectionPort,
    private val contentStores: SiteContentStoreService? = null,
) {
    fun validate(
        address: DesignAddress,
        body: ByteArray,
    ): CompileResult =
        writer.locked(address) { db ->
            compilation.compile(db, address, DesignOperation.VALIDATE, BodyOrigin.SUBMITTED, body)
        }

    fun save(
        edit: DesignEdit,
        body: ByteArray,
        beforeWrite: () -> Unit = {},
    ): DesignHead =
        writer.mutate(edit.address, { db ->
            beforeWrite()
            store(db).planDraft(edit.address, candidate(db, edit, body), edit.expectedDigest)
        }) { db ->
            beforeWrite()
            store(db).saveDraft(edit.address, candidate(db, edit, body), edit.expectedDigest, edit.actor)
        }

    /** A valid body for a design the workspace does not hold is refused alike whether another workspace holds it or nobody does. */
    private fun candidate(
        db: Connection,
        edit: DesignEdit,
        body: ByteArray,
    ): CompileResult.Compiled {
        val compiled = draft(db, edit.address, body)
        if (edit.existing && store(db).lock(edit.address) == null) notFound(edit.address.kind)
        return compiled
    }

    private fun draft(
        db: Connection,
        address: DesignAddress,
        body: ByteArray,
    ): CompileResult.Compiled = compilation.compile(db, address, DesignOperation.SAVE, BodyOrigin.SUBMITTED, body).requireCandidate()

    /** Validate received bytes in their destination workspace before the caller may materialize or stage the version. */
    fun receive(
        address: DesignAddress,
        body: ByteArray,
        insert: (Connection, CompileResult.Compiled) -> DesignHead,
    ): DesignHead = writer.mutate(address, { db -> incoming(db, address, body) }) { db -> insert(db, incoming(db, address, body)) }

    private fun incoming(
        db: Connection,
        address: DesignAddress,
        body: ByteArray,
    ): CompileResult.Compiled {
        val decoded = compilation.compile(db, address, DesignOperation.RECEIVE, BodyOrigin.SUBMITTED, body)
        val candidate = decoded.requireCandidate()
        admission.save(address, candidate)
        return candidate
    }

    /** Recheck the addressed bytes and revision under the same lock as the write. */
    @DesignReleaseEntry
    @Suppress("LongParameterList")
    fun release(
        address: DesignAddress,
        expected: ExpectedDesign,
        actor: UUID,
        probeInputs: Map<String, String>? = null,
        approvedSources: Map<String, UUID>? = null,
        preAcquiredAdmission: PagesExecutionAdmissionHandle? = null,
        beforeTransitionCommit: (() -> Unit)? = null,
        onSliceDispatched: ((bindingId: String, offset: Long, admissionId: String, deadlineNanos: Long) -> Unit)? = null,
        beforeWrite: () -> Unit = NOOP_BEFORE_WRITE,
    ): DesignHead =
        if (address.kind == DesignKind.PAGE) {
            releasePage(
                address = address,
                expected = expected,
                actor = actor,
                probeInputs = probeInputs,
                approvedSources = approvedSources,
                preAcquiredAdmission = preAcquiredAdmission,
                beforeTransitionCommit = beforeTransitionCommit,
                onSliceDispatched = onSliceDispatched,
                beforeWrite = beforeWrite,
            )
        } else {
            transition(address, expected, DesignTransition.RELEASE, actor, beforeWrite)
        }

    @Suppress("LongParameterList")
    private fun releasePage(
        address: DesignAddress,
        expected: ExpectedDesign,
        actor: UUID,
        probeInputs: Map<String, String>?,
        approvedSources: Map<String, UUID>?,
        preAcquiredAdmission: PagesExecutionAdmissionHandle?,
        beforeTransitionCommit: (() -> Unit)?,
        onSliceDispatched: ((bindingId: String, offset: Long, admissionId: String, deadlineNanos: Long) -> Unit)?,
        beforeWrite: () -> Unit = {},
    ): DesignHead {
        val candidate =
            writer.locked(address) { db ->
                beforeWrite()
                val version = addressed(store(db), address, expected)
                checkPins(db, version, DesignTransition.RELEASE)
                validateStored(db, version)
            }
        // Probe executes OUTSIDE any metadata DB connection/transaction under one admission lifetime & deadline.
        return compilation
            .runReleaseProbe(
                address = address,
                compiled = candidate,
                probeInputs = probeInputs,
                approvedSources = approvedSources,
                preAcquiredAdmission = preAcquiredAdmission,
                onSliceDispatched = onSliceDispatched,
            ).use { session ->
                beforeTransitionCommit?.invoke()
                commitReleasedPage(address, expected, actor, candidate, session, beforeWrite)
            }
    }

    @Suppress("LongParameterList")
    private fun commitReleasedPage(
        address: DesignAddress,
        expected: ExpectedDesign,
        actor: UUID,
        candidate: CompileResult.Compiled,
        session: ActiveReleaseProbeSession,
        beforeWrite: () -> Unit = {},
    ): DesignHead =
        writer.mutateWithRemoteCheck(
            address,
            preview = { db ->
                beforeWrite()
                compilation.verifyFinalReleaseAuthority(address, candidate, session)
                inspect(db, address, expected, DesignTransition.RELEASE)
            },
            remoteUnderReservation = { reservation ->
                checkRetainedContentPins(reservation, address, expected.version, DesignTransition.RELEASE)
            },
        ) { db ->
            beforeWrite()
            val repository = store(db)
            val version = addressed(repository, address, expected)
            checkPins(db, version, DesignTransition.RELEASE)
            compilation.verifyFinalReleaseAuthority(address, candidate, session)
            val finalCompiled = validateStored(db, version)
            compilation.verifyFinalReleaseAuthority(address, finalCompiled, session)
            repository.transition(address, expected, DesignTransition.RELEASE, actor)
        }

    /**
     * Releases a page version and optionally couples first site exposure in ONE probe lifetime,
     * ONE [DesignWriter] reservation, and ONE PostgreSQL transaction (#1354-r2.5).
     */
    @DesignReleaseEntry
    @Suppress("LongParameterList")
    fun releasePageCoupled(
        address: DesignAddress,
        expected: ExpectedDesign,
        actor: UUID,
        probeInputs: Map<String, String>? = null,
        approvedSources: Map<String, UUID>? = null,
        preAcquiredAdmission: PagesExecutionAdmissionHandle? = null,
        beforeTransitionCommit: (() -> Unit)? = null,
        onSliceDispatched: ((bindingId: String, offset: Long, admissionId: String, deadlineNanos: Long) -> Unit)? = null,
        beforeWrite: () -> Unit = {},
        sitePlan: (CompileResult.Compiled) -> CoupledSiteTransitionPlan,
    ): CoupledPageTransition {
        require(address.kind == DesignKind.PAGE) { "Coupled page release requires DesignKind.PAGE" }
        val candidate =
            writer.locked(address) { db ->
                beforeWrite()
                val version = addressed(store(db), address, expected)
                checkPins(db, version, DesignTransition.RELEASE)
                validateStored(db, version)
            }
        val initialPlan = sitePlan(candidate)
        writer.locked(address) { db -> initialPlan.preProbeCheck(db) }
        return compilation
            .runReleaseProbe(
                address = address,
                compiled = candidate,
                probeInputs = probeInputs,
                approvedSources = approvedSources,
                preAcquiredAdmission = preAcquiredAdmission,
                onSliceDispatched = onSliceDispatched,
            ).use { session ->
                beforeTransitionCommit?.invoke()
                val plan = sitePlan(candidate)
                commitCoupledPage(address, expected, actor, DesignTransition.RELEASE, candidate, session, beforeWrite, plan)
            }
    }

    /**
     * Switches a page version (either exposed with coupled site update after ONE probe, or design-only
     * while verifying under the same lock that no active `site_routes` row exposes the page) (#1354-r2.5).
     */
    @Suppress("LongParameterList")
    fun switchPageCoupled(
        address: DesignAddress,
        expected: ExpectedDesign,
        actor: UUID,
        runProbe: Boolean,
        probeInputs: Map<String, String>? = null,
        approvedSources: Map<String, UUID>? = null,
        beforeTransitionCommit: (() -> Unit)? = null,
        beforeWrite: () -> Unit = {},
        sitePlan: (CompileResult.Compiled) -> CoupledSiteTransitionPlan,
    ): CoupledPageTransition {
        require(address.kind == DesignKind.PAGE) { "Coupled page switch requires DesignKind.PAGE" }
        val candidate =
            writer.locked(address) { db ->
                beforeWrite()
                val version = addressed(store(db), address, expected)
                checkPins(db, version, DesignTransition.SWITCH)
                if (!runProbe && version.status == DesignStatus.RELEASED) checkDirectSelection(selection, version)
                validateStored(db, version)
            }
        val plan = sitePlan(candidate)
        writer.locked(address) { db -> plan.preProbeCheck(db) }
        if (!runProbe) {
            beforeTransitionCommit?.invoke()
            return commitCoupledPage(address, expected, actor, DesignTransition.SWITCH, candidate, null, beforeWrite, plan)
        }
        return compilation
            .runReleaseProbe(
                address = address,
                compiled = candidate,
                probeInputs = probeInputs,
                approvedSources = approvedSources,
            ).use { session ->
                beforeTransitionCommit?.invoke()
                commitCoupledPage(address, expected, actor, DesignTransition.SWITCH, candidate, session, beforeWrite, plan)
            }
    }

    @Suppress("LongParameterList")
    private fun commitCoupledPage(
        address: DesignAddress,
        expected: ExpectedDesign,
        actor: UUID,
        operation: DesignTransition,
        candidate: CompileResult.Compiled,
        session: ActiveReleaseProbeSession?,
        beforeWrite: () -> Unit,
        plan: CoupledSiteTransitionPlan,
    ): CoupledPageTransition =
        writer.mutateWithRemoteCheck(
            address = address,
            preview = { db ->
                beforeWrite()
                if (session != null) compilation.verifyFinalReleaseAuthority(address, candidate, session)
                plan.previewCheck(db, candidate)
                if (session == null) {
                    inspect(db, address, expected, operation)
                } else {
                    val repo = store(db)
                    val ver = addressed(repo, address, expected)
                    repo.plan(address, expected, operation)
                    checkPins(db, ver, operation)
                    validateStored(db, ver)
                }
            },
            remoteUnderReservation = { reservation ->
                checkRetainedContentPins(reservation, address, expected.version, operation)
            },
            siteRevision = { it.committedSiteRevision },
        ) { db ->
            beforeWrite()
            val repository = store(db)
            val version = addressed(repository, address, expected)
            checkPins(db, version, operation)
            if (session != null) compilation.verifyFinalReleaseAuthority(address, candidate, session)
            val finalCompiled = validateStored(db, version)
            if (session != null) compilation.verifyFinalReleaseAuthority(address, finalCompiled, session)
            if (operation == DesignTransition.SWITCH && session == null && version.status == DesignStatus.RELEASED) {
                checkDirectSelection(selection, version)
            }
            val head = repository.transition(address, expected, operation, actor)
            plan.applyInTransaction(db, finalCompiled, head)
        }

    fun change(
        address: DesignAddress,
        expected: ExpectedDesign,
        operation: DesignTransition,
        actor: UUID,
        beforeWrite: () -> Unit = {},
    ): DesignHead {
        require(operation != DesignTransition.RELEASE) { "Release through the family's release service" }
        return transition(address, expected, operation, actor, beforeWrite)
    }

    /** Preview the exact private pointer change. Commit repeats admission under the same writer discipline. */
    fun plan(
        address: DesignAddress,
        expected: ExpectedDesign,
        operation: DesignTransition,
    ): DesignHead = writer.locked(address) { db -> inspect(db, address, expected, operation) }

    private fun inspect(
        db: Connection,
        address: DesignAddress,
        expected: ExpectedDesign,
        operation: DesignTransition,
    ): DesignHead {
        val repository = store(db)
        val version = addressed(repository, address, expected)
        val projected = repository.plan(address, expected, operation)
        checkPins(db, version, operation)
        if (operation == DesignTransition.RELEASE || operation == DesignTransition.RESTORE) validateStored(db, version)
        if (operation == DesignTransition.SWITCH) checkDirectSelection(selection, version)
        return projected
    }

    private fun validateStored(
        db: Connection,
        version: DesignVersion,
    ): CompileResult.Compiled {
        val address = version.head.address
        val result = compilation.compile(db, address, DesignOperation.RELEASE, BodyOrigin.STORED, version.canonical)
        val compiled = result.requireCandidate()
        if (compiled.design.digest != version.digest) conflict(address.kind)
        return compiled
    }

    private fun checkPins(
        db: Connection,
        version: DesignVersion,
        operation: DesignTransition,
    ) {
        val head = version.head
        if (head.address.kind != DesignKind.SHAPE || operation !in REMOVALS) return
        val references = DesignReferences(db, head.address.workspaceId)
        val pinnedInMetadata =
            references.pagePins("shape", head.name, version.version).isNotEmpty() ||
                references.stagedPagePins("shape", head.name, version.version) ||
                SiteRetention.retains(db, head.address, version.version)
        if (pinnedInMetadata) {
            throw DatapipelinesException(PagesErrorCodes.SHAPE_CONFLICT, "A retained design, mapping or grant references this version")
        }
    }

    private fun checkRetainedContentPins(
        reservation: WorkspaceReservation,
        address: DesignAddress,
        version: Int,
        operation: DesignTransition,
    ) {
        if (address.kind != DesignKind.SHAPE || operation !in REMOVALS) return
        val boundParticipant =
            reservation.predecessor.markers.content
                ?.store ?: return
        val stores = contentStores ?: pinUnavailable("Content store service unavailable for pin check")
        val binding =
            stores.activeBinding(address.workspaceId)?.takeIf { it.bindingId == boundParticipant.bindingId }
                ?: pinUnavailable("Bound content store changed during pin check")
        val pinned =
            stores.storePools().withConnection(binding.bindingId, StoreRole.WRITER) { db ->
                EditorialRecordRepository(db, binding.schemaName).hasRetainedShapePin(address.id, version)
            }
        if (pinned) {
            throw DatapipelinesException(PagesErrorCodes.SHAPE_CONFLICT, "A retained content record revision pins this shape version")
        }
    }

    private fun pinUnavailable(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, message)

    private fun transition(
        address: DesignAddress,
        expected: ExpectedDesign,
        operation: DesignTransition,
        actor: UUID,
        beforeWrite: () -> Unit = {},
    ): DesignHead =
        writer.mutateWithRemoteCheck(
            address,
            preview = { db ->
                beforeWrite()
                inspect(db, address, expected, operation)
            },
            remoteUnderReservation = { reservation ->
                checkRetainedContentPins(reservation, address, expected.version, operation)
            },
        ) { db ->
            beforeWrite()
            val repository = store(db)
            val version = addressed(repository, address, expected)
            checkPins(db, version, operation)
            if (operation == DesignTransition.RELEASE || operation == DesignTransition.RESTORE) {
                val compiled = validateStored(db, version)
                if (operation == DesignTransition.RELEASE) {
                    compilation.probe(address, compiled)?.let { failure ->
                        val details = failure.binding?.let { mapOf("binding_id" to it, "binding" to it) }.orEmpty()
                        throw DatapipelinesException(failure.code, "Page release probe failed", details)
                    }
                }
            }
            if (operation == DesignTransition.SWITCH && version.status == DesignStatus.RELEASED) {
                checkDirectSelection(selection, version)
            }
            repository.transition(address, expected, operation, actor)
        }

    private fun store(db: Connection): PostgresDesignRepository = PostgresDesignRepository(db, admission, authoring)

    /** A sender re-resolves the exact frozen pins, including for a retry after a deployment change. */
    fun portable(
        address: DesignAddress,
        version: Int,
    ): PortableDesign =
        writer.locked(address) { db ->
            val stored = store(db).find(address, version) ?: conflict(address.kind)
            val release = PortableDesign.released(stored)
            val compiled = compilation.compile(db, address, DesignOperation.RELEASE, BodyOrigin.STORED, release.definition)
            release.verify(compiled.requireCandidate())
            release
        }

    fun checkIncoming(
        db: Connection,
        address: DesignAddress,
        release: PortableDesign,
        staged: DesignResolver? = null,
    ): CompileResult.Compiled {
        val result = compilation.compile(db, address, DesignOperation.RECEIVE, BodyOrigin.SUBMITTED, release.definition, staged)
        val candidate = result.requireCandidate()
        if (release.pins != candidate.pins) conflict(address.kind)
        release.verify(candidate)
        admission.save(address, candidate)
        return candidate
    }

    private fun addressed(
        repository: DesignRepository,
        address: DesignAddress,
        expected: ExpectedDesign,
    ): DesignVersion {
        val head = repository.lock(address)
        val target = repository.find(address, expected.version)
        if (head == null || target == null) notFound(address.kind)
        if (head.revision != expected.revision || target.digest != expected.digest) conflict(address.kind)
        return target
    }

    private fun notFound(kind: DesignKind): Nothing {
        val code = if (kind == DesignKind.PAGE) PagesErrorCodes.PAGE_NOT_FOUND else PagesErrorCodes.SHAPE_NOT_FOUND
        throw DatapipelinesException(code, "Design not found")
    }

    private fun conflict(kind: DesignKind): Nothing {
        val code = if (kind == DesignKind.PAGE) PagesErrorCodes.PAGE_CONFLICT else PagesErrorCodes.SHAPE_CONFLICT
        throw DatapipelinesException(code, "The design has changed")
    }

    companion object {
        internal val NOOP_BEFORE_WRITE: () -> Unit = {}
    }
}

private val REMOVALS = setOf(DesignTransition.DISCARD, DesignTransition.PURGE)

/** Keep the compiler's ordered field diagnostics for a trusted caller. Only the wrapper code crosses the boundary. */
class DesignRefusal(
    code: String,
    val issues: List<co.datapipelines.pages.DesignIssue>,
) : DatapipelinesException(
        code = code,
        message = "Design refused",
        details = mapOf("issues" to issues.map(PagesAuthoringService::issueToMap)),
    )

private fun CompileResult.requireCandidate(): CompileResult.Compiled =
    when (this) {
        is CompileResult.Compiled -> {
            this
        }

        is CompileResult.LimitRefused -> {
            throw DatapipelinesException(code, "Design limit exceeded", mapOf("setting" to setting.key, "limit" to limit))
        }

        is CompileResult.Invalid -> {
            throw DesignRefusal(code, issues)
        }

        is CompileResult.Conflict -> {
            throw DesignRefusal(code, issues)
        }

        is CompileResult.Incompatible -> {
            throw DesignRefusal(code, issues)
        }

        else -> {
            throw DatapipelinesException(checkNotNull(code), "Design refused")
        }
    }
