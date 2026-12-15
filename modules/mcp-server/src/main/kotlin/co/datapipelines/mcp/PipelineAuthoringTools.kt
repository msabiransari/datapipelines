package co.datapipelines.mcp

import co.datapipelines.executor.ExecutorJson
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineNameGrammar
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.WriteSurface
import io.modelcontextprotocol.spec.McpSchema
import java.util.UUID

/**
 * The `name` argument's description on both write tools (§6.2.4, §6.2.5).
 *
 * 067 made the name a FOLDER PATH and 077 made the folder mandatory; the schema's `pattern`
 * is [PipelineNameGrammar.pattern] itself — read from the validator, never retyped beside it, so
 * what an agent is told and what the server enforces cannot drift. The prose is what a regex
 * cannot say: which folder to choose, and that choosing one is a decision taken once, because
 * there is no rename.
 */
internal const val NAME_ARG_DESC: String =
    "Machine name, and a FOLDER PATH: 2-10 lower-case '/'-separated segments " +
        "(finance/payments/daily_settlement). A FOLDER IS REQUIRED — a bare 'daily_settlement' is refused with " +
        "pipeline.validation.name_invalid and details.reason='folder_required'; put experiments under test/. The " +
        "root segment says who owns it — list the existing roots with pipelines_list {prefix: ''} and reuse one; " +
        "ASK before minting a new root. Keep a pipeline under the same prefix as the templates it uses. There is " +
        "no rename: the name is the pipeline's identity, so choose the folder now."

/**
 * The **wire shapes** `pipelines_create` and `pipelines_update` share (§6.2.4, §6.2.5): the §3
 * body assembled from the tool arguments, the result payload, and the two long property
 * descriptions both input schemas restate verbatim.
 *
 * This is what is left of `PipelineSaveSupport`, which 056 deleted. Its `validated()` — the
 * deserialize → §12 validate → canonical triple — was the MCP copy of the identical triple
 * `PipelinesController` carried (ARCH-AUDIT S2/D1); that rule is [PipelineService.validate] now,
 * and both surfaces call it. What remained here is genuinely MCP-shaped and belongs on this side
 * of the boundary: a service must not know what a tool result looks like.
 */
internal object PipelineToolPayloads {
    /** The body parser both write tools run the entry-point checks against (139). */
    internal val bodyParser = co.datapipelines.pipeline.PipelineDeserializer()

    /**
     * Assembles the §3 body from the tool arguments.
     *
     * `schema_version` is supplied by the server rather than taken from the agent: §6.2.4's input
     * schema has no such property (and is `additionalProperties: false`), so v1 is the only
     * version an MCP-authored pipeline can be.
     */
    fun bodyJson(args: McpArguments): String {
        val body =
            buildMap<String, Any?> {
                put("schema_version", Pipeline.SUPPORTED_SCHEMA_VERSION)
                put("name", args.requiredString("name"))
                put("display_name", args.requiredString("display_name"))
                put("description", args.string("description") ?: "")
                args.objectArg("parameters")?.let { put("parameters", it) }
                args.objectArg("settings")?.let { put("settings", it) }
                put("nodes", args.requiredList("nodes"))
                // 140 — the §3.3 release checks, passed through verbatim: validation is the
                // server's (§12.12), exactly as for nodes; the tool assembles, never judges.
                args.listArg("checks")?.let { put("checks", it) }
                // #1100 — the §3.4 request-body declaration, forwarded as the schema admitted it: the
                // shared input schema owns its shape (an object; `required` a JSON boolean) and the
                // contract owns its meaning (`{}` and unknown inner keys read as `{"required": false}`).
                // Absent, the document declares no body — on an update that removes the declaration.
                args.objectArg("request_body")?.let { put("request_body", it) }
            }
        return ExecutorJson.write(body)
    }

    /**
     * The create/update response: server-owned metadata plus the stored body (§6.2.4), with
     * the version's lifecycle state since the draft round — an agent must be able to SEE
     * that its update landed as a DRAFT and read the hash to carry into its next write
     * (versioning §7/§12).
     */
    fun response(
        record: PipelineRecord,
        body: String,
        version: PipelineVersionDetail? = null,
        draft: PipelineVersionDetail? = null,
    ): Map<String, Any?> =
        buildMap<String, Any?> {
            put("id", record.id.toString())
            put("name", record.name)
            put("display_name", record.displayName)
            put("description", record.description)
            put("owner_id", record.ownerId.toString())
            put("version", version?.version ?: record.currentVersion)
            // D55/D60: `current_version` is the sticky pointer — **null** until a human
            // releases, and moved only by the events D60 lists (a discard of the version it
            // names falls back to the highest eligible live version or null; an import never
            // moves it). An agent reading it as "the version a dependent would run" gets an
            // honest absence rather than the number of a draft nobody reviewed.
            put("current_version", record.currentVersion)
            // No RELEASED fallback: since D55 a create lands DRAFT, and defaulting the status
            // of a row we did not read to "RELEASED" is precisely the assumption D55 removed.
            put("status", version?.status?.name)
            put("body_hash", version?.bodyHash ?: "")
            put("created_at", record.createdAt)
            put("updated_at", record.updatedAt)
            put("body", McpTools.readTree(body))
            draft?.let {
                put(
                    "draft",
                    mapOf(
                        "version" to it.version,
                        "body_hash" to it.bodyHash,
                        "updated_at" to (it.updatedAt?.toString() ?: ""),
                    ),
                )
            }
        }

    /** The §6.2.4 `nodes` description, restated verbatim by both tools. */
    const val NODES_DESCRIPTION: String =
        "Pipeline nodes. Each node has type (DQL/DML/DDL/PIPELINE), source, template ref, depends_on array, and — for DQL " +
            "only — an optional output block. Omitting output on a DQL node means output.target='caller'; at most " +
            "one node per pipeline may resolve to 'caller'. A node whose data downstream nodes query must declare " +
            "output.target='tempdb' with a table name explicitly. A PIPELINE node instead carries a pipeline ref " +
            "{name, version} pinning an existing pipeline version to execute as a child execution, an optional " +
            "parameters map (typed literals, or '${'$'}{parent_param}' to pass a parent parameter through), and an " +
            "optional output block allowed only when the pinned child has a caller node; it declares neither source " +
            "nor template."

    /** The §6.2.4 `parameters` description, restated verbatim by both tools. */
    const val PARAMETERS_DESCRIPTION: String =
        "Declared pipeline parameters (name -> {type, required, default, description}). This is the ONLY parameter " +
            "declaration point: the full parameter map, defaults applied, is the render context for every template " +
            "the pipeline references."

    /** The §6.2.4 `request_body` description (#1100, pipeline-contract §3.4), restated verbatim by both tools. */
    const val REQUEST_BODY_DESCRIPTION: String =
        "Optional declaration that the pipeline accepts ONE JSON object or array of objects per execution " +
            "(pipeline-contract §3.4) — supplied apart from parameters (pipelines_execute request_body) and read " +
            "only by a SCRIPT node whose inputs bind '@request_body'; such a node is refused without this " +
            "declaration. required is a JSON boolean, false by default: true refuses an execution that supplies " +
            "no body, false lets it run with the input absent. {} declares an optional body; unknown inner keys " +
            "are ignored. Omit request_body for a pipeline that takes no body — pipelines_update replaces the " +
            "whole document, so omitting it there removes the declaration."

    /** The §6.2.4 `request_body.required` description (#1100). */
    const val REQUEST_BODY_REQUIRED_DESCRIPTION: String =
        "true: an execution without a body is refused (pipeline.execution.request_body_invalid, reason " +
            "required). false (the default): the body is optional."

    /**
     * The §6.2.4 `request_body` property, shared verbatim by both input schemas (#1100).
     *
     * An open inner object on purpose: the contract ignores an unknown inner key (a later addition
     * is not a breaking change), so the schema refuses only what the contract cannot read — a
     * declaration that is not an object (a scalar, an array, null) and a `required` that is not a
     * JSON boolean. The tools' top level stays `additionalProperties: false`.
     */
    val REQUEST_BODY_PROPERTY: String =
        """{"type": "object", "description": "$REQUEST_BODY_DESCRIPTION", "properties": """ +
            """{"required": {"type": "boolean", "default": false, "description": "$REQUEST_BODY_REQUIRED_DESCRIPTION"}}}"""

    /** The §6.2.4 `settings` property (#1287), shared verbatim by both authoring input schemas. */
    const val SETTINGS_DESCRIPTION: String =
        "Pipeline-level execution settings (tempdb, query_timeout_seconds, result). Optional settings.result " +
            "declares result reuse (cache: boolean, false by default; declared reuse is inactive in R01 and " +
            "runs independently) and a named retention profile (retention: SHORT, STANDARD, LONG, or EXTENDED; " +
            "cache=true with omitted retention defaults to SHORT; omitted result preserves caller-controlled TTL)."

    const val SETTINGS_RESULT_DESCRIPTION: String =
        "Optional result reuse and retention declaration (pipeline-contract §5.4). Both cache: true and an explicit " +
            "retention require a caller output node. Only cache: true is refused with a local DML, DDL, datasource " +
            "write-back, or managed delivery; a pipeline without it may declare retention there. Unknown nested keys and " +
            "nulls are refused."

    const val SETTINGS_RESULT_CACHE_DESCRIPTION: String =
        "Declare intent to reuse results (default false). In R01 each call still executes independently without sharing."

    const val SETTINGS_RESULT_RETENTION_DESCRIPTION: String =
        "Named result retention profile (uppercase). SHORT and STANDARD are allowed by default; LONG and EXTENDED " +
            "require explicit local deployment policy approval."

    val SETTINGS_PROPERTY: String =
        """{"type": "object", "description": "$SETTINGS_DESCRIPTION", "properties": {"result": """ +
            """{"type": "object", "description": "$SETTINGS_RESULT_DESCRIPTION", "properties": {""" +
            """"cache": {"type": "boolean", "description": "$SETTINGS_RESULT_CACHE_DESCRIPTION"}, """ +
            """"retention": {"type": "string", "enum": ["SHORT", "STANDARD", "LONG", "EXTENDED"], """ +
            """"description": "$SETTINGS_RESULT_RETENTION_DESCRIPTION"}}, "additionalProperties": false}}}"""

    /** The §6.2.4 `checks` description (140, pipeline-contract §3.3), restated verbatim by both tools. */
    const val CHECKS_DESCRIPTION: String =
        "Release checks (pipeline-contract §3.3): at most 20 objects, each {id, name, datasource, sql, expected} — " +
            "id [a-z0-9_]{1,63} unique in the body, name 1-200 chars, sql ONE read-only statement. expected.kind is " +
            "value (single numeric cell compared with absolute tolerance, default 0), range (the cell within min..max " +
            "inclusive), or rows (the statement's row count equals rows). Every :name bind must name a DECLARED " +
            "pipeline parameter (the calculator context is not available to a check); \${} interpolation is refused " +
            "(a check has no rendering); tempdb is not a check datasource. You supply the query and the expectation, " +
            "never an observed value — run them with pipelines_run_checks, and only the server's run produces " +
            "observed."
}

/** `pipelines_create` (mcp-server.md §6.2.4). Permission: `pipeline.create`. */
class PipelinesCreateTool(
    private val pipelines: PipelineService,
    /**
     * The folder tree, for the 094 new-root rule alone — the SAME one-level query
     * `pipelines_list {prefix: ""}` serves the agent, so the roots the refusal names are exactly
     * the roots the agent would have seen had it looked first.
     */
    private val tree: PipelineRepository,
    /**
     * 139's table-learning check. Null only outside the assembled application (the launcher
     * precedent) — wherever the tools exist, the autoconfiguration has wired it.
     */
    private val tableLearning: TableLearningCheck? = null,
) : McpTool {
    override val definition: McpSchema.Tool =
        McpTools.tool(
            name = "pipelines_create",
            description =
                "Create a new pipeline. The body must satisfy the Pipeline Contract: nodes must form a DAG; at most one " +
                    "DQL node may resolve to output.target='caller' (a node that omits its output block resolves to " +
                    "'caller' by default); zero caller nodes is legal for pure write-back pipelines; all datasource " +
                    "references must exist in this environment; all template references must exist and dry-render " +
                    "against the declared parameters. A node may also be type='CALCULATOR': it evaluates one catalog " +
                    "function and writes a typed value into the execution Context under context_key, which downstream " +
                    "nodes bind as :context_key — call calculators_list first for the kinds and their input names, and " +
                    "remember that a node referencing another node's context_key must depend_on it. A NEW top-level " +
                    "folder is refused until you confirm it: reuse an existing root, or ask the person first and " +
                    "then pass confirm_new_root: true. The server checks what you learned: a body whose template " +
                    "names a table this key never datasources_get_columns'd is refused " +
                    "pipeline.validation.table_not_learned with the clearing calls listed, and a raw-date door (two " +
                    "DATE parameters, no period parameter, no window calculator) is refused " +
                    "pipeline.validation.door_unacknowledged until you pass door_acknowledged: true. Returns the " +
                    "created pipeline with server-assigned id and version 1, which lands as a DRAFT: run it straight " +
                    "away, then STOP — a human releases it from the UI, and no tool releases anything. Optional " +
                    "request_body declares that the pipeline accepts one JSON object or array of objects per " +
                    "execution, read by a SCRIPT node binding '@request_body': {\"required\": true} refuses an " +
                    "execution without one; required defaults to false.",
            schema = SCHEMA,
        )

    override fun call(
        args: McpArguments,
        ctx: McpToolContext,
    ): Any {
        // 094 addendum, and BEFORE the write: a root nobody has used is a permanent decision
        // (there is no rename), so an agent must have been told yes. `test/` is exempt.
        val workspaceId = ctx.principal.requireWorkspace().id
        NewRootConfirmation.require(
            name = args.string("name"),
            confirmed = args.boolean(NewRootConfirmation.ARG),
            code = PipelineErrorCodes.Validation.NEW_ROOT_REQUIRES_CONFIRMATION,
        ) { tree.listFolder(workspaceId).folders.map { it.segment } }
        // 139 §C then §A — the entry-point checks, before any write: the door first (a pure
        // read of the body being saved), then the table-learning read (catalog + audit rows).
        val bodyJson = PipelineToolPayloads.bodyJson(args)
        val parsed = PipelineToolPayloads.bodyParser.readOrThrow(bodyJson)
        DoorAcknowledgment.require(parsed, args.boolean(DoorAcknowledgment.ARG))
        tableLearning?.require(workspaceId, ctx.principal.keyId, parsed)
        // The authoring capability check (versioning §5.5), the §12 validation and the write are
        // all PipelineService.create's — the same call PUT /pipelines makes.
        val saved =
            pipelines.create(
                workspaceId,
                bodyJson,
                ctx.principal.userId,
                // The MCP surface stamp (V20): MCP is API-key-authenticated, so only the tool
                // knows the write arrived over MCP — the auth method alone cannot tell.
                WriteSurface.MCP,
            )
        // D55: version 1 landed DRAFT, so the create response carries the draft pointer too —
        // the same shape an update returns, so an agent's next write reads one place for the hash.
        return PipelineToolPayloads.response(saved.record, saved.bodyJson, saved.version, saved.draft)
    }

    private companion object {
        val SCHEMA =
            """
            {
              "type": "object",
              "required": ["name", "display_name", "nodes"],
              "properties": {
                "name": {"type": "string", "pattern": "${PipelineNameGrammar.pattern}", "description": "${NAME_ARG_DESC}"},
                "display_name": {"type": "string"},
                "description": {"type": "string"},
                "parameters": {"type": "object", "description": "${PipelineToolPayloads.PARAMETERS_DESCRIPTION}"},
                "settings": ${PipelineToolPayloads.SETTINGS_PROPERTY},
                "nodes": {"type": "array", "description": "${PipelineToolPayloads.NODES_DESCRIPTION}"},
                "checks": {"type": "array", "description": "${PipelineToolPayloads.CHECKS_DESCRIPTION}"},
                "request_body": ${PipelineToolPayloads.REQUEST_BODY_PROPERTY},
                "confirm_new_root": {"type": "boolean", "description": "${NewRootConfirmation.ARG_DESC}"},
                "door_acknowledged": {"type": "boolean", "description": "${DoorAcknowledgment.ARG_DESC}"}
              },
              "additionalProperties": false
            }
            """.trimIndent()
    }
}

/**
 * `pipelines_update` (mcp-server.md §6.2.5). Permission: `pipeline.update`.
 *
 * "Same input as `pipelines_create` plus required `id` and `expected_hash`. Returns the new version. Same save-time
 * validation applies."
 *
 * Since the draft round (versioning §3.2/§7) an update always writes the DRAFT branch: the
 * first write after a release copies the released version to a draft, later writes
 * overwrite that one draft in place — an agent iterating produces ONE draft row it keeps
 * overwriting, not a version per save. **The agent never releases** (D4): leave the draft
 * for a human to review and release from the UI. `expected_hash` is the `body_hash` the
 * caller read (from `pipelines_get` or a previous update's result) — the precondition that
 * makes two writers (two agents, an agent and a human, two tabs) never silently overwrite
 * each other; on `pipeline.version.conflict`, re-read and rebase, never retry blindly.
 *
 * 139: the entry-point checks run here exactly as at create — [DoorAcknowledgment] (the
 * `door_acknowledged` flag, an update CAN change a body's parameters, unlike its name) and
 * [TableLearningCheck] — both before the draft write.
 */
class PipelinesUpdateTool(
    private val pipelines: PipelineService,
    /** 139's table-learning check — null only outside the assembled application. */
    private val tableLearning: TableLearningCheck? = null,
) : McpTool {
    override val definition: McpSchema.Tool =
        McpTools.tool(
            name = "pipelines_update",
            description =
                "Update an existing pipeline by writing its DRAFT — the first update after a release creates the draft " +
                    "(copy-on-write); later updates overwrite that same draft in place. Requires expected_hash: the " +
                    "body_hash you read (pipelines_get, or a previous update's result) for the version you based your " +
                    "edit on. The result carries status='DRAFT' — your work is NOT released; a human releases it from " +
                    "the UI. On pipeline.version.conflict someone modified it after you loaded it: re-read, rebase, " +
                    "retry; never retry blindly. The body takes the same node types as pipelines_create, CALCULATOR " +
                    "included (calculators_list has the kinds); no extra arguments are needed for one. The same " +
                    "entry-point checks apply: a body naming a table this key never datasources_get_columns'd is " +
                    "refused pipeline.validation.table_not_learned, and a raw-date door is refused " +
                    "pipeline.validation.door_unacknowledged until door_acknowledged: true. Every update sends the WHOLE " +
                    "document: request_body (the body declaration; required defaults to false) is kept only if you " +
                    "send it again, so carry it forward from pipelines_get — omitting it removes the declaration.",
            schema = SCHEMA,
        )

    override fun call(
        args: McpArguments,
        ctx: McpToolContext,
    ): Any {
        val id: UUID = args.requiredUuid("id")
        // 139 §C then §A — the same entry-point checks pipelines_create runs, before the write.
        val bodyJson = PipelineToolPayloads.bodyJson(args)
        val parsed = PipelineToolPayloads.bodyParser.readOrThrow(bodyJson)
        DoorAcknowledgment.require(parsed, args.boolean(DoorAcknowledgment.ARG))
        tableLearning?.require(ctx.principal.requireWorkspace().id, ctx.principal.keyId, parsed)
        val saved =
            pipelines.update(
                workspaceId = ctx.principal.requireWorkspace().id,
                pipelineId = id,
                bodyJson = bodyJson,
                expectedHash = args.requiredString("expected_hash"),
                actor = ctx.principal.userId,
                via = WriteSurface.MCP,
            )
        // A no-op update (versioning §5.1) reports status RELEASED and carries NO draft
        // pointer — the body already equals the released one, nothing was opened. That branch
        // is the service's now; PUT /pipelines/{id} spelled it identically before 056.
        return PipelineToolPayloads.response(saved.record, saved.bodyJson, saved.version, saved.draft)
    }

    private companion object {
        val SCHEMA =
            """
            {
              "type": "object",
              "required": ["id", "expected_hash", "name", "display_name", "nodes"],
              "properties": {
                "id": {"type": "string", "format": "uuid", "description": "Pipeline to update."},
                "expected_hash": {"type": "string", "description": "The body_hash of the version this edit is based on — pipelines_get or the previous update's result. A mismatch is a 409 conflict; re-read and rebase."},
                "name": {"type": "string", "pattern": "${PipelineNameGrammar.pattern}", "description": "${NAME_ARG_DESC}"},
                "display_name": {"type": "string"},
                "description": {"type": "string"},
                "parameters": {"type": "object", "description": "${PipelineToolPayloads.PARAMETERS_DESCRIPTION}"},
                "settings": ${PipelineToolPayloads.SETTINGS_PROPERTY},
                "nodes": {"type": "array", "description": "${PipelineToolPayloads.NODES_DESCRIPTION}"},
                "checks": {"type": "array", "description": "${PipelineToolPayloads.CHECKS_DESCRIPTION}"},
                "request_body": ${PipelineToolPayloads.REQUEST_BODY_PROPERTY},
                "door_acknowledged": {"type": "boolean", "description": "${DoorAcknowledgment.ARG_DESC}"}
              },
              "additionalProperties": false
            }
            """.trimIndent()
    }
}
