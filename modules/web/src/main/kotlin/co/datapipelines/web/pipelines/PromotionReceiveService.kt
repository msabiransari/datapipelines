package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakePromotionCheck
import co.datapipelines.application.lake.LakeTableIdentity
import co.datapipelines.application.lake.PromotionRoutes
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseRefusal
import co.datapipelines.web.api.ApiException
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * The RECEIVER saving one promotion STEP (promotion-tree-walk R7, #523 §D; versioning §10.4, rest-api §18.2).
 *
 * ## One step, or nothing
 * A push is ONE step: one object, or the objects of one group, of ONE family (R10). The receiver reads it (§A's rows 2
 * to 13, [PromotionStepShape]), resolves the workspace, reads every release through its family's own code (R7.2), looks
 * once outside any lock (R7.3), runs the family's customer-data checks for the ABSENT releases only, and then saves the
 * step under the writer guard in ONE transaction (R7.4): the name, the second classification, the registry rows, the
 * releases in the order sent, the tie proven, the pointers, #791's lake check and the accepted audit row LAST. Any
 * refusal rolls back every release of every object of the step. What earlier steps saved stays (R6).
 *
 * The transaction is an explicit `TransactionTemplate` over the **`transactionManager`** bean (the metadata
 * `DataSource`); every family writes through the SAME `NamedParameterJdbcTemplate`, so each enlists without knowing.
 *
 * ## The receiver never reorders
 * The step arrives in the sender's order and is saved in that order; a group sent in an order that does not work is
 * refused by the missing-dependency rule (§D point 4 (iii)).
 *
 * ## Guards
 * `target_is_authoring` is checked first: a deployment that authors must not receive promoted content (D7). A version
 * is never overwritten: the family's conflict answer is the import's own.
 */
@Suppress("LongParameterList")
class PromotionReceiveService(
    private val inventory: PromotionInventoryService,
    /** #523 — the families' step ports (level 2: six): every read, check and write of a step is its family's own code. */
    private val families: PromotionStepFamilies,
    private val auditLogger: AuditLogger,
    private val transactionTemplate: TransactionTemplate,
    private val authoringEnabled: Boolean,
    /**
     * #517 — the workspace writer guard (release-dependencies record §4.3: a promotion receive is a pin-affecting writer),
     * acquired FIRST in the step's one transaction. [ReleaseMutationGuard.NONE] in a directly built test.
     */
    private val guard: co.datapipelines.pipeline.release.ReleaseMutationGuard =
        co.datapipelines.pipeline.release.ReleaseMutationGuard.NONE,
    /**
     * #778 (versioning §10.5) — the promotion-time lake check, run inside the step's transaction after the saves, over the
     * releases the step ADDED. Production always wires it (`PromotionConfiguration`); null only in a directly built unit
     * test that drives no lake content.
     */
    private val lakeCheck: LakePromotionCheck? = null,
) {
    private val log = LoggerFactory.getLogger(PromotionReceiveService::class.java)

    /** The three ordering members of a pin: its family's registered rank, the key as UTF-8 bytes, the version. */
    private val pinOrder: Comparator<StepPinKey> =
        compareBy<StepPinKey> { PromotionFamilies.rank(it.family, families.registry) }
            .thenComparing({ it.key }, PromotionFamilies.BYTES)
            .thenComparingInt { it.version }

    /**
     * Saves the step [batch] as [peer] — the principal `PromotionServerKeyFilter` authenticated. Every received row and
     * the audit row are attributed to [peer]'s user (#215 record C4).
     */
    fun apply(
        batch: PromotionWire.Batch,
        peer: AuthenticatedPrincipal,
    ): PromotionWire.Applied {
        refuseIfAuthoring()
        val step = PromotionStepShape.check(batch)
        // #791 — row 13: the one identity that cannot exist (an empty namespace), in the strict bind's own shape.
        refuseEmptyNamespace(batch.lakeReferences)
        val workspace = inventory.contextFor(batch.workspace)
        val port = families.of(step.family)
        val run = Run(step, port, workspace.id, peer.userId, batch.sourceEnv, batch.workspace, batch.keyFingerprint, batch.lakeReferences)
        return saved(run, step.entries.map { port.read(workspace.id, it) })
    }

    /**
     * Saves one family-keyed [step] as [peer] (#1290 P01a A3): any portable family of the registry, through its own codec and
     * storage port. The same save as [apply], in the same order and under the same guard, transaction and audit; what differs
     * is the reading — the codec's bytes are decoded as they arrived, and the step's metadata is compared with them.
     */
    fun applyGenericStep(
        step: GenericPromotionStep,
        peer: AuthenticatedPrincipal,
    ): PromotionWire.Applied {
        refuseIfAuthoring()
        val family = portableFamily(step)
        val ids = PromotionStepShape.checkGeneric(step, family.descriptor)
        refuseEmptyNamespace(step.lakeReferences)
        val workspace = inventory.contextFor(step.workspace)
        val port = PromotionStepFamilies.portFor(family)
        val read = step.entries.mapIndexed { index, entry -> port.read(workspace.id, index, entry) }
        val shaped = PromotionStepShape.Step(step.family, step.family.wire, step.runId, read.map { it.entry })
        check(shaped.ids == ids) { "a generic entry keeps its identity" }
        val run = Run(shaped, port, workspace.id, peer.userId, step.sourceEnv, step.workspace, null, step.lakeReferences)
        return saved(run, read) { absent -> refuseMissingDatasources(port, workspace.id, absent) }
    }

    /** The registered portable family of [step]; a family or a format this server does not take is an upgrade refusal. */
    private fun portableFamily(step: GenericPromotionStep): PromotableFamily<*> {
        val family = families.registry?.takeIf { it.isPortable(step.family) }?.requirePortable(step.family)
        if (family != null && step.formatVersion in family.descriptor.supportedFormatVersions) return family
        throw ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED,
            "This server does not save releases of family '${step.family.wire}' in format ${step.formatVersion}. Nothing was saved.",
            linkedMapOf("family" to step.family.wire, "format_version" to step.formatVersion),
        )
    }

    /** One step being saved: what it is, who saves it and where it came from. */
    private class Run(
        val step: PromotionStepShape.Step,
        val port: PromotionStepPort,
        val workspaceId: UUID,
        val actor: UUID,
        val sourceEnv: String,
        val workspace: String,
        /** The sending key's fingerprint; null for a step no server key carried. */
        val keyFingerprint: String?,
        val lakeReferences: List<PromotionWire.LakeReference>?,
    ) {
        /** How many entries the step sends of [family]: all of them, or none. */
        fun count(family: FamilyKey): Int = if (step.family == family) step.entries.size else 0
    }

    /** Points 2 to 5 of the save over the releases [read]; [checkAbsent] runs outside the transaction, for the ABSENT only. */
    private fun saved(
        run: Run,
        read: List<StepItem>,
        checkAbsent: (List<StepItem>) -> Unit = {},
    ): PromotionWire.Applied {
        val port = run.port
        refusePinsMismatch(run.step, read)
        objectsOf(read).forEach { (id, items) -> port.checkNames(run.workspaceId, id, items) }
        // R7.3 — the first look, outside any lock; one CONFLICT refuses before any check.
        val firstLook = read.map { classify(port, run.workspaceId, it) }
        read.zip(firstLook).firstOrNull { it.second == Look.CONFLICT }?.let { throw port.conflict(run.workspaceId, it.first) }
        val absentIndexes = firstLook.indices.filter { firstLook[it] == Look.ABSENT }
        val absent = absentIndexes.map { read[it] }
        checkAbsent(absent)
        val checked = port.precheck(run.workspaceId, absent, run.actor)
        val items = read.toMutableList().also { list -> absentIndexes.zip(checked).forEach { (index, item) -> list[index] = item } }

        val saved =
            checkNotNull(
                transactionTemplate.execute {
                    acquireGuard(run.workspaceId, run.step.family)
                    StepSave(run, items, firstLook).save()
                },
            )
        logAccepted(run, saved)
        return PromotionWire.Applied(
            workspace = run.workspace,
            sourceEnv = run.sourceEnv,
            templates = run.count(FamilyKey.TEMPLATE),
            pipelines = run.count(FamilyKey.PIPELINE),
            endpoints = run.count(FamilyKey.API_ENDPOINT),
            parameterSets = run.count(FamilyKey.PARAMETER_SET),
            visualizations = run.count(FamilyKey.VISUALIZATION),
            dashboards = run.count(FamilyKey.DASHBOARD),
            lakeWarnings = saved.lakeWarnings,
            objects = saved.objects,
            callableKeys = saved.keyCount?.callableKeys,
            boundNodes = saved.keyCount?.boundNodes,
        )
    }

    private fun logAccepted(
        run: Run,
        saved: Saved,
    ) = log.info(
        "event=$AUDIT_ACCEPTED source_env={} workspace={} run_id={} objects={} templates={} sets={} pipelines={} " +
            "visualizations={} dashboards={} actor={}",
        run.sourceEnv,
        run.workspace,
        run.step.runId,
        saved.objects.joinToString(",") { it.id },
        run.count(FamilyKey.TEMPLATE),
        run.count(FamilyKey.PARAMETER_SET),
        run.count(FamilyKey.PIPELINE),
        run.count(FamilyKey.VISUALIZATION),
        run.count(FamilyKey.DASHBOARD),
        run.actor,
    )

    /** The workspace writer guard, first in the step's transaction: one lock, refused with the family's own `release.busy`. */
    private fun acquireGuard(
        workspaceId: UUID,
        family: FamilyKey,
    ) {
        val release = ReleaseFamily.fromWireOrNull(family.wire)
        if (release != null) {
            guard.acquire(workspaceId, release)
        } else {
            guard.acquireWorkspace(workspaceId, PromotionFamilies.releaseCode(family, ReleaseRefusal.BUSY, families.registry))
        }
    }

    /** A release's target-local datasources are never sent: each must exist here already, or nothing of the step is saved. */
    private fun refuseMissingDatasources(
        port: PromotableFamilyStepPort<*>,
        workspaceId: UUID,
        absent: List<StepItem>,
    ) {
        val needed = absent.flatMapTo(sortedSetOf()) { port.datasourcesOf(workspaceId, it) }
        if (needed.isEmpty()) return
        val missing = needed - inventory.datasourceNames(workspaceId).toSet()
        if (missing.isEmpty()) return
        throw ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_MISSING_DATASOURCES,
            "This server does not have the datasources this step's releases use: ${missing.joinToString()}. Register them here " +
                "first. Nothing was saved.",
            linkedMapOf("missing_datasources" to missing.toList()),
        )
    }

    /** What the classification of one release found (R7.3, R7.4 (ii)). */
    private enum class Look { DUPLICATE, CONFLICT, ABSENT }

    private fun classify(
        port: PromotionStepPort,
        workspaceId: UUID,
        item: StepItem,
    ): Look {
        val stored = port.storedVersion(workspaceId, item.id, item.version) ?: return Look.ABSENT
        return if (stored.released && stored.bodyHash == item.bodyHash) Look.DUPLICATE else Look.CONFLICT
    }

    /** The step's objects, each with its releases, in the order of each object's first entry. */
    private fun objectsOf(items: List<StepItem>): Map<String, List<StepItem>> = items.groupBy { it.id }

    /**
     * R7.2 — each entry's `pins` rows equal the pins its body names (§M.1's code), by (`family`, `key`, `version`); the
     * first differing one, in that order, answers `step_malformed` / `pins_mismatch`.
     */
    private fun refusePinsMismatch(
        step: PromotionStepShape.Step,
        items: List<StepItem>,
    ) {
        items.forEach { item ->
            val sent =
                item.entry.pins
                    .map { StepPinKey(it.family, it.key, it.version) }
                    .toSet()
            val differing = (sent - item.bodyPins) + (item.bodyPins - sent)
            val first = differing.minWithOrNull(pinOrder) ?: return@forEach
            throw PromotionStepShape.malformed(
                PromotionStepShape.REASON_PINS_MISMATCH,
                "arm" to step.arm,
                "version" to item.version,
                "pin" to linkedMapOf("family" to first.family.wire, "key" to first.key, "version" to first.version),
            )
        }
    }

    /** One save, inside the step's transaction under the writer guard (R7.4 to R7.7). */
    private inner class StepSave(
        private val run: Run,
        private val items: List<StepItem>,
        private val firstLook: List<Look>,
    ) {
        private val step = run.step
        private val port = run.port
        private val workspaceId = run.workspaceId
        private val actor = run.actor
        private val objects = objectsOf(items)

        fun save(): Saved {
            // level 2 — the rows the family locks before the second classification (an existing API's route row).
            port.lockForSave(workspaceId, objects.keys)
            // (i) the name.
            objects.forEach { (id, releases) -> port.checkNames(workspaceId, id, releases) }
            // (ii) every release classified again, before a pin is resolved and before any row is written.
            val looks = items.mapIndexed { index, item -> secondLook(item, firstLook[index]) }
            val absent = items.filterIndexed { index, _ -> looks[index] == Look.ABSENT }
            // (ii-a) the registry rows of the objects point 5 will give a pointer.
            val created = objects.keys.associateWith { id -> prepareRow(id, absent.filter { it.id == id }) }
            // (iii) in the order sent: unchanged, or the pins checked and the release landed.
            items.forEachIndexed { index, item ->
                if (looks[index] == Look.ABSENT) {
                    refuseUnresolvedPins(item)
                    port.land(workspaceId, item, actor)
                }
            }
            // (iv) the tie, proven from verified rows.
            proveTie(looks)
            // (5) the pointers.
            val applied =
                objects.map { (id, releases) ->
                    val added = releases.filter { it in absent }
                    added.maxByOrNull { it.version }?.let { port.setPointer(workspaceId, it) }
                    PromotionWire.AppliedObject(
                        family = step.family.wire,
                        id = id,
                        objectCreated = created.getValue(id),
                        servingVersion = servingVersionOf(id),
                        outcomes =
                            releases.map {
                                val outcome =
                                    if (it in
                                        absent
                                    ) {
                                        PromotionWire.AppliedOutcome.ADDED
                                    } else {
                                        PromotionWire.AppliedOutcome.UNCHANGED
                                    }
                                PromotionWire.AppliedOutcome(it.version, outcome)
                            },
                    )
                }
            // (6) #791's lake check over the releases this step ADDED.
            val lakeWarnings = lakeCheckOf(absent)
            // level 2 (R9) — the two numbers of an object this step CREATED, read inside the transaction from this server's
            // own rows; a step that created nothing answers none. They never enter the audit row.
            val keyCount =
                objects.entries
                    .singleOrNull { (id, _) -> created.getValue(id) }
                    ?.let { (_, releases) -> port.keyCount(workspaceId, releases.first()) }
            // (7) the accepted audit row, LAST inside the transaction.
            audit(applied, lakeWarnings)
            return Saved(applied, lakeWarnings, keyCount)
        }

        /**
         * R7.5 — the release [id] serves after the save: its pointer when the pointer names a RELEASED version, else null. A
         * pointer parked on a draft (R10's `pointer` `other`) serves no release, and no draft number travels on the wire.
         */
        private fun servingVersionOf(id: String): Int? {
            val pointer = port.storedObject(workspaceId, id)?.currentVersion ?: return null
            return pointer.takeIf { port.storedVersion(workspaceId, id, it)?.released == true }
        }

        private fun secondLook(
            item: StepItem,
            first: Look,
        ): Look {
            val now = classify(port, workspaceId, item)
            if (now == Look.CONFLICT) throw port.conflict(workspaceId, item)
            if (first == Look.DUPLICATE && now == Look.ABSENT) throw targetChanged(item)
            return now
        }

        private fun prepareRow(
            id: String,
            absent: List<StepItem>,
        ): Boolean {
            val highest = absent.maxByOrNull { it.version } ?: return false
            val stored = port.storedObject(workspaceId, id)
            if (stored?.currentVersion != null) return false
            return port.prepareRow(workspaceId, highest, stored != null, actor)
        }

        /** R7.4 (iii) — each `pins` row of an ABSENT release resolved to its `id`, its release stored RELEASED with its hash. */
        @Suppress("ThrowsCount") // a missing pin, an identity mismatch and a conflicting hash are three distinct refusals
        private fun refuseUnresolvedPins(item: StepItem) {
            item.entry.pins.forEach { pin ->
                val pinned = families.of(pin.family)
                val found = pinned.identityOf(workspaceId, pin.key) ?: throw missing(item, pin)
                if (found != pin.id) throw pinIdentityMismatch(pin, found)
                val stored = pinned.storedVersion(workspaceId, found, pin.version)
                if (stored == null || !stored.released) throw missing(item, pin)
                if (stored.bodyHash != pin.bodyHash) throw pinnedConflict(item, pin)
            }
        }

        /** The pinning family's own missing-dependency refusal (level 2: the API's), else the shared one. */
        private fun missing(
            item: StepItem,
            pin: PlannedPin,
        ): RuntimeException = port.missingDependency(item, pin) ?: missingDependency(item, pin)

        /**
         * R7.4 (iv) — for a step of two or more ids, row 11's rule counted again over VERIFIED rows: every row of an ABSENT
         * entry ((iii) resolved it), and a row of a DUPLICATE entry only when its key gives the row's `id` here.
         */
        private fun proveTie(looks: List<Look>) {
            if (step.ids.size < 2) return
            val rows =
                items.mapIndexed { index, item ->
                    val counted =
                        if (looks[index] == Look.ABSENT) {
                            item.entry.pins
                        } else {
                            item.entry.pins.filter { families.of(it.family).identityOf(workspaceId, it.key) == it.id }
                        }
                    item.id to counted
                }
            val carried = items.map { it.id to it.version }.toSet()
            if (!PromotionStepShape.tied(step.family, carried, rows)) {
                throw PromotionStepShape.malformed(PromotionStepShape.REASON_OBJECTS_NOT_TIED, "arm" to step.arm)
            }
        }

        private fun lakeCheckOf(added: List<StepItem>): PromotionWire.LakeWarnings {
            val check = lakeCheck ?: return PromotionWire.LakeWarnings.NOT_COMPARED
            val landed = added.mapNotNull { port.landed(workspaceId, it) }
            check.refuseUnavailable(landed, PromotionRoutes.of(mapOf(step.family.wire to step.entries.map { it.body })))
            val senderRows = run.lakeReferences ?: return PromotionWire.LakeWarnings.NOT_COMPARED
            return lakeWarningsOf(check.compareResolutions(landed, senderRows.map(::senderResolution)))
        }

        private fun audit(
            applied: List<PromotionWire.AppliedObject>,
            lakeWarnings: PromotionWire.LakeWarnings,
        ) {
            auditLogger.log(
                event = AUDIT_ACCEPTED,
                userId = actor,
                details =
                    mapOf(
                        "source_env" to run.sourceEnv,
                        "key_fingerprint" to run.keyFingerprint,
                        "workspace" to run.workspace,
                        "templates" to run.count(FamilyKey.TEMPLATE),
                        "parameter_sets" to run.count(FamilyKey.PARAMETER_SET),
                        "pipelines" to run.count(FamilyKey.PIPELINE),
                        "endpoints" to run.count(FamilyKey.API_ENDPOINT),
                        "visualizations" to run.count(FamilyKey.VISUALIZATION),
                        "dashboards" to run.count(FamilyKey.DASHBOARD),
                        // #791 — whether the lake positions were compared and how many differ; never a row of either list.
                        "lake_compared" to lakeWarnings.compared,
                        "lake_warnings" to lakeWarnings.total,
                        // #523 — the run this step belongs to and its objects, in the answer's order and keys.
                        "run_id" to step.runId,
                        "objects" to
                            applied.map { row ->
                                linkedMapOf(
                                    "family" to row.family,
                                    "id" to row.id,
                                    "object_created" to row.objectCreated,
                                    "serving_version" to row.servingVersion,
                                    "outcomes" to row.outcomes.map { linkedMapOf("version" to it.version, "outcome" to it.outcome) },
                                )
                            },
                    ),
            )
        }

        /** `pipeline.promotion.target_changed` — a DUPLICATE at the first look is ABSENT under the guard. */
        private fun targetChanged(item: StepItem) =
            ApiException(
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED,
                "The target changed while this step was being checked: release ${item.version} of '${item.name}' is no " +
                    "longer stored. Press Promote again. Nothing was saved.",
                linkedMapOf(
                    "object" to linkedMapOf("family" to step.family.wire, "id" to item.id),
                    "version" to item.version,
                ),
            )

        /**
         * The pinning family's missing-dependency refusal: the `release.dependency_not_released` of the family of the entry
         * that pins ([PromotionFamilies.releaseCode]), naming the pin and the entry.
         */
        private fun missingDependency(
            item: StepItem,
            pin: PlannedPin,
        ) = ApiException(
            PromotionFamilies.releaseCode(step.family, ReleaseRefusal.DEPENDENCY_NOT_RELEASED, families.registry),
            "Release ${item.version} of '${item.name}' pins ${pin.family.wire} '${pin.key}' at version ${pin.version}, " +
                "which this server does not store as a release. Promote it first. Nothing was saved.",
            linkedMapOf(
                "pin" to linkedMapOf("family" to pin.family.wire, "key" to pin.key, "version" to pin.version),
                "pinned_by" to linkedMapOf("family" to step.family.wire, "id" to item.id, "version" to item.version),
            ),
        )

        /** `pipeline.promotion.pin_identity_mismatch` — the pinned name names another object here. */
        private fun pinIdentityMismatch(
            pin: PlannedPin,
            found: String,
        ) = ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_PIN_IDENTITY_MISMATCH,
            "The ${pin.family.wire} '${pin.key}' this step pins is another object on this server. Nothing was saved.",
            linkedMapOf("family" to pin.family.wire, "key" to pin.key, "expected_id" to pin.id, "found_id" to found),
        )

        /** The PINNED family's conflict code: the pinned release is stored here with another hash. */
        private fun pinnedConflict(
            item: StepItem,
            pin: PlannedPin,
        ) = ApiException(
            PromotionFamilies.conflictCode(pin.family, families.registry),
            "Release ${pin.version} of ${pin.family.wire} '${pin.key}' is stored on this server with other content than " +
                "the release ${item.version} of '${item.name}' pins. Nothing was saved.",
            linkedMapOf(
                "object" to linkedMapOf("family" to pin.family.wire, "id" to pin.id, "name" to pin.key),
                "version" to pin.version,
                "pinned_by" to linkedMapOf("family" to step.family.wire, "id" to item.id, "version" to item.version),
            ),
        )
    }

    /** What a saved step answers with. */
    private data class Saved(
        val objects: List<PromotionWire.AppliedObject>,
        val lakeWarnings: PromotionWire.LakeWarnings,
        /** level 2 — the two numbers of a created API; null for every other step. */
        val keyCount: KeyCount?,
    )

    /**
     * #791 — the structural check of the sender's list: a row whose `resolved.namespace` is the EMPTY array names an
     * identity no sender can mean (an identity has at least one segment), and ignoring it would answer `compared: true`
     * over a comparison that did not happen. Refused with the strict bind's shape on this route (400
     * `pipeline.execution.invalid_parameter_type`, `reason` `wrong_type`, `path`, `expected`). Strings are never
     * checked for content: a quoted name may be anything the engine accepts, a single space included.
     */
    private fun refuseEmptyNamespace(rows: List<PromotionWire.LakeReference>?) {
        val expected = "a non-empty array"
        rows?.forEachIndexed { index, row ->
            if (row.resolved.namespace.isEmpty()) {
                val path = "lake_references[$index].resolved.namespace"
                throw ApiException(
                    PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                    "'$path' must be $expected.",
                    mapOf(
                        "reason" to co.datapipelines.web.requestlimits.StrictRequestBodies.REASON_WRONG_TYPE,
                        "path" to path,
                        "expected" to expected,
                    ),
                )
            }
        }
    }

    /** #791 — one sender row as the check's plain values; safe after [refuseEmptyNamespace] (no empty identity left). */
    private fun senderResolution(row: PromotionWire.LakeReference) =
        LakePromotionCheck.SenderResolution(
            family = row.family,
            name = row.name,
            version = row.version,
            nodeId = row.nodeId,
            selector = row.selector,
            datasource = row.datasource,
            writtenCatalog = row.written.catalog,
            writtenSchema = row.written.schema,
            writtenTable = row.written.table,
            resolved = LakeTableIdentity(row.resolved.namespace, row.resolved.table),
        )

    /** #791 — the check's comparison as the reply's member. */
    private fun lakeWarningsOf(comparison: LakePromotionCheck.ResolutionComparison) =
        PromotionWire.LakeWarnings(
            compared = true,
            total = comparison.total,
            rows =
                comparison.rows.map { warning ->
                    PromotionWire.LakeWarning(
                        family = warning.family,
                        name = warning.name,
                        version = warning.version,
                        nodeId = warning.nodeId,
                        selector = warning.selector,
                        datasource = warning.datasource,
                        written = PromotionWire.LakeWrittenName(warning.writtenCatalog, warning.writtenSchema, warning.writtenTable),
                        sender = PromotionWire.LakeIdentity(warning.sender.namespace, warning.sender.table),
                        target = PromotionWire.LakeIdentity(warning.target.namespace, warning.target.table),
                    )
                },
        )

    /**
     * §10.1 D7 — promotion into an authoring-enabled deployment is refused.
     *
     * Raised by the RECEIVER on purpose. The sender checks the same thing from the inventory
     * and refuses earlier with the same code, but a sender is a client: a client bug, an
     * operator's `curl`, or a stale UI must not be able to push drafts' home full of promoted
     * content. Both ends guard, exactly as §10.3 requires of the version rules.
     */
    private fun refuseIfAuthoring() {
        if (!authoringEnabled) return
        throw ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING,
            "This deployment has authoring enabled (datapipelines.deployment.authoring-enabled=true) and does not " +
                "accept promoted content — dev is where drafts live (versioning D7). Set authoring-enabled=false on " +
                "a promotion receiver.",
            mapOf("authoring_enabled" to true),
        )
    }

    companion object {
        /**
         * enums.md §15 / auth.md §10.1 — a promotion batch this deployment stored. The
         * `auth.` domain, paired with `auth.promotion.rejected`: the two are the promotion
         * CHANNEL's outcomes, recorded beside the credential that gates it.
         */
        const val AUDIT_ACCEPTED = "auth.promotion.accepted"
    }
}
