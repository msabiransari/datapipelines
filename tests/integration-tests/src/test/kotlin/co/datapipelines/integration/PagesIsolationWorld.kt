package co.datapipelines.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

/** One request body: its media type, its text, and the headers the route needs beside it. */
internal data class IsolationBody(
    val contentType: String,
    val text: String,
    val headers: Map<String, String> = emptyMap(),
)

internal data class IsolationResponse(
    val status: Int,
    val location: String?,
    val body: String,
    val cacheControl: String,
)

/** Sends operator requests with the session cookie and valid CSRF; a rate-limit answer is retried, never judged. */
internal class IsolationHttp(
    private val port: Int,
) {
    fun send(
        jwt: String,
        verb: String,
        path: String,
        body: IsolationBody? = null,
    ): IsolationResponse {
        repeat(ATTEMPTS) {
            val answer = once(jwt, verb, path, body)
            if (answer.status != TOO_MANY) return answer
            Thread.sleep(LIMITER_WINDOW_MS)
        }
        error("$verb $path stayed rate limited")
    }

    private fun once(
        jwt: String,
        verb: String,
        path: String,
        body: IsolationBody?,
    ): IsolationResponse {
        val session =
            mapOf(
                "Cookie" to E2eSession.cookieHeader(jwt),
                E2eSession.CSRF_HEADER to E2eSession.CSRF_TOKEN,
                "Origin" to "https://${PagesPermissionSeamSupport.PLATFORM_HOST}",
            )
        val raw =
            PagesHostDispatchTestSupport.rawHttp(
                port,
                verb,
                path,
                PagesPermissionSeamSupport.PLATFORM_HOST,
                body?.contentType,
                body?.text,
                session + body?.headers.orEmpty(),
            )
        return IsolationResponse(raw.status, raw.header("location"), raw.body, raw.header("cache-control").orEmpty())
    }

    /** A JSON call that must succeed; answers its `data` node. */
    fun data(
        jwt: String,
        verb: String,
        path: String,
        json: Any,
        headers: Map<String, String> = emptyMap(),
    ): JsonNode {
        val answer = send(jwt, verb, path, json(json, headers))
        check(answer.status in SUCCESS) { "$verb $path answered ${answer.status}: ${answer.body}" }
        return MAPPER.readTree(answer.body).path("data")
    }

    companion object {
        val MAPPER = ObjectMapper()
        private const val ATTEMPTS = 5
        private const val TOO_MANY = 429
        private const val LIMITER_WINDOW_MS = 1_100L
        private val SUCCESS = 200..299

        fun json(
            value: Any,
            headers: Map<String, String> = emptyMap(),
        ) = IsolationBody("application/json", MAPPER.writeValueAsString(value), headers)

        fun form(vararg fields: Pair<String, Any?>) =
            IsolationBody(
                "application/x-www-form-urlencoded",
                (fields.toList() + ("_csrf" to E2eSession.CSRF_TOKEN))
                    .filter { it.second != null }
                    .joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v.toString(), StandardCharsets.UTF_8)}" },
            )
    }
}

/** The members of the two workspaces: three postures with the local workspace selected, and the foreign author. */
internal class IsolationMembers(
    rig: PagesIsolationRig.Booted,
) {
    private val member = UUID.randomUUID()
    private val dual = UUID.randomUUID()
    private val superAdmin = UUID.randomUUID()
    val postures: Map<String, String>
    val foreignAuthor: String

    init {
        fun seed(
            id: UUID,
            isAdmin: Boolean,
            vararg workspaces: UUID,
        ) {
            rig.jdbc.execute(
                ConnectionCallback { conn ->
                    SharedE2e.insertHumanUser(
                        connection = conn,
                        id = id,
                        email = email(id),
                        displayName = "Isolation Member",
                        provider = "local",
                        providerSubject = email(id),
                        isActive = true,
                        isAdmin = isAdmin,
                    )
                },
            )
            workspaces.forEach {
                rig.jdbc.update("INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'workspace_admin')", it, id)
            }
            E2eSession.seedAuthenticator(rig.dbUrl, rig.postgres.username, rig.postgres.password, id.toString(), epoch = 1)
        }
        seed(member, false, rig.local.workspace)
        seed(dual, false, rig.local.workspace, rig.foreign.workspace)
        seed(superAdmin, true, rig.local.workspace)
        postures =
            linkedMapOf(
                "member" to jwt(member, rig.local.workspaceName),
                "dual-member" to jwt(dual, rig.local.workspaceName),
                "super-admin" to jwt(superAdmin, rig.local.workspaceName),
            )
        foreignAuthor = jwt(dual, rig.foreign.workspaceName)
    }

    private fun email(id: UUID) = "iso-$id@iso1354.test"

    private fun jwt(
        id: UUID,
        workspace: String,
    ) = E2eSession.jwt(
        PagesPermissionSeamSupport.JWT_SECRET,
        id.toString(),
        email(id),
        workspace = workspace,
        mfaAt = Instant.now().epochSecond,
        mfaEpoch = 1,
        seedAuthenticator = false,
    )
}

/**
 * One workspace's Pages objects, authored through the product's own System JSON routes.
 *
 * Every design carries the same history, so one object can serve every lifecycle verb: version 1 released, version 2
 * released and current, version 3 discarded, version 4 the draft.
 */
@Suppress("TooManyFunctions")
internal class IsolationSide(
    private val http: IsolationHttp,
    private val jdbc: JdbcOperations,
    val at: PagesIsolationRig.Coordinates,
    val jwt: String,
) {
    private val api = "/api/system/v1/workspaces/${at.workspace}"
    private var serial = 0
    val type = "${at.label}-type"
    val policy = "${at.label}-policy"
    val grant: UUID = UUID.randomUUID()
    val shapeName = "${at.label.replaceFirstChar(Char::uppercase)}Faq"
    val shapeRef = "$shapeName@1"

    /** Unexposed page and shape with the full version history, a page exposed on the site, and a published record under edit. */
    lateinit var page: UUID
    lateinit var exposedPage: UUID
    lateinit var shape: UUID
    lateinit var record: UUID

    fun seed(): IsolationSide {
        val base = design(SHAPES, shapeBody(shapeName, "Title"))
        release(SHAPES, base, 1)
        setting("editor-shapes/$type", mapOf("shape" to shapeRef))
        setting("grants/$grant", grantValue(type))
        setting("policies/$policy", mapOf("mode" to "public"))
        setting("branding", mapOf("alt" to "${at.label} logo", "png_base64" to PNG))
        record = editedRecord()
        page = historyPage()
        shape = historyShape()
        exposedPage = historyPage().also(::expose)
        return this
    }

    fun next(): String = "${at.label}-n${++serial}"

    fun siteRevision(site: UUID = at.site): Long =
        requireNotNull(jdbc.queryForObject("SELECT revision FROM sites WHERE id = ?", Long::class.java, site))

    fun designRevision(
        family: String,
        id: UUID,
    ): Long = requireNotNull(jdbc.queryForObject("SELECT revision FROM $family WHERE id = ?", Long::class.java, id))

    /** The seeded design of a family. */
    fun design(family: String): UUID = if (family == PAGES) page else shape

    fun designName(
        family: String,
        id: UUID,
    ): String = requireNotNull(jdbc.queryForObject("SELECT name FROM $family WHERE id = ?", String::class.java, id))

    fun hash(
        family: String,
        id: UUID,
        version: Int,
    ): String =
        requireNotNull(
            jdbc.queryForObject(
                "SELECT body_hash FROM ${family.dropLast(1)}_versions WHERE object_id = ? AND version = ?",
                String::class.java,
                id,
                version,
            ),
        )

    fun grantValue(source: String) =
        mapOf(
            "source" to source,
            "store_binding_id" to at.binding.toString(),
            "shape" to shapeRef,
            "fields" to listOf("title"),
            "predicate" to "published_records",
            "audience" to "public",
            "enabled" to true,
        )

    fun storeValue() =
        mapOf(
            "binding_id" to at.binding.toString(),
            "host" to at.host,
            "port" to at.port,
            "database" to at.database,
            "schema" to at.schema,
            "reader_secret_ref" to at.readerRef,
            "writer_secret_ref" to at.writerRef,
        )

    fun shapeBody(
        name: String,
        label: String,
    ) = mapOf(
        "name" to name,
        "fields" to listOf(mapOf("id" to "title", "label" to label, "type" to "STRING", "nullable" to false)),
        "projections" to mapOf("public" to listOf("title"), "editor" to listOf("title")),
    )

    fun pageBody(
        name: String,
        title: String,
    ): Map<String, Any> =
        mapOf(
            "name" to name,
            "site" to at.siteName,
            "route" to "/${name.lowercase()}",
            "title" to title,
            "metadata" to mapOf("description" to title, "index" to false),
            "layout" to "single-column@1",
            "theme" to mapOf("preset" to "light"),
            "access_policy" to "public-directory",
            "slots" to
                mapOf(
                    "main" to
                        listOf(
                            mapOf(
                                "id" to "t1",
                                "component" to "table@1",
                                "binding" to "items",
                                "props" to
                                    mapOf("caption" to title, "columns" to listOf(mapOf("field" to "title", "label" to "Title"))),
                            ),
                        ),
                ),
            "parameters" to emptyMap<String, Any>(),
            "bindings" to
                mapOf("items" to mapOf("type" to type, "records" to "$shapeRef/public", "cardinality" to "many", "required" to true)),
            "demo" to mapOf("inputs" to emptyMap<String, Any>(), "rows" to mapOf("items" to listOf(mapOf("title" to title)))),
        )

    fun historyPage(): UUID = newName("Page").let { name -> history(PAGES) { pageBody(name, "${at.label} title $it") } }

    fun historyShape(): UUID = newName("Shape").let { name -> history(SHAPES) { shapeBody(name, "${at.label} label $it") } }

    /** Exposes a version of the page on the site, by default the current one. */
    fun expose(
        id: UUID,
        version: Int = CURRENT_VERSION,
    ) {
        http.data(
            jwt,
            "POST",
            "$api/sites/${at.site}/pages/$id/activate",
            mapOf("version" to version, "expected_revision" to siteRevision()),
        )
    }

    /** A record that was published and then edited again: edit revision 3, published value older than the working one. */
    fun editedRecord(): UUID {
        val slug = next()
        val records = "$api/sites/${at.site}/types/$type/records"
        val created =
            http.data(jwt, "POST", records, recordValue(slug, "${at.label} published value"), mapOf("Idempotency-Key" to slug))
        val id = UUID.fromString(created.path("id").asText())
        http.data(jwt, "POST", "$records/$id/publish", mapOf("expected_revision" to 1))
        http.data(jwt, "PUT", "$records/$id", recordValue(slug, "${at.label} working value") + ("expected_revision" to 2))
        return id
    }

    /** A published record of any source type and shape. */
    fun publishedRecord(
        source: String,
        shape: String,
        values: Map<String, Any>,
    ) {
        val slug = next()
        val records = "$api/sites/${at.site}/types/$source/records"
        val body = mapOf("slug" to slug, "shape_version" to shape, "values" to values)
        val id = http.data(jwt, "POST", records, body, mapOf("Idempotency-Key" to slug)).path("id").asText()
        http.data(jwt, "POST", "$records/$id/publish", mapOf("expected_revision" to 1))
    }

    /** Saves the next draft of a page whose latest version is released. */
    fun saveDraft(
        id: UUID,
        body: Map<String, Any>,
    ) {
        http.data(jwt, "PUT", "$api/$PAGES/$id", mapOf("body" to body))
    }

    fun recordValue(
        slug: String,
        title: String,
    ): Map<String, Any> = mapOf("slug" to slug, "shape_version" to shapeRef, "values" to mapOf("title" to title))

    /** A disabled site with no settings, for the controls that change one setting. */
    fun freshSite(): UUID = UUID.fromString(http.data(jwt, "POST", "$api/sites", mapOf("name" to next())).path("id").asText())

    fun setting(
        path: String,
        value: Any,
    ) = http.data(jwt, "PUT", "$api/sites/${at.site}/$path", mapOf("expected_revision" to siteRevision(), "value" to value))

    private fun newName(kind: String) = "${at.label.replaceFirstChar(Char::uppercase)}$kind${++serial}"

    private fun history(
        family: String,
        body: (Int) -> Map<String, Any>,
    ): UUID {
        val id = design(family, body(1))
        release(family, id, 1)
        for (version in CURRENT_VERSION..DISCARDED_VERSION) {
            http.data(jwt, "PUT", "$api/$family/$id", mapOf("body" to body(version)))
            release(family, id, version)
        }
        transition(family, id, "switch", CURRENT_VERSION)
        transition(family, id, "discard", DISCARDED_VERSION)
        http.data(jwt, "PUT", "$api/$family/$id", mapOf("body" to body(DRAFT_VERSION)))
        return id
    }

    fun design(
        family: String,
        body: Map<String, Any>,
    ): UUID = UUID.fromString(http.data(jwt, "POST", "$api/$family", mapOf("body" to body)).path("id").asText())

    fun release(
        family: String,
        id: UUID,
        version: Int,
    ) = transition(family, id, "release", version)

    private fun transition(
        family: String,
        id: UUID,
        verb: String,
        version: Int,
    ) = http.data(
        jwt,
        "POST",
        "$api/$family/$id/$verb",
        mapOf("version" to version, "expected_hash" to hash(family, id, version), "expected_revision" to designRevision(family, id)),
    )

    companion object {
        const val PAGES = "pages"
        const val SHAPES = "shapes"
        const val OLD_VERSION = 1
        const val CURRENT_VERSION = 2
        const val DISCARDED_VERSION = 3
        const val DRAFT_VERSION = 4

        /** A valid one-pixel PNG. */
        val PNG: String by lazy {
            val image = java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val out = java.io.ByteArrayOutputStream()
            check(javax.imageio.ImageIO.write(image, "png", out))
            java.util.Base64
                .getEncoder()
                .encodeToString(out.toByteArray())
        }
    }
}
