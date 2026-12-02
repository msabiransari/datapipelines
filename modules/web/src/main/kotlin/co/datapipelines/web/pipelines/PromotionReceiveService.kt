package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakePromotionCheck
import co.datapipelines.application.lake.LakeTableIdentity
import co.datapipelines.application.lake.PromotionRoutes
import co.datapipelines.application.lake.ScannedVersion
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.templates.TemplateImportService
import com.fasterxml.jackson.databind.node.ObjectNode
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionTemplate

/**
 * The RECEIVER applying one promotion batch (versioning §10.4, rest-api §18.2).
 *
 * ## One unit, or nothing
 * §10.4: "a batch is one unit — the receiver applies it in one transaction or not at all".
 * The alternative is the failure mode the template library import documents and accepts for
 * an interactive, re-runnable action: a mid-batch failure leaves earlier entries stored.
 * Promotion is not that. A batch is a dependency closure — templates a pipeline pins, children
 * a parent runs — so a partial apply leaves the receiver holding pipelines whose pins do not
 * resolve, which is worse than holding nothing.
 *
 * The transaction is an explicit `TransactionTemplate` over the **`transactionManager`** bean
 * (since 056 the explicitly declared `metadataTransactionManager` for the metadata `DataSource`;
 * named here because this is the first transaction boundary in the codebase and an unnamed
 * "the" manager is a claim nobody can check). Both import services write through the SAME
 * `NamedParameterJdbcTemplate` on that `DataSource`, so they enlist in this transaction
 * without knowing it exists.
 *
 * **Pointer for 056 (R6, service layer slice A):** this boundary belongs on `PipelineService`
 * once that exists. When it lands, this class should delegate rather than own a
 * `TransactionTemplate` of its own — the demarcation moves, the all-or-nothing semantics do
 * not.
 *
 * ## Order comes from the sender
 * The batch arrives already in §10.4 order and is applied in the order given. The receiver
 * does not re-derive the closure: the sender owns that rule, and a second implementation of
 * it here would be a second thing to keep correct.
 *
 * ## Guards
 * `target_is_authoring` is checked BEFORE the transaction opens: dev is where drafts live, and
 * a deployment that authors must not receive promoted content (D7). Everything after that is
 * §9.2's preserved-version import table, unchanged — conflict, idempotency, hash recompute —
 * because those semantics are right and promotion calls them rather than restating them.
 *
 * The constructor's arity is the container's business (@Suppress LongParameterList): every
 * parameter is a bean this service genuinely needs — the PromotionConfiguration bean method's
 * own suppression states the same for its factory.
 */
@Suppress("LongParameterList")
class PromotionReceiveService(
    private val inventory: PromotionInventoryService,
    private val pipelineImportService: PipelineImportService,
    private val templateImportService: TemplateImportService,
    private val auditLogger: AuditLogger,
    private val transactionTemplate: TransactionTemplate,
    private val authoringEnabled: Boolean,
    /** 074 — published endpoints ride the batch; the rules live in one collaborator. */
    private val endpointPromotion: EndpointPromotion,
    /** 140 — the receiver's release-check gate (§10.5): the one runner, shared with every surface. */
    private val checkRunner: co.datapipelines.application.checks.PipelineCheckRunner,
    /** #194 lane D — the parameter-set half of promotion (§8.3). Required: a set entry is never silently dropped (#300). */
    private val parameterSetPromotion: co.datapipelines.web.parameters.ParameterSetPromotion,
    /** #10 L1c — the transfer families' halves (§12, D61): bind and land INSIDE the transaction, after the four families. */
    private val visualizationPromotion: co.datapipelines.web.visualizations.VisualizationPromotion,
    private val dashboardPromotion: co.datapipelines.web.visualizations.DashboardPromotion,
    /** O7 — the batch's two family lists are count-bounded BEFORE any member binds; the config carries the key's name. */
    private val visualizationConfig: co.datapipelines.visualization.VisualizationConfig,
    /**
     * #517 — the workspace writer guard (release-dependencies record §4.3: a promotion receive is a pin-affecting
     * writer), acquired FIRST in the batch's one transaction so no release or purge interleaves with the batch; the import
     * services re-acquire it in the same transaction as a no-op. [ReleaseMutationGuard.NONE] in a directly built test.
     */
    private val guard: co.datapipelines.pipeline.release.ReleaseMutationGuard =
        co.datapipelines.pipeline.release.ReleaseMutationGuard.NONE,
    /**
     * #778 (slice D-E, versioning §10.5) — the promotion-time lake check, run LAST inside the batch's transaction: the
     * import writers have just indexed every landed pipeline and set against THIS deployment's lake registry, and a
     * reference to a table not registered here refuses the whole batch (`pipeline.promotion.lake_table_unavailable`),
     * rolling it back. Production always wires it (`PromotionConfiguration`); null only in a directly built unit test
     * that drives no lake content.
     */
    private val lakeCheck: LakePromotionCheck? = null,
) {
    private val log = LoggerFactory.getLogger(PromotionReceiveService::class.java)

    /**
     * Applies [batch] as [peer] — the principal `PromotionServerKeyFilter` authenticated. Every
     * received row and the audit row are attributed to [peer]'s user (#215 record C4): a stored
     * server key's `service` identity, or the System actor for the deprecated config value, which
     * has no row of its own (B6).
     */
    fun apply(
        batch: PromotionWire.Batch,
        peer: AuthenticatedPrincipal,
    ): PromotionWire.Applied {
        refuseIfAuthoring()
        val workspace = inventory.contextFor(batch.workspace)
        val actor = peer.userId
        // The batch's target workspace is stamped on the principal handed to
        // [EndpointPromotion.apply] as an ARGUMENT — never installed in the security context:
        // the import path reads no ambient principal since 134. Its authority stays the peer's
        // key role, `promotion_receiver` (#215 record §3.2).
        val promoter = peer.copy(workspaceName = workspace.name, workspace = workspace)

        // The import services take the TARGET workspace explicitly, and since 134 so does
        // everything beneath them: the datasource port `PipelineValidator` resolves a node's
        // `source` through takes the workspace as an ARGUMENT, so a workspace-BOUND datasource
        // on the receiver resolves for the batch's workspace. Before 134 that port
        // read the ACTIVE workspace off the thread-local principal — which the promotion
        // credential does not pin — and this block stamped the batch's workspace onto the
        // principal for the duration of the import; found by the two-deployment E2E, which
        // registers its datasource workspace-bound and still guards this path.
        //
        // §10.5's discipline, applied to endpoint bindings: every key name the batch references
        // must already exist on this deployment, checked ONCE for the whole batch BEFORE anything
        // is pushed, so the target is left byte-unchanged rather than failing mid-batch. Keys are
        // environment-local — a promotion must never mint one.
        // #1037/#1040: a mutation entry must carry an exact pin, hash and known body mode, with no GET node
        // bindings. Refuse an incompatible entry here, before the key check and before any batch write.
        endpointPromotion.refuseIfMethodUnsupported(batch.endpoints)
        endpointPromotion.refuseIfKeysMissing(batch.endpoints, workspace.id, batch.workspace)

        // 140 §10.5 — the receiver's release-check gate, BEFORE the import transaction: a
        // promoted release's checks travel in its body, and the receiver re-runs them on its
        // OWN datasources at its release step — the same gate a human release faces, with no
        // override channel. It runs outside the transaction (the probes open
        // customer-datasource connections, which `ConnectionLease` refuses while a metadata
        // transaction is open on the thread — `datasource.lease_in_transaction`), and it is
        // deliberately NOT persisted: the pipelines do not exist on the receiver yet, so no
        // `pipeline_check_runs` row can key to them; the receiver's first persisted run is
        // the first one commissioned after the batch lands.
        gateChecks(batch, workspace.id, actor)

        // #302 (record §18 C36) — the sets' §4 validation BEFORE the transaction, the `gateChecks`
        // precedent: a template-backed parameter's selector probe opens a CUSTOMER-datasource
        // connection, which `ConnectionLease` refuses while a metadata transaction is open on the
        // thread. The batch's template payloads overlay the receiver's registry for this step, so a
        // pin the SAME batch brings resolves before the templates have landed; a pin neither the
        // batch brings nor the receiver holds is `parameter.import.missing_template`. A refusal here
        // has landed NOTHING. The transaction body lands the pre-validated entries (`land` — no
        // re-probe); a refusal there rolls the batch back whole, templates included.
        val validatedSets =
            if (batch.parameterSets.isEmpty()) {
                emptyList()
            } else {
                parameterSetPromotion.validate(batch.parameterSets, batch.templates, workspace.id)
            }

        // O7 (the L1c pass) — the batch's two family lists are count-bounded BEFORE the transaction opens
        // and before any member binds. Honest aggregate wording (the L1c-c round): the key is
        // `max-visualizations-per-dashboard`, whose own document bound caps a dashboard's OCCURRENCES — the
        // arm bound is an ADDITIONAL ceiling this design puts on each WHOLE batch arm, not a consequence of
        // the document bound: two individually valid dashboards of 30 pins each can carry 60 distinct
        // entries, and THIS bound refuses such a batch whole (no partial writes, no automatic split —
        // [boundTransferArms] states it).
        boundTransferArms(batch)
        // #791 — the one identity that cannot exist (an empty namespace) refuses the push BEFORE the transaction opens,
        // in the strict bind's own shape: every row of the sender's list, whatever its family or site, in array order.
        refuseEmptyNamespace(batch.lakeReferences)

        // #791 — the comparison's result leaves the transaction as a local, never a member: the service is a singleton.
        var lakeWarnings = PromotionWire.LakeWarnings.NOT_COMPARED
        transactionTemplate.executeWithoutResult {
            guard.acquire(workspace.id, ReleaseFamily.PIPELINE)
            if (batch.templates.isNotEmpty()) {
                templateImportService.import(templatesPayload(batch), workspace.id, actor)
            }
            // #194 lane D — sets BEFORE pipelines, AFTER templates (§8.3's order): a set's
            // pins must resolve, and the pipelines' editors read the released sets beside
            // the released templates. The entries were VALIDATED above (#302, C36); what can
            // still refuse here (a hash mismatch on a brought template's landing, C29's
            // id_taken) rolls the whole batch back.
            val landed = ArrayList<LakePromotionCheck.Landed>()
            validatedSets.forEach { validated ->
                val set = parameterSetPromotion.land(validated, workspace.id, actor)
                if (lakeCheck != null) {
                    val detail = set.detail
                    landed +=
                        landedEntry(workspace.id, ReleaseFamily.PARAMETER_SET, detail.parameterSetId, detail.version, validated.bound.name)
                }
            }
            batch.pipelines.forEach { pipeline ->
                val imported = pipelineImportService.import(pipeline.toString(), workspace.id, actor)
                if (lakeCheck != null) {
                    landed += landedEntry(workspace.id, ReleaseFamily.PIPELINE, imported.record.id, imported.version, imported.record.name)
                }
            }
            // AFTER the pipelines: an endpoint over a pipeline this same batch is bringing
            // must find it already stored. Republishing an unchanged endpoint is a no-op
            // rather than a conflict, so a re-push is idempotent like every other entry.
            batch.endpoints.forEach { entry -> endpointPromotion.apply(entry, promoter) }
            // #10 L1c — the two transfer families LAST (D61's order), bound AND landed inside the
            // transaction: [landTransferFamilies] states the rule and its reasons.
            landTransferFamilies(batch, workspace.id, actor)
            // #778 — LAST, so a refusal names every unavailable table of the batch at once and rolls all of it back.
            lakeCheck?.refuseUnavailable(landed, promotionRoutes(batch))
            // #791 §B — only after the refusal passed (local unavailability wins) and only when the sender sent its list.
            val senderRows = batch.lakeReferences
            if (lakeCheck != null && senderRows != null) {
                lakeWarnings = lakeWarningsOf(lakeCheck.compareResolutions(landed, senderRows.map(::senderResolution)))
            }
        }

        // C4: the promoted rows are stamped with the peer's identity (the System actor for the
        // config value), and WHERE they came from is recorded here — the source deployment's name and a
        // fingerprint of the key that authorised the push. Never the key.
        return reportApplied(batch, actor, lakeWarnings)
    }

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

    /** #778 — one landed version, as the lake check names it. */
    private fun landedEntry(
        workspaceId: java.util.UUID,
        family: ReleaseFamily,
        entityId: java.util.UUID,
        version: Int,
        name: String,
    ) = LakePromotionCheck.Landed(
        ScannedVersion(workspaceId, family, entityId, version),
        name,
    )

    /** #778 — who in the batch pins whom: the `via` chains of a lake refusal, from the batch's own members. */
    private fun promotionRoutes(batch: PromotionWire.Batch) =
        PromotionRoutes.of(
            mapOf(
                ReleaseFamily.PIPELINE.wire to batch.pipelines,
                ReleaseFamily.PARAMETER_SET.wire to batch.parameterSets,
                ReleaseFamily.VISUALIZATION.wire to batch.visualizations,
                ReleaseFamily.DASHBOARD.wire to batch.dashboards,
            ),
        )

    /** The applied report, the audit row and the log line — one spelling of the counts, per kind. */
    private fun reportApplied(
        batch: PromotionWire.Batch,
        actor: java.util.UUID,
        lakeWarnings: PromotionWire.LakeWarnings,
    ): PromotionWire.Applied {
        auditLogger.log(
            event = AUDIT_ACCEPTED,
            userId = actor,
            details =
                mapOf(
                    "source_env" to batch.sourceEnv,
                    "key_fingerprint" to batch.keyFingerprint,
                    "workspace" to batch.workspace,
                    "templates" to batch.templates.size,
                    "parameter_sets" to batch.parameterSets.size,
                    "pipelines" to batch.pipelines.size,
                    "endpoints" to batch.endpoints.size,
                    "visualizations" to batch.visualizations.size,
                    "dashboards" to batch.dashboards.size,
                    // #791 — whether the lake positions were compared and how many differ; never a row of either list.
                    "lake_compared" to lakeWarnings.compared,
                    "lake_warnings" to lakeWarnings.total,
                ),
        )
        log.info(
            "event=$AUDIT_ACCEPTED source_env={} workspace={} templates={} sets={} pipelines={} visualizations={} dashboards={} actor={}",
            batch.sourceEnv,
            batch.workspace,
            batch.templates.size,
            batch.parameterSets.size,
            batch.pipelines.size,
            batch.visualizations.size,
            batch.dashboards.size,
            actor,
        )
        return PromotionWire.Applied(
            workspace = batch.workspace,
            sourceEnv = batch.sourceEnv,
            templates = batch.templates.size,
            pipelines = batch.pipelines.size,
            endpoints = batch.endpoints.size,
            parameterSets = batch.parameterSets.size,
            visualizations = batch.visualizations.size,
            dashboards = batch.dashboards.size,
            lakeWarnings = lakeWarnings,
        )
    }

    /**
     * #10 L1c — the two transfer families LAST (D61's order: templates → sets → pipelines →
     * endpoints → visualizations → dashboards), and — unlike the sets — bound AND landed
     * INSIDE the transaction: neither validator opens a customer datasource (the template
     * facts render dry, the pipeline facts take only a resolver), so there is no lease wall,
     * and validating here means the just-landed templates and pipelines ARE what the
     * import lens resolves against. A shape refusal (the family's body_invalid, bound
     * through the READER) or a dependency refusal rolls the WHOLE batch back — the C36
     * property. **Correction (L1c-c):** an earlier revision of this KDoc claimed that case
     * was proven at E2E level for a refused dashboard; it was not — no receive case refused
     * a dashboard at all until VisualizationTransferE2eTest's
     * `a batch that lands a template and a visualization then refuses its dashboard leaves
     * nothing - the whole rollback witnessed`, which witnesses it now (earlier members land,
     * the dashboard refuses on landing, every preceding write is absent).
     */
    private fun landTransferFamilies(
        batch: PromotionWire.Batch,
        workspaceId: java.util.UUID,
        actor: java.util.UUID,
    ) {
        batch.visualizations.forEach { entry ->
            visualizationPromotion.land(visualizationPromotion.bind(entry), workspaceId, actor)
        }
        batch.dashboards.forEach { entry ->
            dashboardPromotion.land(dashboardPromotion.bind(entry), workspaceId, actor)
        }
    }

    /**
     * O7 — the batch's two family lists, count-bounded before any member binds. A member's own shape is
     * the reader's business (the ONE entry bind); the LIST's size is the receiver's availability, judged
     * here before the transaction opens so a pathological batch costs one size comparison, not N binds.
     *
     * **The ceiling is AGGREGATE (the L1c-c correction):** `max-visualizations-per-dashboard` is re-used
     * here as the transfer families' one ceiling, so it caps each WHOLE arm (and, on the import surfaces,
     * each whole envelope array) on TOP of the per-document bound its name describes. Two dashboards that
     * are each individually valid — 30 distinct pins apiece under a 50 ceiling — can together present 60
     * entries, and this bound refuses that batch WHOLE: one refusal naming the configured key, nothing
     * landed, no automatic split. A separate aggregate knob was considered and NOT added (the bounded
     * correction keeps one key; a follow-up may propose one with tradeoffs).
     */
    private fun boundTransferArms(batch: PromotionWire.Batch) {
        val max = visualizationConfig.maxVisualizationsPerDashboard
        listOf(
            "visualizations" to batch.visualizations,
            "dashboards" to batch.dashboards,
        ).forEach { (arm, entries) ->
            if (entries.size > max) {
                throw ApiException(
                    if (arm == "visualizations") {
                        co.datapipelines.visualization.VisualizationErrorCodes.BODY_INVALID
                    } else {
                        co.datapipelines.visualization.DashboardErrorCodes.BODY_INVALID
                    },
                    "The batch's $arm arm carries ${entries.size} entries; at most $max " +
                        "(datapipelines.visualization.max-visualizations-per-dashboard).",
                    mapOf(
                        "reason" to "too_many",
                        "path" to arm,
                        "count" to entries.size,
                        "max" to max,
                        "config_key" to co.datapipelines.visualization.VisualizationKey.MAX_VISUALIZATIONS_PER_DASHBOARD.path,
                    ),
                )
            }
        }
    }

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

    /** The `{"templates": [...]}` envelope `TemplateImportService` reads. */
    private fun templatesPayload(batch: PromotionWire.Batch): String {
        val root: ObjectNode = MAPPER.createObjectNode()
        root.set<ObjectNode>("templates", MAPPER.createArrayNode().addAll(batch.templates))
        return MAPPER.writeValueAsString(root)
    }

    /**
     * The 140 gate: every batch pipeline whose body declares `checks[]` gets a fresh,
     * unpersisted run on THIS deployment's datasources (see [apply] for why outside the
     * transaction and why unpersisted). Any `fail` or `error` verdict refuses the whole
     * batch with `pipeline.check.failed` — one unit or nothing, exactly like every other
     * §10 pre-validation. There is no override channel: promotion is two deployments
     * trusting each other, and a number nobody verified is not a release.
     */
    private fun gateChecks(
        batch: PromotionWire.Batch,
        workspaceId: java.util.UUID,
        actorId: java.util.UUID,
    ) {
        val deserializer = co.datapipelines.pipeline.PipelineDeserializer()
        batch.pipelines.forEach { payload ->
            val pipeline = deserializer.readOrThrow(payload.toString())
            if (pipeline.checks.isEmpty()) return@forEach
            val version = payload.get("version")?.takeIf { it.isInt }?.asInt() ?: 0
            val outcomes =
                checkRunner.run(
                    workspaceId = workspaceId,
                    // Inert for an unpersisted run — no row is written to key on it.
                    pipelineId = java.util.UUID(0L, 0L),
                    version = version,
                    pipeline = pipeline,
                    parameters = emptyMap(),
                    via = co.datapipelines.pipeline.CheckRunVia.RELEASE,
                    actor = actorId,
                    persist = false,
                )
            val failing = outcomes.filter { it.verdict != co.datapipelines.pipeline.CheckRunVerdict.PASS }
            if (failing.isNotEmpty()) {
                throw ApiException(
                    PipelineErrorCodes.Check.FAILED,
                    "Promotion refused: pipeline '${pipeline.name}' carries release checks and " +
                        "${failing.size} of ${outcomes.size} did not pass on this deployment's datasources.",
                    mapOf(
                        "pipeline" to pipeline.name,
                        "checks" to
                            failing.map { outcome ->
                                mapOf(
                                    "check_id" to outcome.checkId,
                                    "name" to outcome.name,
                                    "observed" to outcome.observed,
                                    "verdict" to outcome.verdict.wire,
                                    "message" to outcome.message,
                                )
                            },
                    ),
                )
            }
        }
    }

    companion object {
        /**
         * enums.md §15 / auth.md §10.1 — a promotion batch this deployment stored. The
         * `auth.` domain, paired with `auth.promotion.rejected`: the two are the promotion
         * CHANNEL's outcomes, recorded beside the credential that gates it.
         */
        const val AUDIT_ACCEPTED = "auth.promotion.accepted"

        private val MAPPER = PipelineJson.objectMapper()
    }
}
