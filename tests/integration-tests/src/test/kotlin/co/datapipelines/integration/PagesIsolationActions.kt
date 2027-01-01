package co.datapipelines.integration

import org.springframework.jdbc.core.JdbcOperations
import java.util.UUID

/** One registered operator route: the verb, the path template and the handler that declares it. */
internal data class IsolationRoute(
    val verb: String,
    val pattern: String,
    val handler: String,
) {
    val json = pattern.startsWith(API)
    val tail = pattern.removePrefix(if (json) API else UI)
    val variables = VARIABLE.findAll(tail).map { it.groupValues[1] }.toList()
    val name = "$verb $pattern"

    fun path(
        workspace: UUID,
        keys: Map<String, String>,
    ): String =
        VARIABLE.replace(pattern) { hit ->
            val variable = hit.groupValues[1]
            if (variable == WORKSPACE) workspace.toString() else keys.getValue(variable)
        }

    companion object {
        private const val WORKSPACE = "workspaceId"
        const val API = "/api/system/v1/workspaces/{$WORKSPACE}/"
        const val UI = "/pages-admin/{$WORKSPACE}/"
        private val VARIABLE = Regex("""\{(\w+)}""")

        /** Every Pages operator route whose path carries at least one child identifier. */
        fun childRoutes(mappings: List<Triple<Set<String>, Set<String>, String>>): List<IsolationRoute> =
            mappings
                .flatMap { (patterns, verbs, handler) ->
                    patterns
                        .filter { it.startsWith(API) || it.startsWith(UI) }
                        .flatMap { pattern -> verbs.map { IsolationRoute(it, pattern, handler) } }
                }.filter { it.variables.isNotEmpty() }
                .distinct()
                .sortedBy { it.pattern + " " + it.verb }
    }
}

/**
 * What one request says about the objects it addresses. The versions, hashes and revisions are the true ones of the
 * addressed object, so a refusal can come only from the lookup; every value the body names is local.
 */
internal class IsolationFacts(
    val local: IsolationSide,
    val owner: IsolationSide,
    val keys: Map<String, String>,
    val siteRevision: Long,
) {
    val id: UUID get() = UUID.fromString(keys.getValue("id"))
    val site: UUID get() = UUID.fromString(keys.getValue("site"))

    /** The same facts about a site whose revision has moved. */
    fun at(revision: Long) = IsolationFacts(local, owner, keys, revision)

    fun designName(family: String): String = local.designName(family, if (owner === local) id else local.design(family))
}

/** How to drive one route: its request, the answer of the admitted local control, and what that control must have changed. */
internal class IsolationAction(
    val admitted: Int,
    val query: (IsolationFacts) -> String = { "" },
    val body: (IsolationFacts) -> IsolationBody? = { null },
    /** A second valid request the route accepts, when it could tell a foreign object from an absent one. */
    val variant: ((IsolationFacts) -> IsolationBody?)? = null,
    /** Identifiers of a freshly prepared local object, replacing the seeded ones for the control. */
    val prepare: (IsolationSide) -> Map<String, String> = { emptyMap() },
    /** True when the control changed what it says it changed; null for a route that changes nothing. */
    val readback: ((JdbcOperations, IsolationFacts) -> Boolean)? = null,
)

/** The request of every Pages child route, by transport, verb and path below the workspace. */
@Suppress("TooManyFunctions")
internal class IsolationActions(
    private val local: IsolationSide,
    private val store: JdbcOperations,
) {
    private val table = mutableMapOf<String, IsolationAction>()

    init {
        designs(IsolationSide.PAGES) { local.historyPage() }
        designs(IsolationSide.SHAPES) { local.historyShape() }
        previewAndSample()
        siteReads()
        siteSettings()
        keyedSettings()
        exposure()
        records()
    }

    fun find(route: IsolationRoute): IsolationAction? = table[key(route.json, route.verb, route.tail)]

    fun size() = table.size

    private fun key(
        json: Boolean,
        verb: String,
        tail: String,
    ) = "${if (json) "json" else "ui"} $verb $tail"

    private fun json(
        verb: String,
        tail: String,
        action: IsolationAction,
    ) {
        check(table.put(key(true, verb, tail), action) == null) { "duplicate $verb $tail" }
    }

    private fun ui(
        verb: String,
        tail: String,
        action: IsolationAction,
    ) {
        check(table.put(key(false, verb, tail), action) == null) { "duplicate $verb $tail" }
    }

    private fun designs(
        family: String,
        fresh: () -> UUID,
    ) {
        val prepare = { _: IsolationSide -> mapOf("id" to fresh().toString()) }
        json("GET", "$family/{id}", IsolationAction(OK))
        ui("GET", "$family/{id}", IsolationAction(OK))
        ui("GET", "$family/{id}/edit", IsolationAction(OK))
        val changed = { db: JdbcOperations, f: IsolationFacts -> draftSays(db, family, f, EDITED) }
        json(
            "PUT",
            "$family/{id}",
            IsolationAction(
                OK,
                body = { IsolationHttp.json(draft(family, it)) },
                variant = { IsolationHttp.json(mapOf("body" to edited(family, it))) },
                prepare = prepare,
                readback = changed,
            ),
        )
        ui(
            "POST",
            "$family/{id}/save",
            IsolationAction(
                SEE_OTHER,
                body = { draftForm(family, it, it.owner.hash(family, it.id, IsolationSide.DRAFT_VERSION)) },
                variant = { draftForm(family, it, null) },
                prepare = prepare,
                readback = changed,
            ),
        )
        for ((verb, version, after) in LIFECYCLE) {
            val done = { db: JdbcOperations, f: IsolationFacts -> after(db, family, f.id) }
            json(
                "POST",
                "$family/{id}/$verb",
                IsolationAction(
                    OK,
                    body = { IsolationHttp.json(lifecycle(family, version, it).toMap()) },
                    prepare = prepare,
                    readback = done,
                ),
            )
            ui(
                "POST",
                "$family/{id}/$verb",
                IsolationAction(
                    SEE_OTHER,
                    body = { IsolationHttp.form(*lifecycle(family, version, it).toTypedArray()) },
                    prepare = prepare,
                    readback = done,
                ),
            )
            ui("GET", "$family/{id}/$verb", IsolationAction(OK, query = { "?version=$version" }))
        }
    }

    private fun lifecycle(
        family: String,
        version: Int,
        facts: IsolationFacts,
    ): List<Pair<String, Any>> =
        listOf(
            "version" to version,
            "expected_hash" to facts.owner.hash(family, facts.id, version),
            "expected_revision" to facts.owner.designRevision(family, facts.id),
        )

    private fun edited(
        family: String,
        facts: IsolationFacts,
    ): Map<String, Any> {
        val name = facts.designName(family)
        return if (family == IsolationSide.PAGES) local.pageBody(name, EDITED) else local.shapeBody(name, EDITED)
    }

    private fun draft(
        family: String,
        facts: IsolationFacts,
    ) = mapOf(
        "expected_hash" to facts.owner.hash(family, facts.id, IsolationSide.DRAFT_VERSION),
        "body" to edited(family, facts),
    )

    private fun draftForm(
        family: String,
        facts: IsolationFacts,
        expectedHash: String?,
    ): IsolationBody {
        val body = edited(family, facts)
        return IsolationHttp.form(
            "body" to text(body - "demo"),
            "demo" to body["demo"]?.let(::text),
            "expected_hash" to expectedHash,
        )
    }

    private fun previewAndSample() {
        val version = IsolationSide.CURRENT_VERSION

        fun fields(facts: IsolationFacts) =
            listOf(
                "version" to version,
                "expected_hash" to facts.owner.hash(IsolationSide.PAGES, facts.id, version),
                "records" to "published",
            )
        json("POST", "pages/{id}/preview", IsolationAction(OK, body = { IsolationHttp.json(fields(it).toMap()) }))
        ui("GET", "pages/{id}/preview", IsolationAction(OK))
        ui("POST", "pages/{id}/preview", IsolationAction(OK, body = { IsolationHttp.form(*fields(it).toTypedArray()) }))
        ui(
            "GET",
            "pages/{id}/sample",
            IsolationAction(OK, query = { "?version=$version&hash=${it.owner.hash(IsolationSide.PAGES, it.id, version)}" }),
        )
    }

    private fun siteReads() {
        json("GET", "sites/{site}", IsolationAction(OK))
        ui("GET", "sites/{site}", IsolationAction(OK))
        for (setting in listOf("origin", "enabled", "branding", "store", "grants/{grantId}", "policies/{name}", "editor-shapes/{type}")) {
            ui("GET", "sites/{site}/$setting/edit", IsolationAction(OK))
        }
        // The seeded sites are not held, so reconcile gives its own 409; its success belongs to the `1354-r2.4` matrix.
        val evidence = UUID.randomUUID().toString()
        ui("GET", "sites/{site}/reconcile", IsolationAction(CONFLICT))
        json(
            "POST",
            "sites/{site}/reconcile",
            IsolationAction(
                CONFLICT,
                body = { IsolationHttp.json(mapOf("expected_revision" to it.siteRevision, "evidence_id" to evidence)) },
            ),
        )
        ui(
            "POST",
            "sites/{site}/reconcile",
            IsolationAction(CONFLICT, body = { IsolationHttp.form("expected_revision" to it.siteRevision, "evidence_id" to evidence) }),
        )
    }

    /** One site setting on both transports: `PUT` with a `value`, and the form with its own fields. */
    private fun setting(
        tail: String,
        value: () -> Any,
        form: (Any) -> List<Pair<String, Any?>>,
        prepare: (IsolationSide) -> Map<String, String>,
        readback: (JdbcOperations, IsolationFacts) -> Boolean,
    ) {
        json(
            "PUT",
            "sites/{site}/$tail",
            IsolationAction(
                OK,
                body = { IsolationHttp.json(mapOf("expected_revision" to it.siteRevision, "value" to value())) },
                prepare = prepare,
                readback = readback,
            ),
        )
        ui(
            "POST",
            "sites/{site}/$tail/save",
            IsolationAction(
                SEE_OTHER,
                body = { IsolationHttp.form("expected_revision" to it.siteRevision, *form(value()).toTypedArray()) },
                prepare = prepare,
                readback = readback,
            ),
        )
    }

    private fun siteSettings() {
        val fresh = { side: IsolationSide -> mapOf("site" to side.freshSite().toString()) }
        setting("origin", { "https://${local.next()}.iso1354.test" }, { listOf("value" to it) }, fresh) { db, f ->
            found(db, "SELECT count(*) FROM site_origins WHERE site_id = ? AND authority LIKE 'lcl-%.iso1354.test'", f.site)
        }
        // The seeded site is enabled; the control disables it and the sweep enables it again.
        setting("enabled", { false }, { listOf("value" to it) }, { emptyMap() }) { db, f -> siteHas(db, f, "NOT enabled") }
        val logo = mapOf("alt" to EDITED, "png_base64" to IsolationSide.PNG)
        setting("branding", { logo }, { logo.toList() }, fresh) { db, f -> siteHas(db, f, "branding_json::text LIKE '%$EDITED%'") }
        setting("store", { local.storeValue() }, { listOf("value" to text(it)) }, fresh) { db, f ->
            siteHas(db, f, "binding_id = '${local.at.binding}'")
        }
    }

    private fun keyedSettings() {
        val policy = mapOf("mode" to "public")
        setting("policies/{name}", { policy }, { policy.toList() }, { mapOf("name" to it.next()) }) { db, f ->
            siteHas(db, f, "policies_json::text LIKE '%${f.keys["name"]}%'")
        }
        setting(
            "grants/{grantId}",
            { local.grantValue(local.next()) },
            { listOf("value" to text(it)) },
            { mapOf("grantId" to UUID.randomUUID().toString()) },
        ) { db, f ->
            found(
                db,
                "SELECT count(*) FROM site_exposure_grants WHERE site_id = ? AND grant_id = ?::uuid",
                f.site,
                f.keys["grantId"],
            )
        }
        val shape = mapOf("shape" to local.shapeRef)
        setting("editor-shapes/{type}", { shape }, { shape.toList() }, { mapOf("type" to it.next()) }) { db, f ->
            found(db, "SELECT count(*) FROM site_editor_shapes WHERE site_id = ? AND editor_type = ?", f.site, f.keys["type"])
        }
    }

    private fun exposure() {
        fun fields(facts: IsolationFacts) =
            arrayOf<Pair<String, Any?>>("version" to IsolationSide.CURRENT_VERSION, "expected_revision" to facts.siteRevision)
        val live = "SELECT count(*) FROM site_routes WHERE site_id = ? AND page_id = ? AND active"
        val exposed = { db: JdbcOperations, f: IsolationFacts -> found(db, live, f.site, f.id) }
        val hidden = { db: JdbcOperations, f: IsolationFacts -> !found(db, live, f.site, f.id) }
        val unexposedPage = { side: IsolationSide -> mapOf("id" to side.historyPage().toString()) }
        val exposedPage = { side: IsolationSide -> mapOf("id" to side.historyPage().also(side::expose).toString()) }
        for ((verb, prepare, readback) in listOf(
            Triple("activate", unexposedPage, exposed),
            Triple("deactivate", exposedPage, hidden),
        )) {
            val tail = "sites/{site}/pages/{id}/$verb"
            ui("GET", tail, IsolationAction(OK))
            json(
                "POST",
                tail,
                IsolationAction(OK, body = { IsolationHttp.json(fields(it).toMap()) }, prepare = prepare, readback = readback),
            )
            ui("POST", tail, IsolationAction(SEE_OTHER, body = { IsolationHttp.form(*fields(it)) }, prepare = prepare, readback = readback))
        }
    }

    private fun records() {
        val base = "sites/{site}/types/{type}/records"
        json("GET", base, IsolationAction(OK))
        ui("GET", base, IsolationAction(OK))
        ui("GET", "$base/new", IsolationAction(OK))
        createRecord(base)
        json("GET", "$base/{id}", IsolationAction(OK))
        ui("GET", "$base/{id}", IsolationAction(OK))
        ui("GET", "$base/{id}/edit", IsolationAction(OK))
        val prepare = { side: IsolationSide -> mapOf("id" to side.editedRecord().toString()) }
        val saved = { _: JdbcOperations, f: IsolationFacts -> recordHas(f, "edit_revision = ${EDIT_REVISION + 1}") }
        json(
            "PUT",
            "$base/{id}",
            IsolationAction(
                OK,
                body = { IsolationHttp.json(local.recordValue(local.next(), EDITED) + ("expected_revision" to EDIT_REVISION)) },
                prepare = prepare,
                readback = saved,
            ),
        )
        ui(
            "POST",
            "$base/{id}/save",
            IsolationAction(
                SEE_OTHER,
                body = {
                    IsolationHttp.form(
                        "slug" to local.next(),
                        "shape_version" to local.shapeRef,
                        "expected_revision" to EDIT_REVISION,
                        "field_title" to EDITED,
                    )
                },
                prepare = prepare,
                readback = saved,
            ),
        )
        recordTransitions(base, prepare)
    }

    private fun recordTransitions(
        base: String,
        prepare: (IsolationSide) -> Map<String, String>,
    ) {
        for ((verb, condition) in listOf(
            "publish" to "published_revision = working_revision",
            "withdraw" to "published_revision IS NULL AND NOT archived",
            "archive" to "archived",
        )) {
            val done = { _: JdbcOperations, f: IsolationFacts -> recordHas(f, condition) }
            ui("GET", "$base/{id}/$verb", IsolationAction(OK))
            json(
                "POST",
                "$base/{id}/$verb",
                IsolationAction(
                    OK,
                    body = { IsolationHttp.json(mapOf("expected_revision" to EDIT_REVISION)) },
                    prepare = prepare,
                    readback = done,
                ),
            )
            ui(
                "POST",
                "$base/{id}/$verb",
                IsolationAction(
                    SEE_OTHER,
                    body = { IsolationHttp.form("expected_revision" to EDIT_REVISION) },
                    prepare = prepare,
                    readback = done,
                ),
            )
        }
    }

    private fun createRecord(base: String) {
        val slugs = mutableListOf<String>()
        val created = { _: JdbcOperations, _: IsolationFacts ->
            found(store, "SELECT count(*) FROM content_record_revisions WHERE working_slug = ?", slugs.last())
        }

        fun slug() = local.next().also(slugs::add)
        json(
            "POST",
            base,
            IsolationAction(
                CREATED,
                body = { slug().let { IsolationHttp.json(local.recordValue(it, EDITED), mapOf("Idempotency-Key" to it)) } },
                readback = created,
            ),
        )
        ui(
            "POST",
            base,
            IsolationAction(
                SEE_OTHER,
                body = {
                    slug().let {
                        IsolationHttp.form(
                            "slug" to it,
                            "shape_version" to local.shapeRef,
                            "idempotency_key" to it,
                            "field_title" to EDITED,
                        )
                    }
                },
                readback = created,
            ),
        )
    }

    private fun recordHas(
        facts: IsolationFacts,
        condition: String,
    ) = found(store, "SELECT count(*) FROM content_records WHERE id = ? AND $condition", facts.id)

    private fun siteHas(
        db: JdbcOperations,
        facts: IsolationFacts,
        condition: String,
    ) = found(db, "SELECT count(*) FROM sites WHERE id = ? AND $condition", facts.site)

    private fun text(value: Any): String = IsolationHttp.MAPPER.writeValueAsString(value)

    private data class Step(
        val verb: String,
        val version: Int,
        val after: (JdbcOperations, String, UUID) -> Boolean,
    )

    companion object {
        const val OK = 200
        const val CREATED = 201
        const val SEE_OTHER = 303
        const val CONFLICT = 409
        const val EDITED = "isolation edited"

        /** The edit revision of every seeded record. */
        const val EDIT_REVISION = 3

        private fun found(
            db: JdbcOperations,
            sql: String,
            vararg args: Any?,
        ): Boolean = requireNotNull(db.queryForObject(sql, Long::class.java, *args)) > 0

        private fun versions(family: String) = "${family.dropLast(1)}_versions"

        private fun draftSays(
            db: JdbcOperations,
            family: String,
            facts: IsolationFacts,
            text: String,
        ) = found(
            db,
            "SELECT count(*) FROM ${versions(family)} WHERE object_id = ? AND version = ? AND body_json::text LIKE ?",
            facts.id,
            IsolationSide.DRAFT_VERSION,
            "%$text%",
        )

        private fun status(
            version: Int,
            expected: String,
        ) = { db: JdbcOperations, family: String, id: UUID ->
            found(
                db,
                "SELECT count(*) FROM ${versions(family)} WHERE object_id = ? AND version = ? AND status = ?",
                id,
                version,
                expected,
            )
        }

        private val LIFECYCLE =
            listOf(
                Step("release", IsolationSide.DRAFT_VERSION, status(IsolationSide.DRAFT_VERSION, "RELEASED")),
                Step("switch", IsolationSide.OLD_VERSION) { db, family, id ->
                    found(db, "SELECT count(*) FROM $family WHERE id = ? AND current_version = ?", id, IsolationSide.OLD_VERSION)
                },
                Step("discard", IsolationSide.OLD_VERSION, status(IsolationSide.OLD_VERSION, "DISCARDED")),
                Step("restore", IsolationSide.DISCARDED_VERSION, status(IsolationSide.DISCARDED_VERSION, "RELEASED")),
                Step("purge", IsolationSide.DRAFT_VERSION) { db, family, id ->
                    !found(
                        db,
                        "SELECT count(*) FROM ${versions(family)} WHERE object_id = ? AND version = ?",
                        id,
                        IsolationSide.DRAFT_VERSION,
                    )
                },
            )
    }
}
