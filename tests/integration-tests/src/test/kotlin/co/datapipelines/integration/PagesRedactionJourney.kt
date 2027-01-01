package co.datapipelines.integration

import co.datapipelines.pages.PreviewRedisScripts
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID

/**
 * The part of the redaction proof that needs two enrolled peers and its own Redis (`1354:245`): record forms, preview
 * inputs, a held mint, a lost reply, preview recovery, and the mints and exchanges after each of them.
 *
 * The peers start before the capture is attached and none is restarted under it, because starting an application resets the
 * log system and would drop the capture without a sign.
 */
internal class PagesRedactionJourney private constructor(
    private val world: PagesMintWorld,
    private val target: MintTarget,
) {
    private val a = world.peer("peer-A")
    private val b = world.peer("peer-B")
    private val recordTexts = List(2) { "SECRET_FORM_RECORD_1354_${UUID.randomUUID()}" }
    private val lostKeys = mutableListOf<String>()

    /** Every value that no log event may carry. The handoffs are those that the peers really returned. */
    fun secrets(): List<String> =
        recordTexts + target.inputs.values + world.handoffs +
            listOf(PagesIsolationRig.STORE_PASSWORD, PagesPermissionSeamSupport.HANDOFF_PW, PagesPermissionSeamSupport.RECOVERY_PW)

    /** The words of a log whose digest is the key of a handoff that Redis wrote and no caller received. */
    fun lostHandoffsIn(log: String): List<String> =
        HANDOFF_SHAPE
            .findAll(log)
            .map { it.value }
            .distinct()
            .filter { word -> PreviewRedisScripts.sha256Hex(word).let { digest -> lostKeys.any { digest in it } } }
            .toList()

    fun run() {
        recordThroughForms()
        everyTransport { world.mintedAndSeen(a, it, target, viewer = b) }

        val evidence = world.fleet.hold(world.workspace)
        everyTransport { PagesHeldMintScenario.refused(world, a, it, target) }
        PagesHeldMintScenario.reconcile(world, a, MintTransport.JSON, evidence)
        everyTransport { world.mintedAndSeen(a, it, target, viewer = b) }

        everyTransport { lostKeys += PagesLostReplyScenario.lostMint(world, a, it, target) }
        world.fleet.restartRedis()
        everyTransport { PagesLostReplyScenario.unavailable(world, a, it, target) }
        world.fleet.recoverPreview()
        everyTransport { world.mintedAndSeen(b, it, target, viewer = a) }

        world.handoffs.filter(String::isNotBlank).distinct() shouldHaveSize SUCCESSFUL_ROUNDS * MintTransport.entries.size
        lostKeys shouldHaveSize MintTransport.entries.size
    }

    private fun everyTransport(block: (MintTransport) -> Unit) = MintTransport.entries.forEach(block)

    /** Creates, saves and publishes one record through the `/pages-admin` forms and reads each effect from the store. */
    private fun recordThroughForms() {
        val side = world.side
        val base = "/pages-admin/${world.workspace}/sites/${side.at.site}/types/${side.type}/records"
        val slug = side.next()

        fun submit(
            path: String,
            vararg fields: Pair<String, Any?>,
        ) {
            val answer = a.http.send(world.jwt, "POST", path, IsolationHttp.form(*fields))
            withClue("$path ${answer.body}") { answer.status shouldBe PagesMintWorld.SEE_OTHER }
        }

        fun stored(text: String): Map<String, Any?> =
            world.content.queryForMap(
                "SELECT r.id, r.edit_revision, r.published_revision IS NOT NULL AS published FROM content_records r " +
                    "WHERE EXISTS (SELECT 1 FROM content_record_revisions v WHERE to_jsonb(v)::text LIKE ? " +
                    "AND to_jsonb(v)::text LIKE '%' || r.id::text || '%')",
                "%$text%",
            )
        val (created, saved) = recordTexts
        submit(base, "slug" to slug, "shape_version" to side.shapeRef, "idempotency_key" to slug, "field_title" to created)
        val record = stored(created)
        val fields = arrayOf<Pair<String, Any?>>("slug" to slug, "shape_version" to side.shapeRef, "field_title" to saved)
        submit("$base/${record["id"]}/save", "expected_revision" to record["edit_revision"], *fields)
        submit("$base/${record["id"]}/publish", "expected_revision" to stored(saved)["edit_revision"])
        stored(saved)["published"] shouldBe true
    }

    companion object {
        private const val SUCCESSFUL_ROUNDS = 3
        private const val PIPELINE = "pages1354/noted"
        private const val PIPELINE_SQL = "SELECT :note AS title ORDER BY title OFFSET :start_row ROWS FETCH NEXT :fetch_rows ROWS ONLY"

        /** A handoff is an unpadded base64url word of 256 bits. */
        private val HANDOFF_SHAPE = Regex("[A-Za-z0-9_-]{43}")

        fun with(
            postgres: PostgreSQLContainer,
            block: (PagesRedactionJourney) -> Unit,
        ) = PagesMintWorld.with(postgres, ::author) { world, target -> block(PagesRedactionJourney(world, target)) }

        /** A draft page whose optional pipeline table takes one text input, and an input value that nothing else carries. */
        private fun author(world: PagesMintWorld): MintTarget {
            val side = world.side
            world.releasePipeline(PIPELINE, PIPELINE_SQL, listOf("start_row" to "INTEGER", "fetch_rows" to "INTEGER", "note" to "STRING"))
            val columns = listOf(mapOf("field" to "title", "label" to "Title"))

            fun table(binding: String) =
                mapOf(
                    "id" to binding,
                    "component" to "table@1",
                    "binding" to binding,
                    "props" to mapOf("caption" to binding, "columns" to columns),
                )
            val records =
                mapOf("type" to side.type, "records" to "${side.shapeRef}/public", "cardinality" to "many", "required" to true)
            val pipeline =
                mapOf(
                    "pipeline" to "$PIPELINE@1",
                    "shape" to "${side.shapeRef}/public",
                    "cardinality" to "many",
                    "required" to false,
                    "inputs" to mapOf("note" to mapOf("parameter" to "note")),
                    "fields" to mapOf("title" to "title"),
                    "paging" to
                        mapOf("size" to 1, "offset_input" to "start_row", "limit_input" to "fetch_rows", "order" to listOf("title")),
                )
            val note = mapOf("from" to "query", "type" to "STRING", "label" to "Note", "nullable" to true)
            val body =
                side.pageBody("LclRedacted", "Redaction") - "demo" +
                    mapOf(
                        "slots" to mapOf("main" to listOf(table("items"), table("noted"))),
                        "bindings" to mapOf("items" to records, "noted" to pipeline),
                        "parameters" to mapOf("note" to note),
                    )
            val page = side.design(IsolationSide.PAGES, body)
            val inputs = mapOf("note" to "SECRET_INPUT_1354_${UUID.randomUUID()}")
            return world.target(page, 1, "${side.at.label} published value", inputs)
        }
    }
}
