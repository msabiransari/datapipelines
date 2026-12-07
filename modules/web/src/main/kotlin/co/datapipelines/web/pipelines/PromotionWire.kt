package co.datapipelines.web.pipelines

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonPropertyOrder
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.fasterxml.jackson.databind.JsonNode

/**
 * The promotion route family's wire shapes (rest-api.md §18, versioning §10).
 *
 * One file, because the SENDER writes exactly what the RECEIVER reads and a shape defined
 * twice drifts. Both halves live in this deployment's own jar — a sender and a receiver are
 * the same build in two postures — so this is a shared type, not a duplicated contract.
 *
 * Wire keys are snake_case and pinned with explicit `@JsonProperty` on all three use-site
 * targets, for the reason `Template`'s KDoc states at length: the Java-Beans
 * second-character rule, Kotlin's `is`-prefix getters and whatever naming strategy the
 * outbound mapper carries would each rewrite these keys silently.
 */
object PromotionWire {
    /**
     * §10.2's answer from the receiver: what it already holds, and what it can accept.
     *
     * `(name, current_version, body_hash)` per pipeline and per template is the whole delta
     * input — version for humans, hash for machines. [datasources] rides along so §10.5's
     * pre-validation costs no second round trip, and [authoringEnabled] so a sender can refuse
     * a misconfigured target before building a batch rather than after pushing one.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Inventory(
        @field:JsonProperty("deployment") @get:JsonProperty("deployment") @param:JsonProperty("deployment")
        val deployment: String,
        @field:JsonProperty("authoring_enabled") @get:JsonProperty("authoring_enabled") @param:JsonProperty("authoring_enabled")
        val authoringEnabled: Boolean,
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
        val pipelines: List<Entry> = emptyList(),
        @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
        val templates: List<Entry> = emptyList(),
        /** Every datasource name visible in the target workspace — §10.5's pre-validation input. */
        @field:JsonProperty("datasources") @get:JsonProperty("datasources") @param:JsonProperty("datasources")
        val datasources: List<String> = emptyList(),
        /**
         * #194 lane D — the target's parameter sets, by name. Defaulted so a sender that
         * predates the engine reads an inventory this receiver still answers.
         */
        @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
        val parameterSets: List<Entry> = emptyList(),
        /**
         * #10 L1c — the target's visualizations, by name. Defaulted so a sender that predates the
         * transfer reads an inventory this receiver still answers.
         */
        @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
        val visualizations: List<Entry> = emptyList(),
        /**
         * #10 L1c — the target's dashboards, by name. The dashboards' "newer than the target" lens arm
         * (D50; the implementation spec's §5) reads THIS.
         */
        @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
        val dashboards: List<Entry> = emptyList(),
        /**
         * #1040 — what this receiver can import of a method-bearing API route (published-mutation-apis §7: "receiver-
         * advertised support for method and request-body mode"; no binding field travels since #1153). Null from a receiver
         * that predates it — and a sender then refuses, before building a batch, to send any POST, PUT or DELETE route:
         * a receiver that does not advertise the method would import it as GET (pre-#1037) or refuse it (#1037).
         */
        @field:JsonProperty("endpoint_capabilities")
        @get:JsonProperty("endpoint_capabilities")
        @param:JsonProperty("endpoint_capabilities")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val endpointCapabilities: EndpointCapabilities? = null,
        /**
         * #523 (promotion-tree-walk R10) — the promotion level this receiver accepts: `1` (one object, or one group of
         * objects whose releases need each other, per step; no APIs). Null from an older receiver, which a sender on this
         * version refuses before any push (R4.1, `pipeline.promotion.steps_unsupported`).
         */
        @field:JsonProperty("promotion_steps") @get:JsonProperty("promotion_steps") @param:JsonProperty("promotion_steps")
        val promotionSteps: Int? = null,
        /**
         * #523 (R10) — per family, one row per object that stores at least one RELEASED version: T, its hash and the
         * pointer word. Null from an older receiver; when [promotionSteps] is 1 or more, a missing member or a missing list
         * is an answer that cannot be decoded (the client's `malformed_response`), never an empty one.
         */
        @field:JsonProperty("stored_releases") @get:JsonProperty("stored_releases") @param:JsonProperty("stored_releases")
        val storedReleases: StoredReleases? = null,
        /**
         * #792 (promotion-tree-walk R4.5) — `true` from a receiver that answers the lake question
         * (`POST /api/v1/promotion/lake-table-states`, rest-api §18.3); a server of this version always writes it. Absent,
         * `null` or `false` is a target that cannot answer, and a sender does not ask it. A boolean, never a level: if the
         * question's cap ever changes, that is a NEW member.
         */
        @field:JsonProperty("lake_table_states") @get:JsonProperty("lake_table_states") @param:JsonProperty("lake_table_states")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val lakeTableStates: Boolean? = null,
    ) {
        /** #792 — whether this target said it answers the lake question; anything but JSON `true` says it cannot. */
        fun canAnswerLakeTableStates(): Boolean = lakeTableStates == true

        /** Pipelines by name; a pipeline the target does not have counts as version 0 (§10.2). */
        fun pipelineByName(): Map<String, Entry> = pipelines.associateBy { it.name }

        /** Templates by id — a template's id IS its name (templates.md §3.1). */
        fun templateById(): Map<String, Entry> = templates.associateBy { it.name }

        /** Parameter sets by name (194d). */
        fun parameterSetByName(): Map<String, Entry> = parameterSets.associateBy { it.name }

        /** Visualizations by name (L1c). */
        fun visualizationByName(): Map<String, Entry> = visualizations.associateBy { it.name }

        /** Dashboards by name (L1c). */
        fun dashboardByName(): Map<String, Entry> = dashboards.associateBy { it.name }
    }

    /**
     * #1040 — the receiver's advertisement for method-bearing routes, still written for a sender older than #523 (level 2:
     * this build's sender plans by the level and does not read it). Every field must hold for such a sender to send one:
     * [methods] names the route methods it imports; [exactPin] that a method entry is pinned to the sender's exact
     * pipeline version and hash, never retargeted; [requestBodyModes] the body modes it understands (`none`, `optional`,
     * `required`). #1153 removed the member that promised exact method grants: this build binds no key on a
     * promotion, so it promises none. A predecessor's grants promise is an unknown member here, ignored; a predecessor
     * SENDER requires it, so it refuses to send this build a method route until it is upgraded (rest-api §18.1).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EndpointCapabilities(
        @field:JsonProperty("methods") @get:JsonProperty("methods") @param:JsonProperty("methods")
        val methods: List<String> = emptyList(),
        @field:JsonProperty("exact_pin") @get:JsonProperty("exact_pin") @param:JsonProperty("exact_pin")
        val exactPin: Boolean = false,
        @field:JsonProperty("request_body_modes")
        @get:JsonProperty("request_body_modes")
        @param:JsonProperty("request_body_modes")
        val requestBodyModes: List<String> = emptyList(),
    )

    /** One inventory row: the identity, the version the target serves, and its content hash. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Entry(
        @field:JsonProperty("name") @get:JsonProperty("name") @param:JsonProperty("name")
        val name: String,
        @field:JsonProperty("current_version") @get:JsonProperty("current_version") @param:JsonProperty("current_version")
        val currentVersion: Int,
        @field:JsonProperty("body_hash") @get:JsonProperty("body_hash") @param:JsonProperty("body_hash")
        val bodyHash: String,
    )

    /**
     * §10.4's batch: one unit, applied by the receiver in one transaction or not at all.
     *
     * [templates] and [pipelines] are already in PUSH ORDER — template versions first, then
     * child pipelines, then their parents. The receiver applies them in the order given and
     * does not re-derive it: the sender owns the closure (§10.4), and a receiver that sorted
     * for itself would be a second implementation of the same rule.
     *
     * [sourceEnv] is the sender's `deployment.name` and [keyFingerprint] a truncated digest of
     * the key it presented (never the key). Both are recorded by the receiver against the
     * import, so a promoted row's provenance survives in the audit trail (R7).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Batch(
        @field:JsonProperty("source_env") @get:JsonProperty("source_env") @param:JsonProperty("source_env")
        val sourceEnv: String,
        @field:JsonProperty("key_fingerprint") @get:JsonProperty("key_fingerprint") @param:JsonProperty("key_fingerprint")
        val keyFingerprint: String,
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        /** Full template version JSON, in `imports_json` closure order (§10.4 step 1). */
        @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
        val templates: List<JsonNode> = emptyList(),
        /** Full pipeline JSON, children before parents (§10.4 steps 2–3). */
        @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
        val pipelines: List<JsonNode> = emptyList(),
        /**
         * level 2 (R10) — the API arm: the releases of ONE route as NODES, read by the receiver row by row like the
         * five arms (§A); [EndpointEntry] is what the sender writes into each. Defaulted to empty so a step of another
         * family, and a level-1 sender's, writes and reads as before.
         */
        @field:JsonProperty("endpoints") @get:JsonProperty("endpoints") @param:JsonProperty("endpoints")
        val endpoints: List<JsonNode> = emptyList(),
        /**
         * #194 lane D — the parameter sets as NODES (rest-api §18.2; a whole §21.4 envelope as an
         * entry is refused by the strict bind), in push order AFTER the templates (a set's pins must
         * resolve) and BEFORE the pipelines — the record's §8.3 order. Defaulted empty so a sender
         * that predates the engine still pushes a batch this receiver accepts.
         */
        @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
        val parameterSets: List<JsonNode> = emptyList(),
        /**
         * #10 L1c — the visualizations as NODES (rest-api §18.2; D61's order: they land after the
         * batch's templates/sets/pipelines and before the dashboards that pin them). Each entry is the
         * version's payload — the body with its lifecycle fields — never the §22 export envelope: the
         * script templates ride the batch's template closure, and the receiver strips the lifecycle
         * keys by name and binds the rest through the family READER. Defaulted empty so a sender that
         * predates the transfer still pushes a batch this receiver accepts.
         */
        @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
        val visualizations: List<JsonNode> = emptyList(),
        /**
         * #10 L1c — the dashboards as NODES, after every visualization they pin (D61's order) — DASHBOARDS
         * alone (O1): a dashboard's pinned visualizations travel as entries of the [visualizations] arm,
         * because this arm's every entry is bound by the receiver with the DASHBOARD reader. The pinned
         * pipelines and set travel BY REFERENCE — a dashboard assumes they were promoted first — and the
         * receiver's validation judges them against the just-landed rows inside its one transaction.
         */
        @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
        val dashboards: List<JsonNode> = emptyList(),
        /**
         * #791 (rest-api §18.2) — the SENDER's resolutions: one row per resolved lake-table position of the `pipelines`
         * and `parameter_sets` entries this batch carries, whole (no cap; the route's byte cap bounds the request). Null
         * (absent on the wire) = an older sender, nothing is compared; an array, EMPTY included = compare. The receiver
         * reads it for equality only — never stored, never logged, never part of SQL — and answers [Applied.lakeWarnings].
         * `NON_NULL`: a sender built without the reader writes today's batch byte for byte.
         */
        @field:JsonProperty("lake_references") @get:JsonProperty("lake_references") @param:JsonProperty("lake_references")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val lakeReferences: List<LakeReference>? = null,
        /**
         * #523 (R10) — one per press, the same in every step of it: the canonical text of a UUID. Null = an older sender,
         * whose batch this receiver refuses whole (`pipeline.promotion.sender_outdated`). `NON_NULL` so a batch built
         * without it writes the older bytes.
         */
        @field:JsonProperty("run_id") @get:JsonProperty("run_id") @param:JsonProperty("run_id")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val runId: String? = null,
    )

    /**
     * #791 — one resolved position of the sender: the object ([family], [name], [version]), its site (exactly one of
     * [nodeId] / [selector]; a row with both or neither is a position this receiver does not know and has no effect), the
     * datasource NAME, the name as [written] and the sender's [resolved] identity. A cross-version wire: unknown members are
     * tolerated, JSON types are strict. No `init` requirement — a constructor that throws is not a binding refusal; the
     * receiver's one structural check (an empty `resolved.namespace`) answers the strict bind's own 400 shape.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeReference(
        @field:JsonProperty("family") @get:JsonProperty("family") @param:JsonProperty("family")
        val family: String,
        @field:JsonProperty("name") @get:JsonProperty("name") @param:JsonProperty("name")
        val name: String,
        @field:JsonProperty("version")
        @get:JsonProperty("version")
        @param:JsonProperty("version", required = true)
        @field:JsonSetter(nulls = Nulls.FAIL)
        @param:JsonSetter(nulls = Nulls.FAIL)
        val version: Int,
        @field:JsonProperty("node_id") @get:JsonProperty("node_id") @param:JsonProperty("node_id")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val nodeId: String? = null,
        @field:JsonProperty("selector") @get:JsonProperty("selector") @param:JsonProperty("selector")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val selector: String? = null,
        @field:JsonProperty("datasource") @get:JsonProperty("datasource") @param:JsonProperty("datasource")
        val datasource: String,
        @field:JsonProperty("written") @get:JsonProperty("written") @param:JsonProperty("written")
        val written: LakeWrittenName,
        @field:JsonProperty("resolved") @get:JsonProperty("resolved") @param:JsonProperty("resolved")
        val resolved: LakeIdentity,
    )

    /** #791 — a lake table name as the SQL writes it: [catalog] and [schema] a string or null (absent = null). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeWrittenName(
        @field:JsonProperty("catalog") @get:JsonProperty("catalog") @param:JsonProperty("catalog")
        val catalog: String? = null,
        @field:JsonProperty("schema") @get:JsonProperty("schema") @param:JsonProperty("schema")
        val schema: String? = null,
        @field:JsonProperty("table") @get:JsonProperty("table") @param:JsonProperty("table")
        val table: String,
    )

    /**
     * #791 — a lake table identity: its namespace segments, outermost first, and its table. Segments travel as an array,
     * never as a dotted string: a quoted name may hold a dot. Strings are never checked for content.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeIdentity(
        /** A `null` segment is a binding refusal (`reason` `missing`), never a null the comparison would trip over. */
        @field:JsonProperty("namespace")
        @get:JsonProperty("namespace")
        @param:JsonProperty("namespace")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        val namespace: List<String>,
        @field:JsonProperty("table") @get:JsonProperty("table") @param:JsonProperty("table")
        val table: String,
    )

    /**
     * #791 — the receiver's comparison of the sender's [Batch.lakeReferences] with its own resolutions. [compared] is
     * false when the request carried no array or the receiver has no lake check (then [total] 0, [rows] empty); [total]
     * is EXACT; [rows] are its first 50, in the order of the landed versions, then `ordinal`.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeWarnings(
        @field:JsonProperty("compared") @get:JsonProperty("compared") @param:JsonProperty("compared")
        val compared: Boolean,
        @field:JsonProperty("total") @get:JsonProperty("total") @param:JsonProperty("total")
        val total: Int = 0,
        @field:JsonProperty("rows") @get:JsonProperty("rows") @param:JsonProperty("rows")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        val rows: List<LakeWarning> = emptyList(),
    ) {
        companion object {
            /** The answer of a receiver that did not compare. */
            val NOT_COMPARED = LakeWarnings(compared = false, total = 0, rows = emptyList())
        }
    }

    /**
     * #791 — one position both sides resolved to different tables: the receiver's own row ([family] … [written]), the
     * FIRST sender identity for its key ([sender]) and the receiver's ([target]).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeWarning(
        @field:JsonProperty("family") @get:JsonProperty("family") @param:JsonProperty("family")
        val family: String,
        @field:JsonProperty("name") @get:JsonProperty("name") @param:JsonProperty("name")
        val name: String,
        @field:JsonProperty("version") @get:JsonProperty("version") @param:JsonProperty("version")
        val version: Int,
        @field:JsonProperty("node_id") @get:JsonProperty("node_id") @param:JsonProperty("node_id")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val nodeId: String? = null,
        @field:JsonProperty("selector") @get:JsonProperty("selector") @param:JsonProperty("selector")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val selector: String? = null,
        @field:JsonProperty("datasource") @get:JsonProperty("datasource") @param:JsonProperty("datasource")
        val datasource: String,
        @field:JsonProperty("written") @get:JsonProperty("written") @param:JsonProperty("written")
        val written: LakeWrittenName,
        @field:JsonProperty("sender") @get:JsonProperty("sender") @param:JsonProperty("sender")
        val sender: LakeIdentity,
        @field:JsonProperty("target") @get:JsonProperty("target") @param:JsonProperty("target")
        val target: LakeIdentity,
    )

    /**
     * level 2 (promotion-tree-walk R10) — one RELEASE of one API as the sender writes it into a step's `endpoints`
     * arm, `pins` appended by the step's payload builder as for every family. The route is named by [path] and [method]
     * (always written, `GET` included); [version] is the release's number on the source, the number it is stored under on
     * every server, and [bodyHash] its stored hash. The four hashed fields follow; the body mode does not travel (the
     * receiver derives it from the pinned release). Nothing about keys travels (#1153, D5): who may call the route is
     * decided on the receiver, by its own bindings.
     *
     * The receiver never binds this type: it reads the arm's entries as JSON nodes, row by row (§A's rows 8 to 10a), so a
     * missing or mistyped member is answered by a row, never by the binder. The members are written in this order.
     */
    @JsonPropertyOrder("path", "method", "version", "body_hash", "pipeline", "pipeline_version", "timeout_seconds", "description")
    data class EndpointEntry(
        @field:JsonProperty("path") @get:JsonProperty("path") @param:JsonProperty("path")
        val path: String,
        @field:JsonProperty("method") @get:JsonProperty("method") @param:JsonProperty("method")
        val method: String,
        @field:JsonProperty("version") @get:JsonProperty("version") @param:JsonProperty("version")
        val version: Int,
        @field:JsonProperty("body_hash") @get:JsonProperty("body_hash") @param:JsonProperty("body_hash")
        val bodyHash: String,
        @field:JsonProperty("pipeline") @get:JsonProperty("pipeline") @param:JsonProperty("pipeline")
        val pipeline: String,
        @field:JsonProperty("pipeline_version") @get:JsonProperty("pipeline_version") @param:JsonProperty("pipeline_version")
        val pipelineVersion: Int,
        @field:JsonProperty("timeout_seconds") @get:JsonProperty("timeout_seconds") @param:JsonProperty("timeout_seconds")
        val timeoutSeconds: Int,
        /** The stored value; the empty string is a value and travels as `""`, never `null`. */
        @field:JsonProperty("description") @get:JsonProperty("description") @param:JsonProperty("description")
        val description: String,
    )

    /** What the receiver reports back: what it stored, per kind. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Applied(
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("source_env") @get:JsonProperty("source_env") @param:JsonProperty("source_env")
        val sourceEnv: String,
        @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
        val templates: Int,
        @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
        val pipelines: Int,
        @field:JsonProperty("endpoints") @get:JsonProperty("endpoints") @param:JsonProperty("endpoints")
        val endpoints: Int = 0,
        @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
        val parameterSets: Int = 0,
        /** #10 L1c — the two transfer families, counted like every other kind. */
        @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
        val visualizations: Int = 0,
        @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
        val dashboards: Int = 0,
        /**
         * #791 — the lake comparison. A receiver on this version ALWAYS sends it; absent (null) = an older receiver, which
         * did not compare — the sender's page reads that as "not compared". `NON_NULL` so a hand-built report without it
         * writes today's reply.
         */
        @field:JsonProperty("lake_warnings") @get:JsonProperty("lake_warnings") @param:JsonProperty("lake_warnings")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val lakeWarnings: LakeWarnings? = null,
        /**
         * #523 (R10) — one row per object of the step, in the order of each object's FIRST entry. A receiver on this
         * version always writes it; nullable on the reading side (an older receiver). What a sender accepts as an answer
         * is the client's rule, not the binder's.
         */
        @field:JsonProperty("objects") @get:JsonProperty("objects") @param:JsonProperty("objects")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val objects: List<AppliedObject>? = null,
        /**
         * level 2 (R9) — of a route this API step CREATED: how many keys a GET of it would serve now, by the target's own
         * bindings, and at how many folders the deciding bindings sit. Both integers of 0 or more when the step's one
         * object has `object_created` true; both ABSENT otherwise (`NON_NULL`), and never written for another family —
         * so a five-family answer keeps its bytes. Two numbers: never which key, never which folder (D5).
         */
        @field:JsonProperty("callable_keys") @get:JsonProperty("callable_keys") @param:JsonProperty("callable_keys")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val callableKeys: Int? = null,
        @field:JsonProperty("bound_nodes") @get:JsonProperty("bound_nodes") @param:JsonProperty("bound_nodes")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val boundNodes: Int? = null,
    )

    /**
     * #523 — `stored_releases`: the five level-1 families, each a list written when empty; level 2 adds
     * [endpoints], the API rows. A level-1 server writes no `endpoints` member (`NON_NULL`), and a sender reads its absence
     * at level 2 or more as an answer it cannot decode, never as an empty list.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class StoredReleases(
        @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
        val templates: List<StoredRelease>? = null,
        @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
        val parameterSets: List<StoredRelease>? = null,
        @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
        val pipelines: List<StoredRelease>? = null,
        @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
        val visualizations: List<StoredRelease>? = null,
        @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
        val dashboards: List<StoredRelease>? = null,
        @field:JsonProperty("endpoints") @get:JsonProperty("endpoints") @param:JsonProperty("endpoints")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val endpoints: List<StoredEndpointRelease>? = null,
    )

    /**
     * level 2 (R10) — one API row of `stored_releases.endpoints`: the route as STORED ([path], [method], always written), T
     * ([newestVersion], the highest stored RELEASED number) with its stored hash, the [pointer] word and the served release
     * ([currentVersion]: JSON `null`, written, unless the pointer is `release`). Exactly these six members: no pinned name,
     * no timeout, no description, no draft, no key. A sender never parses [path]: it compares the two strings.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class StoredEndpointRelease(
        @field:JsonProperty("path") @get:JsonProperty("path") @param:JsonProperty("path")
        val path: String,
        @field:JsonProperty("method") @get:JsonProperty("method") @param:JsonProperty("method")
        val method: String,
        @field:JsonProperty("newest_version") @get:JsonProperty("newest_version") @param:JsonProperty("newest_version")
        val newestVersion: Int,
        @field:JsonProperty("newest_hash") @get:JsonProperty("newest_hash") @param:JsonProperty("newest_hash")
        val newestHash: String,
        @field:JsonProperty("pointer") @get:JsonProperty("pointer") @param:JsonProperty("pointer")
        val pointer: String,
        @field:JsonProperty("current_version") @get:JsonProperty("current_version") @param:JsonProperty("current_version")
        @JsonInclude(JsonInclude.Include.ALWAYS)
        val currentVersion: Int?,
    )

    /**
     * #523 — one stored-release row: the object's identity ([id]; a template's name), the [name] the server shows, T
     * ([newestVersion], the highest stored RELEASED number) with its stored hash, the [pointer] word (`release`, `other`,
     * `none`) and the served release ([currentVersion]: JSON `null`, written, unless the pointer is `release`).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class StoredRelease(
        @field:JsonProperty("id") @get:JsonProperty("id") @param:JsonProperty("id")
        val id: String,
        @field:JsonProperty("name") @get:JsonProperty("name") @param:JsonProperty("name")
        val name: String,
        @field:JsonProperty("newest_version") @get:JsonProperty("newest_version") @param:JsonProperty("newest_version")
        val newestVersion: Int,
        @field:JsonProperty("newest_hash") @get:JsonProperty("newest_hash") @param:JsonProperty("newest_hash")
        val newestHash: String,
        @field:JsonProperty("pointer") @get:JsonProperty("pointer") @param:JsonProperty("pointer")
        val pointer: String,
        @field:JsonProperty("current_version") @get:JsonProperty("current_version") @param:JsonProperty("current_version")
        @JsonInclude(JsonInclude.Include.ALWAYS)
        val currentVersion: Int?,
    )

    /**
     * #523 — one object of a step's answer: [family] (the singular family word), [id], whether this transaction inserted
     * the object's row ([objectCreated]), the release it serves after the save ([servingVersion]: JSON `null`, written,
     * when it serves none) and one [outcomes] row per entry of this object, in the step's order.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AppliedObject(
        @field:JsonProperty("family") @get:JsonProperty("family") @param:JsonProperty("family")
        val family: String,
        @field:JsonProperty("id") @get:JsonProperty("id") @param:JsonProperty("id")
        val id: String,
        @field:JsonProperty("object_created") @get:JsonProperty("object_created") @param:JsonProperty("object_created")
        val objectCreated: Boolean,
        @field:JsonProperty("serving_version") @get:JsonProperty("serving_version") @param:JsonProperty("serving_version")
        @JsonInclude(JsonInclude.Include.ALWAYS)
        val servingVersion: Int?,
        @field:JsonProperty("outcomes") @get:JsonProperty("outcomes") @param:JsonProperty("outcomes")
        val outcomes: List<AppliedOutcome>,
    )

    /** #523 — one entry's fate: [version] and [outcome] (`added` or `unchanged`). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AppliedOutcome(
        @field:JsonProperty("version") @get:JsonProperty("version") @param:JsonProperty("version")
        val version: Int,
        @field:JsonProperty("outcome") @get:JsonProperty("outcome") @param:JsonProperty("outcome")
        val outcome: String,
    ) {
        companion object {
            const val ADDED = "added"
            const val UNCHANGED = "unchanged"
        }
    }

    /** #523 — the pointer words of a stored-release row (R10). */
    object Pointer {
        const val RELEASE = "release"
        const val OTHER = "other"
        const val NONE = "none"
    }

    /**
     * The promotion level this build speaks (R10): 2 — one object, or one group, per step, and an API is a row of its own
     * (level 2: `stored_releases.endpoints` and the API step). A level-2 server answers a level-1 request byte for byte as a
     * level-1 server does.
     */
    const val PROMOTION_STEPS = 2

    /** level 2 (R4.1) — the lowest level a target must report to be sent an API step. */
    const val API_PROMOTION_STEPS = 2

    /**
     * #792 (rest-api §18.3) — the lake question: which of these written lake table names can the target serve for
     * [workspace] (its NAME; the route trims it)? 0 to [MAX_ROWS] rows. A cross-version wire: unknown members are ignored,
     * every declared member is strict. An element is declared nullable so a `null` row reaches the route's own refusal
     * by path, whatever the binder admits.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeTableStatesRequest(
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("rows") @get:JsonProperty("rows") @param:JsonProperty("rows")
        val rows: List<LakeTableStatesRow?>,
    ) {
        companion object {
            /** The most rows one request carries: the route refuses more, the sender asks in batches of this many. */
            const val MAX_ROWS = 500
        }
    }

    /**
     * #792 — one asked position: the datasource NAME and the table as written. A sender writes [written] with its three
     * members, a null as JSON `null`; a receiver reads an omitted `catalog` or `schema` as `null`. Strings are never
     * checked for content: they are only compared.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeTableStatesRow(
        @field:JsonProperty("datasource") @get:JsonProperty("datasource") @param:JsonProperty("datasource")
        val datasource: String,
        @field:JsonProperty("written") @get:JsonProperty("written") @param:JsonProperty("written")
        val written: LakeWrittenName,
    )

    /** #792 — the answer's `data`: one row per asked row, in the order asked (a row asked twice is answered twice). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeTableStatesAnswer(
        @field:JsonProperty("rows") @get:JsonProperty("rows") @param:JsonProperty("rows")
        val rows: List<LakeTableStatesAnswerRow>,
    )

    /**
     * #792 — one answered position: the asked [datasource] and [written] (always its three members), the [state] word
     * (`available`, `absent`, `unresolved`, `not_checked`) and, where the state says so, the identity the target looked
     * for ([resolved]: present for `available` and for an `absent` name the target resolved; omitted otherwise, never
     * written as `null`). The asker matches a row by `datasource` and the three written members, never by position.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeTableStatesAnswerRow(
        @field:JsonProperty("datasource") @get:JsonProperty("datasource") @param:JsonProperty("datasource")
        val datasource: String,
        @field:JsonProperty("written") @get:JsonProperty("written") @param:JsonProperty("written")
        val written: LakeWrittenName,
        @field:JsonProperty("state") @get:JsonProperty("state") @param:JsonProperty("state")
        val state: String,
        @field:JsonProperty("resolved") @get:JsonProperty("resolved") @param:JsonProperty("resolved")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val resolved: LakeIdentity? = null,
    )

    /** #792 — the four state words of an answer row. A reader keeps a row with a word it does not know, to no effect. */
    object LakeTableStateWord {
        const val AVAILABLE = "available"
        const val ABSENT = "absent"
        const val UNRESOLVED = "unresolved"
        const val NOT_CHECKED = "not_checked"
    }
}
