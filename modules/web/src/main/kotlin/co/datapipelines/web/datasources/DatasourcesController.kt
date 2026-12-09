package co.datapipelines.web.datasources

import co.datapipelines.application.datasources.DatasourceCreateService
import co.datapipelines.application.datasources.DatasourcePayloadBinder
import co.datapipelines.application.datasources.DatasourceUpdateService
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DatasourceUsages
import co.datapipelines.datasources.DialectAdapters
import co.datapipelines.datasources.ReferenceVisibility
import co.datapipelines.datasources.pooling.PoolSettings
import co.datapipelines.datasources.visibleDialectProperties
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.Dialect
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.ApiResponse
import co.datapipelines.web.api.PagedData
import co.datapipelines.web.api.Pagination
import co.datapipelines.web.api.currentPrincipal
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The datasource endpoints (rest-api.md §9) under the workspaces model (design §5.3/D8/§6).
 *
 * ## Visibility (§5.3)
 *
 * Every read (list/get/test) resolves the caller's ACTIVE workspace and sees exactly its
 * bound datasources plus all global ones. The predicate is the repository's SQL
 * ([DatasourceRegistry.listVisible]/[getVisible]) — never a controller-side post-filter —
 * so paging totals count exactly the visible set. A workspace-bound datasource of ANOTHER
 * workspace is invisible: by-name access behaves as not-found. The datasource NAME
 * namespace stays flat and global — a cross-workspace create collision is
 * `datasource.validation.duplicate_name`, by design (design §3).
 *
 * ## The D8 gates — [DatasourceWorkspaceRules]
 *
 * One shared component answers "who may write what" for this controller AND the UI's form
 * partial, so the two surfaces cannot drift. The permission floor for the three CUD verbs is
 * [Permission.DATASOURCE_MANAGE] (workspace admin and super admin); the super-admin rules and the
 * config gate are not permissions and live in the rules.
 *
 * ## The registry owns the rest
 *
 * §9 validation with the save-time test pool build, AES-GCM encryption, the in-use delete
 * guard — and POOL INVALIDATION: every write path here crosses `registry.save`, which
 * evicts the pool on update, so a `readonly` flip rebuilds the pool under the new setting
 * at the next lease (design §6; D11/F5 — not widened here).
 */
@RestController
@RequestMapping("/api/v1/datasources")
class DatasourcesController(
    private val datasources: DatasourceRegistry,
    private val rules: DatasourceWorkspaceRules,
    private val registrations: DatasourceCreateService,
    private val updates: DatasourceUpdateService,
    /**
     * 7e — the promoter lens: each rule under `definitions` carries `implemented_by`, the template
     * versions the caller's `template.read` admits (transform-nodes design §8.3). No default —
     * a missed caller must not compile into a listing that names drafts to a promoter.
     */
    private val lens: co.datapipelines.application.lens.PromoterLens,
    // 118 — the learned facts the listing and the detail carry (rest-api §9.7A), the same
    // enrichment the MCP twin uses; 138 §B — both blocks, `facts` AND `definitions`, on both
    // reads, from the same one-store-read the MCP `datasources_list` makes (136 §A). Defaulted so
    // the slice tests that construct this controller by hand keep compiling; the assembled
    // application injects `SemanticsConfiguration`'s bean.
    private val facts: co.datapipelines.application.semantics.FactEnrichment = co.datapipelines.application.semantics.FactEnrichment.NONE,
) {
    /**
     * §9.1 — register. A name already taken is `409 datasource.validation.duplicate_name`
     * (the namespace is global across workspaces, design §3). Binding per D8: `global: true`
     * (admin) or an explicit `workspace` name (accessible to the caller), else the ACTIVE
     * workspace. `readonly` settable by whoever may create.
     *
     * The whole sequence — bind, D8 binding, duplicate-name check, registry save — is
     * [DatasourceCreateService]. It was extracted in 068 because an MCP `datasources_create`
     * called the same path (049's rule: two entry points, one validated path); 094 removed that
     * tool — no credential travels through an agent — so REST is the only programmatic caller
     * again. The extraction stays: the sequence is the same one the bootstrap registrar and the
     * UI form must not diverge from, and folding it back inline would make "one validated path"
     * a claim rather than a structure. What is left here is the HTTP shape (201, the §3.2
     * envelope) and nothing else.
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @RequiredScope(Permission.DATASOURCE_MANAGE)
    fun create(
        @RequestBody body: JsonNode,
    ): ApiResponse<Map<String, Any?>> = ApiResponse.of(registrations.create(body, currentPrincipal()).toResponse())

    /**
     * §9.2 — the listing, workspace-scoped: the active workspace's bound datasources plus
     * all global ones. Paginated with an EXACT total — the visibility predicate ran in SQL,
     * so `total` counts exactly what this principal can see (no post-filter paging leak).
     * Each item carries `facts` and `definitions` (138 §B): the MCP listing has carried both
     * since 136 — a rule is read BEFORE the tables are chosen, so it rides the call every
     * client makes first — and the REST twin appended `facts` on the detail only.
     */
    @GetMapping
    @RequiredScope(Permission.DATASOURCE_READ)
    fun list(
        @RequestParam(required = false) dialect: String?,
        @RequestParam(required = false) offset: Int?,
        @RequestParam(required = false) limit: Int?,
    ): ApiResponse<PagedData<Map<String, Any?>>> {
        val filter =
            dialect?.let { raw ->
                Dialect.entries.firstOrNull { it.wire == raw.trim().uppercase() }
                    ?: throw ApiException(
                        PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                        "Unknown dialect '$raw'.",
                        mapOf("dialect" to raw.take(MAX_ECHOED_VALUE_CHARS), "supported" to Dialect.entries.map { it.wire }),
                    )
            }
        val page = Pagination.clampOffset(offset)
        val size = Pagination.clampLimit(limit)
        val principal = currentPrincipal()
        val workspaceId = principal.requireWorkspace().id
        val visible = datasources.listVisible(filter, workspaceId)
        val templateLens = lens.viewFor(principal).templates
        val items = visible.drop(page).take(size).map { it.toResponse() + blocks(workspaceId, it, templateLens) }
        return ApiResponse.of(PagedData(items, Pagination.of(page, size, visible.size.toLong(), items.size)))
    }

    /**
     * §9.3 — one datasource; a workspace-bound datasource of another workspace is not-found (§5.3).
     * Carries `facts` (118, §9.7A) and `definitions` (138 §B): the datasource-wide learned facts
     * and the workspace's rules naming this datasource, served as stored — this read opens no
     * connection, so there is nothing to recompute drift against.
     */
    @GetMapping("/{name}")
    @RequiredScope(Permission.DATASOURCE_READ)
    fun get(
        @PathVariable name: String,
    ): ApiResponse<Map<String, Any?>> {
        val principal = currentPrincipal()
        val workspaceId = principal.requireWorkspace().id
        val datasource = datasources.getVisible(name, workspaceId) ?: throw ApiErrors.datasourceNotFound(name)
        return ApiResponse.of(datasource.toResponse() + blocks(workspaceId, datasource, lens.viewFor(principal).templates))
    }

    /** The two learned-fact blocks both reads carry, from one store read — the MCP twin's shape exactly. */
    private fun blocks(
        workspaceId: UUID,
        datasource: Datasource,
        templateLens: co.datapipelines.pipeline.ReadLens,
    ): Map<String, Any?> =
        facts.forListing(workspaceId, datasource, templateLens).let { mapOf("facts" to it.facts, "definitions" to it.definitions) }

    /**
     * §9.4 — update, under the D8 gates. `password` optional (omit to keep); `readonly`
     * and `global` optional flags — absent keeps the stored value, present attempts a gated
     * write. Every accepted write crosses `registry.save` → pool eviction.
     */
    @PutMapping("/{name}")
    @RequiredScope(Permission.DATASOURCE_MANAGE)
    fun update(
        @PathVariable name: String,
        @RequestBody body: JsonNode,
    ): ApiResponse<Map<String, Any?>> {
        val principal = currentPrincipal()
        val workspaceId = principal.requireWorkspace().id
        val existing = datasources.getVisible(name, workspaceId) ?: throw ApiErrors.datasourceNotFound(name)
        val globalRequested = DatasourcePayloadBinder.booleanFlag(body, "global")
        val readonlyRequested = DatasourcePayloadBinder.booleanFlag(body, "readonly")
        // The gates, the binding and the save are [DatasourceUpdateService]'s — the same
        // sequence the §4.5 edit dialog runs, in one place since 097 §A. What is left here is
        // the payload shape (§3.1) and the §3.2 envelope.
        val saved =
            updates.update(name, existing, principal, globalRequested, DatasourcePayloadBinder.workspaceNameOf(body)) {
                DatasourcePayloadBinder
                    .bind(body, requirePassword = false, pathName = name)
                    .copy(isReadonly = readonlyRequested ?: existing.isReadonly)
            }
        return ApiResponse.of(saved.toResponse())
    }

    /**
     * §9.5 — soft delete, D8-gated like update; `409 datasource.in_use` while any live
     * pipeline references it **in any version it has ever stored** (061/T79).
     *
     * `details` carries the referencing pipeline names AND the full reverse-scan rows —
     * pipeline, node, the carrying pipeline version and that version's status — the way
     * `template.in_use` does (040 D4). The versions are the load-bearing half: the reference
     * that used to slip through this guard lived in a released v1 that a later v2 had
     * dropped, and "pipeline X" alone would send the operator to look at v2, where the
     * datasource is not mentioned at all.
     */
    @DeleteMapping("/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @RequiredScope(Permission.DATASOURCE_MANAGE)
    @Suppress("ThrowsCount") // a boundary maps each distinct failure to its own catalogued code
    fun delete(
        @PathVariable name: String,
    ) {
        val principal = currentPrincipal()
        val workspaceId = principal.requireWorkspace().id
        val existing = datasources.getVisible(name, workspaceId) ?: throw ApiErrors.datasourceNotFound(name)
        rules.requireGlobalMutationAllowed(principal, existing, name)
        rules.requireMemberDatasourcesGate(principal)

        val result = datasources.delete(name)
        when {
            // 204 — the delete landed.
            result.deleted -> {}

            result.errorCode == PipelineErrorCodes.Datasource.IN_USE -> {
                throw inUse(name, result.usagesVisibleTo(referenceVisibilityOf(principal)))
            }

            else -> {
                throw ApiErrors.datasourceNotFound(name)
            }
        }
    }

    /**
     * `409 datasource.in_use` (§9.5; #873 §F.3 e names both families): the pipeline fields keep their wire —
     * `referencing_pipelines` and each pipeline entry's `pipeline`, `node_id`, `pipeline_version`, `version_status` —
     * and every `references` entry gains `kind` (`pipeline` or `parameter_set`). A parameter-set entry is
     * `{kind, parameter_set, parameter_set_version, version_status, path}`, the selector's `parameters[i].source.datasource`
     * path; `referencing_parameter_sets` lists the distinct sets. Pipeline entries first, then set entries, each in scan order.
     *
     * The delete refusal's details are scoped to the caller's workspaces ([referenceVisibilityOf]): the refusal fires
     * whichever workspace holds a reference, and [usages] names only the ones the caller may read. When none is
     * nameable the lists are empty and the message says only that the datasource is in use — the same body however
     * many references lie outside, and in which workspaces. The message is built from the scoped view alone, so the
     * handler's log line (it logs the message) is scoped too.
     */
    private fun inUse(
        name: String,
        usages: DatasourceUsages,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Datasource.IN_USE,
            if (usages.dashboardReferences.isNotEmpty()) {
                "Datasource '$name' is referenced by ${usages.referencingDashboards.size} dashboard(s) across " +
                    "${usages.dashboardReferences.size} lookup(s), including historical versions. " +
                    "Remove or repoint all references before deleting it."
            } else if (usages.named) {
                "Datasource '$name' is referenced by ${usages.referencingPipelines.size} pipeline(s) across ${usages.references.size}" +
                    " node(s) and ${usages.referencingParameterSets.size} parameter set(s) across ${usages.parameterSetReferences.size}" +
                    " selector(s), including historical versions. Remove or repoint the referencing nodes and selectors before" +
                    " deleting it."
            } else {
                "Datasource '$name' is in use and cannot be deleted."
            },
            datasourceRefusalDetails(name, usages),
        )

    private fun datasourceRefusalDetails(name: String, usages: DatasourceUsages): Map<String, Any> =
        buildMap {
            put("datasource_name", name)
            put("referencing_pipelines", usages.referencingPipelines)
            put("referencing_parameter_sets", usages.referencingParameterSets)
            put("references", datasourceReferenceRows(usages))
            if (usages.dashboardReferences.isNotEmpty()) put("referencing_dashboards", usages.referencingDashboards)
        }

    private fun datasourceReferenceRows(usages: DatasourceUsages): List<Map<String, Any>> =
                    usages.references.map {
                        linkedMapOf(
                            "kind" to "pipeline",
                            "pipeline" to it.pipelineName,
                            "node_id" to it.nodeId,
                            "pipeline_version" to it.pipelineVersion,
                            "version_status" to it.versionStatus,
                        )
                    } +
                    usages.parameterSetReferences.map {
                        linkedMapOf(
                            "kind" to "parameter_set",
                            "parameter_set" to it.parameterSetName,
                            "parameter_set_version" to it.parameterSetVersion,
                            "version_status" to it.versionStatus,
                            "path" to it.path,
                        )
                    } +
                    usages.dashboardReferences.map {
                        linkedMapOf(
                            "kind" to "dashboard",
                            "dashboard" to it.dashboardName,
                            "dashboard_version" to it.dashboardVersion,
                            "version_status" to it.versionStatus,
                            "path" to it.path,
                        )
                    }

    /**
     * §9.6 — live connectivity probe. A connection failure is **data** (`200` with
     * `connected: false`), never an HTTP error; an unknown name is a 404 — and so is a name
     * bound to another workspace (§5.3 visibility).
     *
     * The body is the full wire form of `TestResult` datasources §8.1 documents — `tested_at`,
     * `latency_ms` and `error_class` included; three of the six fields were missing here while
     * the spec's example carried them. Since 061/T84 the probe also RECORDS its outcome on the
     * row (§8.1B), which is what puts it on the list screen.
     */
    @PostMapping("/{name}/test")
    @RequiredScope(Permission.DATASOURCE_TEST)
    fun test(
        @PathVariable name: String,
    ): ApiResponse<Map<String, Any?>> {
        val workspaceId = currentPrincipal().requireWorkspace().id
        datasources.getVisible(name, workspaceId) ?: throw ApiErrors.datasourceNotFound(name)
        val result = datasources.testConnection(name) ?: throw ApiErrors.datasourceNotFound(name)
        return ApiResponse.of(
            mapOf(
                "connected" to result.connected,
                "tested_at" to result.testedAt.toString(),
                "latency_ms" to result.latencyMs,
                "server_version" to result.serverVersion,
                "error" to result.error,
                "error_class" to result.errorClass,
            ),
        )
    }

    /** The outbound shape — every field a reader is entitled to, `password_set` derived, plus the additive `workspace`/`readonly`. */
    fun Datasource.toResponse(): Map<String, Any?> =
        buildMap {
            put("name", name)
            put("display_name", displayName)
            put("description", description)
            put("dialect", dialect.wire)
            put("jdbc_url", jdbcUrl)
            // Top-level `username` stays (§12.1 frozen shape) and is now NULL for the kinds that
            // have none — a private key, a service-account blob, or no credential at all.
            put("username", username)
            // §3.4 additive: WHAT the stored credential is. The secret itself is never here and
            // never will be; `credential.kind` is the fact a client needs to render a form, and
            // `password_set` is derived from it (V13 makes kind='none' ⟺ no stored ciphertext).
            put(
                "credential",
                buildMap {
                    put("kind", credentialKind.wire)
                    username?.let { put("username", it) }
                },
            )
            put("password_set", credentialSet)
            put("query_timeout_seconds", queryTimeoutSeconds)
            // The envelope convention: absent (not null) when the allowlist is empty — which
            // is also today's default behavior for every pre-existing datasource.
            if (introspectionIncludeSchemas.isNotEmpty()) put("introspection_include_schemas", introspectionIncludeSchemas)
            // 109 §B — `properties.dialect` joins the wire: the non-secret keys only, through
            // the §5.6 classification (datasources.md §3.2's shown/hidden table is the
            // contract). The MCP twin reads the same table; the two surfaces do not share this
            // code, so the TABLE is what keeps them honest.
            put(
                "properties",
                mapOf(
                    "hikari" to properties.hikari,
                    "jdbc" to properties.jdbc,
                    "dialect" to visibleDialectProperties(dialect, properties.dialect),
                ),
            )
            // §5 (094) — additive, and NOT a duplicate of `properties.hikari`: that map is what
            // this row STORES (empty for almost every datasource), while `pool` is what the pool
            // actually RUNS with — each catalogued setting's effective value, its unit, and the
            // layer that supplied it (`configured` / `dialect_default` / `application_default` /
            // `hikari_default`). The camelCase keys are HikariCP's own, which is also what a
            // caller writes back under `properties.hikari.*`.
            put("pool", PoolSettings.wire(this@toResponse, DialectAdapters.forDialect(dialect)))
            // Workspaces design §9 — additive: the bound workspace's NAME (null = global)
            // and the readonly flag (machine-readable, D6).
            put("workspace", workspaceName)
            put("readonly", isReadonly)
            // §8.1B (061/T84) — additive: the outcome of the LAST connection test, so a
            // reader learns a credential has stopped working without running one. NULL (not
            // absent) when never tested: "we have never checked" is a fact a client acts on
            // differently from "the field does not exist", and every pre-V9 row is in it.
            put(
                "last_test",
                lastTest?.let {
                    mapOf("tested_at" to it.testedAt.toString(), "ok" to it.ok, "message" to it.message)
                },
            )
        }

    private companion object {
        /** The longest echo of a caller-supplied value in an error message (the `dialect` filter). */
        const val MAX_ECHOED_VALUE_CHARS = 32
    }
}

/**
 * Whose references a datasource-delete refusal may name, for the REST refusal and the UI's delete dialog alike (#873
 * §F.3 e): a super admin reads every workspace; anyone else the workspace this request is authorized in — the one
 * [AuthenticatedPrincipal.requireWorkspace] resolves, never a value the client supplied.
 */
internal fun referenceVisibilityOf(principal: AuthenticatedPrincipal): ReferenceVisibility =
    if (principal.isSuperAdmin) {
        ReferenceVisibility.Everything
    } else {
        ReferenceVisibility.Workspace(principal.requireWorkspace().id)
    }
