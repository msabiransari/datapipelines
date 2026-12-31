package co.datapipelines.integration

import co.datapipelines.pages.PreviewRedisScripts
import co.datapipelines.pages.RecordService
import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.NewPipeline
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.WriteSurface
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID

/** The two callers of the preview mint: System JSON and the CSRF form. */
internal enum class MintTransport { JSON, FORM }

/** One saved page version and the text its exchanged preview must show. */
internal class MintTarget(
    val page: UUID,
    val version: Int,
    val hash: String,
    val marker: String,
    val inputs: Map<String, String> = emptyMap(),
)

/** What a caller reads in a mint answer, whichever transport carried it. */
internal class MintAnswer(
    val status: Int,
    val code: String?,
    val setting: String?,
    val handoff: String?,
    val body: String,
)

/**
 * One admitted application of the installation. It reaches Redis through its own [link], so a test can lose the reply of its
 * preview mint without touching the other peer.
 */
internal class MintPeer(
    val name: String,
    private val fleet: PagesMintFleet,
    private var settings: Map<String, String>,
) : AutoCloseable {
    val link =
        RedisReplyLossLink(PreviewRedisScripts.script(PreviewRedisScripts.PREVIEW_MINT).sha1Hex) { fleet.redisHost to fleet.redisPort }
    private var app = boot()
    val port: Int get() = requireNotNull(app.webServer).port
    val http: IsolationHttp get() = IsolationHttp(port)

    val running: Boolean get() = app.isActive

    /** Record reads this application has done for pages, published and working together. */
    fun liveReads(): Long = app.getBean(RecordService::class.java).counters.let { it.publishedReads.get() + it.workingReads.get() }

    /** Stops this peer, runs [whileDown], and starts it again, by default with the same settings. */
    fun restart(
        settings: Map<String, String> = this.settings,
        whileDown: () -> Unit = {},
    ) {
        app.close()
        whileDown()
        this.settings = settings
        app = boot()
    }

    private fun boot(): ServletWebServerApplicationContext {
        val redis = mapOf("REDIS_HOST" to link.host, "REDIS_PORT" to link.port.toString())
        val both =
            redis.mapKeys { "DATAPIPELINES_${it.key}" } +
                redis.mapKeys { "datapipelines.${it.key.lowercase().replace('_', '.')}" }
        return fleet.boot(both + settings)
    }

    override fun close() {
        runCatching { app.close() }
        link.close()
    }
}

/**
 * Mint-capable peers of one installation over one seeded workspace, and the independent readbacks of a mint (`1354-r2.10`):
 * the handoff and cookie keys in Redis, and the live reads of every running peer.
 */
@Suppress("TooManyFunctions")
internal class PagesMintWorld private constructor(
    private val rig: PagesIsolationRig.Booted,
) : AutoCloseable {
    val fleet: PagesMintFleet = rig.fleet
    val workspace: UUID = rig.local.workspace
    val db = owner(rig.dbUrl)
    val content = owner("${rig.dbUrl}?currentSchema=${rig.local.schema}")

    /** A workspace administrator without any role elsewhere. */
    val jwt: String = IsolationMembers(rig).postures.getValue("member")
    val side: IsolationSide = IsolationSide(IsolationHttp(rig.port), db, rig.local, jwt).seed()
    private val state = PagesIsolationState(rig)
    private val peers = mutableListOf<MintPeer>()
    private val issued = mutableListOf<String>()

    /** Every handoff a peer returned so far. */
    val handoffs: List<String> get() = issued

    fun peer(
        name: String,
        settings: Map<String, String> = emptyMap(),
    ): MintPeer = MintPeer(name, fleet, settings).also(peers::add)

    fun retire(peer: MintPeer) {
        peers -= peer
        peer.close()
    }

    fun target(
        page: UUID,
        version: Int,
        marker: String,
        inputs: Map<String, String> = emptyMap(),
    ) = MintTarget(page, version, side.hash(IsolationSide.PAGES, page, version), marker, inputs)

    /** The seeded page: exposed, released, and showing the published value of the seeded records. */
    fun seededTarget() = target(side.exposedPage, IsolationSide.CURRENT_VERSION, "${rig.local.label} published value")

    /**
     * Releases a one-node pipeline over the temporary database and grants the site its title field. Only the seeding
     * application can do it.
     */
    fun releasePipeline(
        name: String,
        sql: String,
        parameters: List<Pair<String, String>>,
    ) {
        val anyMember = "SELECT user_id FROM workspace_members WHERE workspace_id = ? ORDER BY user_id LIMIT 1"
        val author = requireNotNull(db.queryForObject(anyMember, UUID::class.java, workspace))
        releaseTemplate("$name.sql", sql, author)
        val node =
            mapOf(
                "id" to "q",
                "type" to "DQL",
                "description" to "Read",
                "source" to "tempdb",
                "template" to mapOf("id" to "$name.sql", "version" to 1),
                "depends_on" to emptyList<String>(),
                "output" to mapOf("target" to "caller"),
            )
        val body =
            mapOf(
                "schema_version" to 1,
                "name" to name,
                "display_name" to "Query",
                "description" to "Query",
                "settings" to emptyMap<String, Any>(),
                "parameters" to parameters.associate { (id, type) -> id to mapOf("type" to type, "required" to (type == "INTEGER")) },
                "nodes" to listOf(node),
            )
        rig.seeder.getBean(PipelineRepository::class.java).create(
            workspaceId = workspace,
            pipeline = NewPipeline(UUID.randomUUID(), name, "Query", "Query", author),
            bodyJson = IsolationHttp.MAPPER.writeValueAsString(body),
            createdBy = author,
            lifecycle = CreateLifecycle.RELEASED,
            via = WriteSurface.SESSION,
        )
        val pin = mapOf("family" to "pipeline", "name" to name, "version" to 1, "digest" to "1".repeat(DIGEST_LENGTH))
        db.update(
            "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, binding_id, shape_id, shape_version, " +
                "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                "SELECT s.workspace_id, ?, gen_random_uuid(), '{}'::jsonb, NULL, s.id, 1, '[\"title\"]'::jsonb, ?::jsonb, " +
                "'{\"predicate\":\"all\"}'::jsonb, 'public', true, 1 FROM shapes s WHERE s.workspace_id = ? AND s.name = ?",
            side.at.site,
            IsolationHttp.MAPPER.writeValueAsString(pin),
            workspace,
            side.shapeRef.substringBefore('@'),
        ) shouldBe 1
    }

    private fun releaseTemplate(
        name: String,
        sql: String,
        author: UUID,
    ) {
        val template = UUID.randomUUID()
        db.update(
            "INSERT INTO templates (id, name, display_name, description, current_version, workspace_id, created_by) " +
                "VALUES (?, ?, 'Query', '', 1, ?, ?)",
            template,
            name,
            workspace,
            author,
        )
        db.update(
            "INSERT INTO template_versions (template_id, version, engine, dialect, is_library, imports_json, body, body_hash, " +
                "status, created_by, released_by, released_at) " +
                "VALUES (?, 1, 'freemarker', 'H2', FALSE, '[]'::jsonb, ?, ?, 'RELEASED', ?, ?, NOW())",
            template,
            sql,
            PagesHostDispatchBudgetSeeding.sha256Hex(sql.toByteArray()),
            author,
            author,
        )
    }

    /** Everything the workspace holds, in the metadata database and in its content store. */
    fun rows(): Map<String, List<String>> = state.effects(rig.local, emptyList()).rows

    fun tokenKeys(): Set<String> = fleet.redisKeys("dp:pages:pv:tok:*")

    private fun cookieKeys(): Set<String> = fleet.redisKeys("dp:pages:pv:ck:*")

    fun mint(
        peer: MintPeer,
        transport: MintTransport,
        target: MintTarget,
    ): MintAnswer {
        val fields = mapOf("version" to target.version, "expected_hash" to target.hash, "records" to "published")
        val answer =
            when (transport) {
                MintTransport.JSON -> {
                    val path = "/api/system/v1/workspaces/$workspace/pages/${target.page}/preview"
                    peer.http.send(jwt, "POST", path, IsolationHttp.json(fields + ("inputs" to target.inputs)))
                }

                MintTransport.FORM -> {
                    val inputs = IsolationHttp.MAPPER.writeValueAsString(target.inputs)
                    val form = IsolationHttp.form(*(fields + ("inputs" to inputs)).toList().toTypedArray())
                    peer.http.send(jwt, "POST", "/pages-admin/$workspace/pages/${target.page}/preview", form)
                }
            }
        return read(transport, answer).also { it.handoff?.let(issued::add) }
    }

    /** The mint is refused with this status and code, returns no handoff, writes no key and reads no record. */
    fun refused(
        peer: MintPeer,
        transport: MintTransport,
        target: MintTarget,
        status: Int,
        code: String,
        setting: String? = null,
    ) = withClue("${peer.name} $transport") {
        val answer = withoutMint { mint(peer, transport, target) }
        withClue(answer.body.take(SHOWN)) {
            (answer.status to answer.code) shouldBe (status to code)
            answer.setting shouldBe setting
            answer.handoff shouldBe null
        }
    }

    /** Runs [block] and requires that it left no new handoff or cookie key and no record read on any running peer. */
    fun <T> withoutMint(block: () -> T): T {
        val tokens = tokenKeys()
        val cookies = cookieKeys()
        val running = peers.filter { it.running }
        val reads = running.associate { it.name to it.liveReads() }
        val result = block()
        (tokenKeys() - tokens).shouldBeEmpty()
        (cookieKeys() - cookies).shouldBeEmpty()
        running.associate { it.name to it.liveReads() } shouldBe reads
        return result
    }

    /** A mint that must succeed: one handoff in the answer and exactly its key in Redis. */
    fun minted(
        peer: MintPeer,
        transport: MintTransport,
        target: MintTarget,
    ): String =
        withClue("${peer.name} $transport") {
            val before = tokenKeys()
            val answer = mint(peer, transport, target)
            withClue(answer.body.take(SHOWN)) { answer.status shouldBe OK }
            val handoff = requireNotNull(answer.handoff) { "no handoff in the answer" }
            val added = tokenKeys() - before
            added shouldHaveSize 1
            added.single() shouldContain PreviewRedisScripts.sha256Hex(handoff)
            handoff
        }

    fun exchange(
        peer: MintPeer,
        handoff: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            peer.port,
            "POST",
            "/preview/exchange",
            PagesPermissionSeamSupport.PREVIEW_HOST,
            "application/x-www-form-urlencoded",
            "handoff=$handoff",
        )

    /**
     * Mints on one peer and uses the handoff on another: one exchange, a page that shows the published marker, a live read
     * that the counter sees, and a refused replay on the minting peer.
     */
    fun mintedAndSeen(
        peer: MintPeer,
        transport: MintTransport,
        target: MintTarget,
        viewer: MintPeer,
    ) {
        val handoff = minted(peer, transport, target)
        val cookies = cookieKeys()
        val exchanged = exchange(viewer, handoff)
        exchanged.status shouldBe SEE_OTHER
        (cookieKeys() - cookies) shouldHaveSize 1
        seen(viewer, exchanged, target)
        withoutMint { exchange(peer, handoff).status } shouldBe NOT_FOUND
    }

    fun seen(
        viewer: MintPeer,
        exchanged: RawHttpResponse,
        target: MintTarget,
    ) {
        val reads = viewer.liveReads()
        val cookie = requireNotNull(exchanged.header("set-cookie")).substringBefore(';')
        val view =
            PagesHostDispatchTestSupport.rawHttp(
                viewer.port,
                "GET",
                requireNotNull(exchanged.header("location")),
                PagesPermissionSeamSupport.PREVIEW_HOST,
                extraHeaders = mapOf("Cookie" to cookie),
            )
        withClue(view.body.take(SHOWN)) {
            view.status shouldBe OK
            view.body shouldContain target.marker
        }
        (viewer.liveReads() > reads) shouldBe true
    }

    private fun read(
        transport: MintTransport,
        answer: IsolationResponse,
    ): MintAnswer {
        if (answer.status != OK) answer.body shouldNotContain "name=\"handoff\""
        if (transport == MintTransport.FORM) {
            return MintAnswer(
                answer.status,
                FORM_CODE.find(answer.body)?.groupValues?.get(1),
                FORM_SETTING.find(answer.body)?.groupValues?.get(1),
                FORM_HANDOFF.find(answer.body)?.groupValues?.get(1),
                answer.body,
            )
        }
        val json = IsolationHttp.MAPPER.readTree(answer.body)
        val error = json.path("error")
        return MintAnswer(
            answer.status,
            error.path("code").textValue(),
            error.path("details").path("setting").textValue(),
            json.findValue("handoff")?.asText(),
            answer.body,
        )
    }

    private fun owner(url: String) = JdbcTemplate(DriverManagerDataSource(url, rig.postgres.username, rig.postgres.password))

    override fun close() = peers.toList().forEach(MintPeer::close)

    companion object {
        /** Seeds the workspace, lets [author] add what the case needs, retires the seeding application, and runs [block]. */
        fun <T> with(
            postgres: PostgreSQLContainer,
            author: (PagesMintWorld) -> T,
            block: (PagesMintWorld, T) -> Unit,
        ) = PagesIsolationRig.withTwoWorkspaces(postgres) { rig ->
            PagesMintWorld(rig).use { world ->
                val authored = author(world)
                rig.seeder.close()
                block(world, authored)
            }
        }

        const val OK = 200
        const val SEE_OTHER = 303
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val TOO_LARGE = 413
        const val UNAVAILABLE = 503
        private const val SHOWN = 1_500
        private const val DIGEST_LENGTH = 64
        private val FORM_CODE = Regex("""data-error-code[^>]*>([^<]*)<""")
        private val FORM_SETTING = Regex("""data-error-setting[^>]*>([^<]*)<""")
        private val FORM_HANDOFF = Regex("""name="handoff"\s+value="([^"]+)"""")
    }
}
