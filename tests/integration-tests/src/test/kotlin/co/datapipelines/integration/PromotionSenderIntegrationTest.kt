package co.datapipelines.integration

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeEmpty
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import java.io.Closeable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.sql.CallableStatement
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Statement
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/**
 * #523 §H — layer I for the SENDER: one source server over a real metadata database, authoring on, booted in this JVM
 * the way the two-server class boots `dev` (`PromotionTwoDeploymentE2eTest.bootBothDeployments`). Every press is a
 * real `POST /promotion/promote` in a real session; the redirect is then followed in the same session and the held
 * result block is read from the page. The target is a recording STUB in this class: it answers the inventory GET from
 * the document the case sets, records every request, and answers a push with the step answer the sender's answer rule
 * accepts, built from the request (every object `added`).
 *
 * - **A9, the comparison**: one name in four states, pressed by ONE promoter (four byte-equal result blocks) and by a
 *   workspace administrator (`absent`, `not_released`, `not_newer`, `not_released`).
 * - **A9, posture and planning**: each case alone, refused before any push, with the floor (one more inventory GET for
 *   the press, no POST after it). Templates' stored imports are rewritten BY SQL where no route makes the state (a
 *   draft, a missing or a cyclic import, a chain past the builder's depth bound); each plant is said beside it.
 * - **The frozen entries**: the two steps a template and a pipeline that pins it send, member names against the
 *   literal files and the stored body.
 * - **The trace of §C**: a lensed press of a hidden name reads the inventory once and runs exactly the five projection
 *   statements on the request's thread before the refusal.
 * - **A13 case 3** (runs 1 and 2) and **§M.6**: the planner's LAST DATA read blocked on the real database by the test's
 *   own lock, under a second boot whose `plan-deadline-seconds` is 2.
 * - **A17's first sentence**: an inventory without `promotion_steps` is the upgrade sentence, nothing sent.
 *
 * The JDBC recorder ([Recorder]) is a `BeanPostProcessor` added through the builder's `initializers`
 * (`ConversionRollbackBoundaryE2eTest`'s way): it wraps the metadata `DataSource` and stamps every statement, every
 * transaction start and end, the stub's inventory answer and the two log events below with ONE counter the test owns.
 * The log events are caught by an appender attached in the same initializer: Boot re-initializes Logback while it
 * prepares the environment, which drops an appender attached before `run` (`DemoWorkspaceManagedLakeGrantE2eTest`).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Suppress("LargeClass") // §H's sender list is ONE class over one booted source and its stub (r3 brief); a split re-boots both
class PromotionSenderIntegrationTest {
    // ------------------------------------------------------------------ A9, the comparison

    /**
     * A9 — one name, four states reached in turn, two actors. The promoter's four result blocks (the whole markup of
     * `data-promotion-result`: the code, the message, the offender line and the total) are byte-equal; the
     * administrator's codes are `absent`, `not_released`, `not_newer`, `not_released`. Every press is refused before
     * any push, one inventory GET each.
     */
    @Test
    @Order(1)
    fun `A9 - one name in four states is one answer for the promoter and three codes for the administrator`() {
        val name = "test/s523/a9/compared"
        stub.answer(inventory())
        val promoter = ArrayList<String>()
        val admin = ArrayList<String>()

        fun both(state: String) {
            promoter += refusedBefore(PROMOTER, "name" to name, state = "$state, promoter").block
            admin += codeOf(refusedBefore(ADMIN, "name" to name, state = "$state, administrator").block)
        }
        both("1 absent")
        val id = createPipeline(name, calculatorNodes())
        both("2 no released version")
        releasePipeline(id)
        stub.answer(inventory(rows = listOf(row("pipeline", name))))
        both("3 released, the target stores it")
        // REPOSITORY FIXTURE — no route parks a pointer on a draft: the route writes draft 2, SQL moves the pointer to it.
        updatePipelineDraft(id, name)
        jdbc.execute("UPDATE pipelines SET current_version = 2 WHERE id = '$id'")
        both("4 pointer parked on a draft")

        println("event=a9.compared promoter_block=${promoter.first()}")
        assertSoftly {
            withClue("the promoter's four blocks are byte-equal") { promoter.distinct().size shouldBe 1 }
            withClue("the promoter's answer is the absent one") { codeOf(promoter.first()) shouldBe ABSENT_PIPELINE }
            withClue("the administrator's four codes") {
                admin shouldContainExactly listOf(ABSENT_PIPELINE, NOT_RELEASED, NOT_NEWER, NOT_RELEASED)
            }
        }
    }

    // ------------------------------------------------------------------ A9, posture and planning

    @Test
    @Order(2)
    fun `A9 posture - authoring on at the target is refused alone, nothing sent`() {
        val name = releasedCalculator("test/s523/posture/authoring")
        stub.answer(inventory(authoring = true))
        val press = refusedBefore(ADMIN, "name" to name, state = "authoring on")
        codeOf(press.block) shouldBe "pipeline.promotion.target_is_authoring"
    }

    @Test
    @Order(3)
    fun `A9 posture - a target without promotion_steps is refused alone, nothing sent`() {
        val name = releasedCalculator("test/s523/posture/no_steps")
        stub.answer(withoutSteps())
        codeOf(refusedBefore(ADMIN, "name" to name, state = "no promotion_steps").block) shouldBe STEPS_UNSUPPORTED
    }

    /** A draft dependency. REPOSITORY FIXTURE: a released template's stored imports are rewritten to name a DRAFT-only library. */
    @Test
    @Order(4)
    fun `A9 planning - a draft dependency is refused, nothing sent`() {
        val root = releasedTemplate("test/s523/draft/root.sql")
        val library = "test/s523/draft/library.sql"
        createTemplate(library)
        plantImports(root, library)
        assertPlanningRefused(root, "template.release.dependency_not_released", "not_released", names = library)
    }

    /** A missing dependency. REPOSITORY FIXTURE: the stored imports name a template this server does not hold. */
    @Test
    @Order(5)
    fun `A9 planning - a missing dependency is refused, nothing sent`() {
        val root = releasedTemplate("test/s523/missing/root.sql")
        plantImports(root, "test/s523/missing/nowhere.sql")
        assertPlanningRefused(root, "template.release.dependency_not_released", "missing", names = "test/s523/missing/nowhere.sql")
    }

    /**
     * The builder's LIMIT. REPOSITORY FIXTURE: [DEPTH_CHAIN] released templates whose stored imports are rewritten into
     * one chain, one longer than the builder's depth bound (`max-depth`, default 32, application.yml).
     */
    @Test
    @Order(6)
    fun `A9 planning - a tree past the builder's depth bound is refused incomplete, nothing sent`() {
        val chain = (1..DEPTH_CHAIN).map { releasedTemplate("test/s523/limit/t%02d.sql".format(it)) }
        chain.zipWithNext().forEach { (importer, imported) -> plantImports(importer, imported) }
        assertPlanningRefused(chain.first(), "template.release.dependency_limit", "incomplete", names = chain.first())
    }

    /** The builder's CYCLE. REPOSITORY FIXTURE: two released templates whose stored imports are rewritten to import each other. */
    @Test
    @Order(7)
    fun `A9 planning - a cycle is refused, nothing sent`() {
        val first = releasedTemplate("test/s523/cycle/first.sql")
        val second = releasedTemplate("test/s523/cycle/second.sql")
        plantImports(first, second)
        plantImports(second, first)
        assertPlanningRefused(
            first,
            "template.release.dependency_cycle",
            "cycle",
            lines =
                listOf(
                    "template $first: template.release.dependency_cycle",
                    "template $second: template.release.dependency_cycle",
                    "template $first: pipeline.promotion.cannot_be_ordered",
                ),
        )
    }

    @Test
    @Order(8)
    fun `A9 planning - a datasource name the target does not report is refused, nothing sent`() {
        val template = releasedTemplate("test/s523/datasource/read.sql")
        val name = releasedReader("test/s523/datasource/pipe", template)
        stub.answer(inventory(rows = listOf(row("template", template)), datasources = emptyList()))
        val press = refusedBefore(ADMIN, "name" to name, state = "missing datasource")
        assertSoftly {
            codeOf(press.block) shouldBe MISSING_DATASOURCES
            press.block shouldContain DATASOURCE
        }
    }

    /** Other content at T: the target stores release 1 of a template with ANOTHER hash, the source holds 1 and 2. */
    @Test
    @Order(9)
    fun `A9 planning - other content at the target's number is refused, nothing sent`() {
        val template = releasedTemplate("test/s523/content/twice.sql")
        releaseNewTemplateVersion(template)
        stub.answer(inventory(rows = listOf(row("template", template).copy(version = 1, hash = OTHER_HASH))))
        val press = refusedBefore(ADMIN, "template" to template, state = "other content at T")
        codeOf(press.block) shouldBe "template.version.conflict"
    }

    /** Two offenders at once: a pipeline over a datasource the target lacks, pinning a template stored there with other content. */
    @Test
    @Order(10)
    fun `A9 planning - two offenders at once are one refusal naming both, total 2`() {
        val template = releasedTemplate("test/s523/two/read.sql")
        releaseNewTemplateVersion(template)
        val name = releasedReader("test/s523/two/pipe", template, templateVersion = 2)
        stub.answer(inventory(rows = listOf(row("template", template).copy(version = 1, hash = OTHER_HASH)), datasources = emptyList()))
        val press = refusedBefore(ADMIN, "name" to name, state = "two offenders")
        println("event=a9.two_offenders block=${press.block}")
        assertSoftly {
            codeOf(press.block) shouldBe MISSING_DATASOURCES
            offenderLines(press.block).size shouldBe 2
            press.block shouldContain ">2</span> in all."
        }
    }

    /**
     * An UNSUPPORTED dependency (§A rank 3; r5 D19). No stored state makes this server's source answer UNSUPPORTED: every
     * pin a release body writes is an exact version, and only a non-exact selector is answered so. So the boot wraps ONE
     * release provider through the builder's `initializers` ([UnsupportedOne], test code only): while the case's press
     * runs, the template family answers [UNSUPPORTED_TEMPLATE] UNSUPPORTED and every other request as its own.
     * REPOSITORY FIXTURE, as the missing case: the root's stored imports name that released template. Refused before any
     * push, with the floor; the offender names it with its code and the block says it is of a kind promotion cannot carry.
     */
    @Test
    @Order(17)
    fun `A9 planning - an unsupported dependency is refused, nothing sent`() {
        val root = releasedTemplate("test/s523/unsupported/root.sql")
        releasedTemplate(UNSUPPORTED_TEMPLATE)
        plantImports(root, UNSUPPORTED_TEMPLATE)
        stub.answer(inventory())

        UnsupportedOne.armed = true
        val press =
            try {
                refusedBefore(ADMIN, "template" to root, state = "unsupported")
            } finally {
                UnsupportedOne.armed = false
            }

        println("event=a9.planning category=unsupported block=${press.block}")
        assertSoftly {
            codeOf(press.block) shouldBe "template.release.dependency_not_released"
            withClue("the offender lines") {
                offenderLines(press.block) shouldContainExactly
                    listOf("template $UNSUPPORTED_TEMPLATE: template.release.dependency_not_released")
            }
            withClue("the category's own words") { press.block shouldContain "is of a kind promotion cannot carry" }
        }
    }

    // ------------------------------------------------------------------ A17's first sentence

    @Test
    @Order(11)
    fun `A17 - a target that reports no promotion_steps is the upgrade sentence, nothing sent`() {
        val name = releasedCalculator("test/s523/a17/older")
        stub.answer(withoutSteps())
        val press = refusedBefore(ADMIN, "name" to name, state = "older target")
        assertSoftly {
            codeOf(press.block) shouldBe STEPS_UNSUPPORTED
            press.block shouldContain "The promotion target is an older version that does not accept promotion in steps."
        }
    }

    // ------------------------------------------------------------------ the frozen entries

    /**
     * The entries are the sender's (§A): a template of the type and dialect of `template-step.json`'s entry and a
     * pipeline that pins it, executed to SUCCESS and then released, pressed toward a stub that stores nothing: two
     * recorded steps. A member the sender adds to an entry, or drops from one, fails here.
     */
    @Test
    @Order(12)
    fun `the frozen entries - the template entry is the file's, the pipeline entry is the stored body plus six members`() {
        val template = releasedTemplate("test/s523/frozen/read.sql")
        val pipeline = "test/s523/frozen/pipe"
        val id = createPipeline(pipeline, listOf(dqlNode(template, 1)))
        executeToSuccess(id)
        releasePipeline(id)
        stub.answer(inventory())
        val pushesBefore = stub.pushes.size
        val press = press(ADMIN, listOf("name" to pipeline))
        val steps = stub.pushes.drop(pushesBefore).map { mapper.readTree(it) }
        val templateEntries = steps.filter { it.path("family").asText() == "template" }.flatMap { it.path("entries").toList() }
        val pipelineEntries = steps.filter { it.path("family").asText() == "pipeline" }.flatMap { it.path("entries").toList() }
        val stored =
            jdbc.row(
                "SELECT body_json::text AS body, replace((released_at AT TIME ZONE 'UTC')::text, ' ', 'T') || 'Z' AS released_at, " +
                    "caller_output_json::text AS caller FROM pipeline_versions WHERE pipeline_id = '$id' AND version = 1",
            )
        val storedNames =
            mapper
                .readTree(stored.getValue("body"))
                .fieldNames()
                .asSequence()
                .toSet()
        val expected = storedNames + PIPELINE_PAYLOAD_MEMBERS
        println(
            "event=frozen.entries steps=${steps.size} template=${templateEntries.map { names(it.path("payload")) }} " +
                "pipeline=${pipelineEntries.map { names(it.path("payload")) }}",
        )
        assertSoftly {
            withClue("the press completed: ${press.block}") { press.block shouldContain "data-state=\"completed\"" }
            withClue("two recorded steps, the template's then the pipeline's") {
                steps.map { it.path("family").asText() } shouldBe listOf("template", "pipeline")
            }
            names(templateEntries.single().path("payload")) shouldBe
                (names(literalEntries(TEMPLATE_FILE, "templates").single()) - "pins")
            names(pipelineEntries.single().path("payload")) shouldBe expected
            literalEntries(PIPELINE_FILE, "pipelines").forEach {
                (names(it) - "pins") shouldBe names(pipelineEntries.single().path("payload"))
            }
            withClue("released_at is the stored row's instant") {
                java.time.Instant.parse(
                    pipelineEntries
                        .single()
                        .path("payload")
                        .path("released_at")
                        .asText(),
                ) shouldBe
                    java.time.Instant.parse(stored.getValue("released_at"))
            }
            withClue("caller_output is the stored row's JSON value") {
                pipelineEntries.single().path("payload").path("caller_output") shouldBe mapper.readTree(stored.getValue("caller"))
            }
        }
    }

    // ------------------------------------------------------------------ the trace of §C

    /**
     * §C at the real boundary: a LENSED caller ticks a hidden name. The stub saw ONE inventory GET for the press, and on
     * the request's thread, between the stub's answer and the refusal, the recorder saw exactly the five projection
     * statements — the name was never read before the lens answered.
     */
    @Test
    @Order(13)
    fun `the trace of C - a hidden name is refused after one inventory read and the five projection statements`() {
        val hidden = releasedCalculator("test/s523/trace/hidden")
        stub.answer(inventory(rows = listOf(row("pipeline", hidden))))
        val start = counter.get()
        val press = refusedBefore(PROMOTER, "name" to hidden, state = "hidden name")
        val window = events.filter { it.seq > start }
        val answered = window.first { it.kind == Kind.INVENTORY }
        val refused = window.first { it.kind == Kind.LOG && it.text.startsWith(REFUSED_EVENT) }
        val statements = window.filter { it.kind == Kind.STATEMENT && it.thread == refused.thread && it.seq in answered.seq..refused.seq }
        statements.forEach { println("event=trace.statement seq=${it.seq} bookkeeping=${it.bookkeeping} text=${it.text}") }
        // r9 (R11): each grouped read is a bounded read now — its timeout bookkeeping is counted apart from the data.
        val between = statements.filter { !it.bookkeeping }
        println("event=trace.counts data=${between.size} bookkeeping=${statements.size - between.size}")
        assertSoftly {
            codeOf(press.block) shouldBe ABSENT_PIPELINE
            withClue("exactly the five projection DATA statements") { between.size shouldBe PROJECTION_STATEMENTS }
            withClue("nothing else but the bounded reader's own bookkeeping") {
                statements
                    .filter { it.bookkeeping }
                    .map { it.text }
                    .distinct()
                    .forEach { BOOKKEEPING.contains(it) shouldBe true }
            }
            withClue("one per family's version table") {
                FAMILY_VERSION_TABLES.map { table -> between.count { Regex("\\b$table\\b").containsMatchIn(it.text) } } shouldBe
                    FAMILY_VERSION_TABLES.map { 1 }
            }
        }
    }

    // ------------------------------------------------------------------ A13 case 3

    /**
     * A13 case 3, run 1, nothing armed: ONE root pipeline whose one release pins one template release the stub stores
     * with the source's own hash. The press plans one step with one release and completes. B, the planning list's last
     * DATA statement, names a metadata table no earlier DATA statement of its transaction named.
     */
    @Test
    @Order(14)
    fun `A13 case 3 run 1 - the plan is one step with one release, and B is the walk's last data read`() {
        val run = planning
        assertSoftly {
            withClue("the press completed: ${run.block}") { run.block shouldContain "data-state=\"completed\"" }
            run.block shouldContain "<span data-promotion-planned-steps>1</span> step(s)"
            run.block shouldContain "<span data-promotion-planned-releases>1</span> release(s)"
            withClue("D3's event name, stamped") { run.planReady shouldContain "steps=1 releases=1" }
            withClue("B names a table of the metadata schema") { tableIsMetadata(run.table) shouldBe true }
            withClue("no DATA statement of B's transaction before B names ${run.table}") { run.earlierOnTable.shouldBeEmpty() }
        }
    }

    /**
     * A13 case 3, run 2: the same press on the boot whose `plan-deadline-seconds` is 2. The hook armed for B runs, on
     * the test's own connection, `SET lock_timeout = '2s'` and `LOCK TABLE <B's table> IN ACCESS EXCLUSIVE MODE`; B then
     * blocks on the real database. The press deadline alone may end it: the refusal is `plan_limit_exceeded` for
     * `plan_deadline_seconds`, the POST returns within the deadline plus 5 s, nothing is sent, and after B the request
     * thread runs no DATA statement of run 1's lists.
     */
    @Test
    @Order(15)
    fun `A13 case 3 run 2 - a blocked last read ends at the press deadline, refused alone, nothing sent`() {
        val run = blocked()
        assertBlocked(run)
    }

    /** §M.6 — run 2 ten times; each run's time from the deadline to the POST's return is printed, the largest named. */
    @Test
    @Order(16)
    fun `M6 - the cancel time, run 2 measured ten times`() {
        val runs =
            (1..CANCEL_RUNS).map { index ->
                blocked().also { println("event=promotion.cancel_time run=$index millis=${it.cancelMillis}") }
            }
        runs.forEach(::assertBlocked)
        println("event=promotion.cancel_time largest_millis=${runs.maxOf { it.cancelMillis }} values=${runs.map { it.cancelMillis }}")
    }

    // ------------------------------------------------------------------ r9 §A: an incomplete step-capable inventory

    /**
     * #523 r9 §A at the press: the stub answers a step-capable inventory without `stored_releases` (level 1), then one
     * whose `stored_releases` has a null family list (level 2). Each press is refused with the client's
     * `target_unreachable` / `malformed_response` before posture and the projection: on the request's thread no statement
     * at all ran between the stub's answer and the refusal, no plan-ready event, one inventory GET, no push. With the five
     * lists present and empty, the same name is promoted.
     */
    @Test
    @Order(18)
    fun `r9 A - a step-capable inventory without its lists is refused malformed before the projection, then five empty lists promote`() {
        val name = releasedCalculator("test/s523/r9/malformed")
        incompleteInventories.forEach { (label, document) ->
            stub.answer(document)
            val start = counter.get()
            val press = refusedBefore(ADMIN, "name" to name, state = label)
            val window = events.filter { it.seq > start }
            val refused = window.first { it.kind == Kind.LOG && it.text.startsWith(REFUSED_EVENT) }
            val answered = window.last { it.kind == Kind.INVENTORY && it.seq < refused.seq }
            val between = window.filter { it.kind == Kind.STATEMENT && it.thread == refused.thread && it.seq in answered.seq..refused.seq }
            println("event=r9a.press label=$label statements=${between.size} block=${press.block}")
            assertSoftly {
                withClue("$label: the malformed refusal") {
                    codeOf(press.block) shouldBe TARGET_UNREACHABLE
                    press.heldCode shouldBe TARGET_UNREACHABLE
                    press.heldDetails?.get("reason") shouldBe "malformed_response"
                }
                withClue("$label: no source statement after the answer") { between.shouldBeEmpty() }
                withClue("$label: no plan-ready event") { window.none { it.text.startsWith(PLAN_READY_EVENT) } shouldBe true }
            }
        }
        stub.answer(inventory())
        val promoted = press(ADMIN, listOf("name" to name))
        withClue("five empty lists: the press completes: ${promoted.block}") { promoted.block shouldContain "data-state=\"completed\"" }
    }

    // ------------------------------------------------------------------ level 2: an API is a row

    /**
     * The bytes of an API step: a released GET API over a released pipeline the level-2 stub already STORES, ticked
     * alone → exactly ONE push, the API step: one entry, §A's members in order, its `body_hash` the source's STORED hash
     * (never recomputed), its one `pins` row naming the pipeline release, every other arm empty; nothing about keys.
     */
    @Test
    @Order(30)
    fun `level 2 - the bytes of an API step - one push, one entry of the nine members in order, the stored hash, no key member`() {
        val pipeline = releasedCalculator("test/s879/bytes/pipe")
        val path = "/s879/v1/bytes"
        publishApi(path, "GET", pipeline, 1)
        val keyName = "s879-bytes-key"
        val keyId = mintEndpointKey(keyName)
        bindOnSource(keyId, path, method = null)
        stub.answer(inventory(rows = listOf(row("pipeline", pipeline)), level = API_LEVEL))
        val pushesBefore = stub.pushes.size
        val press = press(ADMIN, listOf("endpoint" to path))
        val bodies = stub.pushes.drop(pushesBefore)
        val step = mapper.readTree(bodies.single())
        val entry = step.path("entries").single()
        val payload = entry.path("payload")
        println("event=api.bytes members=${payload.fieldNames().asSequence().toList()}")
        assertSoftly {
            withClue("the press completed: ${press.block}") { press.block shouldContain "data-state=\"completed\"" }
            withClue("one inventory GET, one push") {
                press.gets shouldBe 1
                press.pushes shouldBe 1
            }
            step.path("family").asText() shouldBe "api_endpoint"
            step.path("stage_required").asBoolean() shouldBe true
            payload.fieldNames().asSequence().toList() shouldBe API_PAYLOAD_MEMBERS
            entry.path("identity").map { it.asText() } shouldBe listOf(path, "GET")
            payload.path("path").asText() shouldBe path
            payload.path("method").asText() shouldBe "GET"
            entry.path("version").asInt() shouldBe 1
            withClue("the stored hash travels") { entry.path("body_hash").asText() shouldBe storedApiHash(path, "GET", 1) }
            withClue("the one pins row names the pipeline release") {
                val pin = entry.path("pins").single()
                pin.path("family").asText() shouldBe "pipeline"
                pin.path("identity").map { it.asText() } shouldBe listOf(pipelineIdOf(pipeline))
                pin.path("version").asInt() shouldBe 1
                pin.path("body_hash").asText() shouldBe storedPipelineHash(pipeline, 1)
            }
            withClue("the floor: the bytes hold the operation id and the path") {
                bodies.single() shouldContain "\"operation_id\""
                bodies.single() shouldContain path
            }
            bodies.single() shouldNotContain "\"bindings\""
            bodies.single() shouldNotContain "\"grants\""
            withClue("the key bound at the route on the source travels nowhere: no key id in the bytes") {
                bodies.single() shouldNotContain keyId
            }
            withClue("nor its name") { bodies.single() shouldNotContain keyName }
        }
    }

    /**
     * The bytes of an API step for a POST route: the same nine members as a GET's, `method` POST, the stored number and
     * hash, the one `pins` row with the pinned pipeline's id and stored hash; the key granted the POST on the source
     * travels nowhere (a floor first: the bytes hold the path).
     */
    @Test
    @Order(47)
    fun `level 2 - the bytes of a POST API step - the nine members, the stored hash, the pin's id and hash, no key id`() {
        val pipeline = releasedCalculator("test/s879/bytes_post/pipe")
        val path = "/s879/v1/bytes_post"
        publishApi(path, "POST", pipeline, 1)
        val keyName = "s879-bytes-post-key"
        val keyId = mintEndpointKey(keyName)
        bindOnSource(keyId, path, method = "POST")
        stub.answer(inventory(rows = listOf(row("pipeline", pipeline)), level = API_LEVEL))
        val pushesBefore = stub.pushes.size
        val press = press(ADMIN, listOf("endpoint" to "POST $path"))
        val bodies = stub.pushes.drop(pushesBefore)
        val step = mapper.readTree(bodies.single())
        val entry = step.path("entries").single()
        val payload = entry.path("payload")
        assertSoftly {
            withClue("the press completed: ${press.block}") { press.block shouldContain "data-state=\"completed\"" }
            withClue("one push") { press.pushes shouldBe 1 }
            step.path("family").asText() shouldBe "api_endpoint"
            payload.fieldNames().asSequence().toList() shouldBe API_PAYLOAD_MEMBERS
            entry.path("identity").map { it.asText() } shouldBe listOf(path, "POST")
            payload.path("path").asText() shouldBe path
            payload.path("method").asText() shouldBe "POST"
            entry.path("version").asInt() shouldBe 1
            withClue("the stored hash travels") { entry.path("body_hash").asText() shouldBe storedApiHash(path, "POST", 1) }
            withClue("the pins row carries the pinned pipeline's real id and the stored hash of that release") {
                val pin = entry.path("pins").single()
                pin.path("family").asText() shouldBe "pipeline"
                pin.path("identity").map { it.asText() } shouldBe listOf(pipelineIdOf(pipeline))
                pin.path("version").asInt() shouldBe 1
                pin.path("body_hash").asText() shouldBe storedPipelineHash(pipeline, 1)
            }
            withClue("the floor: the bytes hold the path") { bodies.single() shouldContain path }
            withClue("the key granted the POST on the source travels nowhere") { bodies.single() shouldNotContain keyId }
            withClue("nor its name") { bodies.single() shouldNotContain keyName }
        }
    }

    /**
     * Only newer travel, the brief's fixture: the stub stores the route at 2; the source holds releases 1 to 4 with 3
     * discarded, and a draft 5 → ONE entry, 4 (a discarded release and a draft never travel).
     */
    @Test
    @Order(48)
    fun `level 2 - only newer - the target stores 2, the source 1 to 4 with 3 discarded and a draft 5 - one entry, 4`() {
        val pipeline = releasedCalculator("test/s879/newer4/pipe")
        val path = "/s879/v1/newer4"
        val id = publishApi(path, "GET", pipeline, 1)
        (2..4).forEach { releaseApiDraft(id, pipeline, 1, "release $it") }
        discardApiVersion(id, 3)
        saveApiDraft(id, pipeline, 1, "the draft 5")
        withClue("the source's versions: 1, 2, 4 released, 3 discarded, 5 a draft") {
            jdbc
                .rows(
                    "SELECT v.version::text AS v, v.status AS s FROM published_endpoint_versions v JOIN published_endpoints e " +
                        "ON e.id = v.endpoint_id WHERE e.path_pattern = '$path' ORDER BY v.version",
                ).map { it.getValue("v") + " " + it.getValue("s") } shouldBe
                listOf("1 RELEASED", "2 RELEASED", "3 DISCARDED", "4 RELEASED", "5 DRAFT")
        }
        val stored = PromotionStubInventory.EndpointRow(path, "GET", 2, storedApiHash(path, "GET", 2))
        stub.answer(inventory(rows = listOf(row("pipeline", pipeline)), level = API_LEVEL, endpoints = listOf(stored)))
        val pushesBefore = stub.pushes.size
        val press = press(ADMIN, listOf("endpoint" to path))
        val entries =
            stub.pushes
                .drop(pushesBefore)
                .map { mapper.readTree(it) }
                .filter { it.path("family").asText() == "api_endpoint" }
                .flatMap { it.path("entries").toList() }
        assertSoftly {
            withClue("the press completed: ${press.block}") { press.block shouldContain "data-state=\"completed\"" }
            withClue("ONE entry, release 4") { entries.map { it.path("version").asInt() } shouldBe listOf(4) }
            entries.singleOrNull()?.path("body_hash")?.asText() shouldBe storedApiHash(path, "GET", 4)
        }
    }

    /** Only newer travel: the stub stores release 1 of the route, the source holds 1 and 2 → one entry, release 2. */
    @Test
    @Order(31)
    fun `level 2 - only newer - the target stores release 1, the source 1 and 2 - the step carries release 2 alone`() {
        val pipeline = releasedCalculator("test/s879/newer/pipe")
        val path = "/s879/v1/newer"
        val id = publishApi(path, "GET", pipeline, 1)
        releaseApiDraft(id, pipeline, 1, "the second release")
        val stored = PromotionStubInventory.EndpointRow(path, "GET", 1, storedApiHash(path, "GET", 1))
        stub.answer(inventory(rows = listOf(row("pipeline", pipeline)), level = API_LEVEL, endpoints = listOf(stored)))
        val pushesBefore = stub.pushes.size
        val press = press(ADMIN, listOf("endpoint" to path))
        val entries =
            stub.pushes
                .drop(pushesBefore)
                .map { mapper.readTree(it) }
                .filter { it.path("family").asText() == "api_endpoint" }
                .flatMap { it.path("entries").toList() }
        assertSoftly {
            withClue("the press completed: ${press.block}") { press.block shouldContain "data-state=\"completed\"" }
            entries.map { it.path("version").asInt() } shouldBe listOf(2)
            entries.single().path("body_hash").asText() shouldBe storedApiHash(path, "GET", 2)
        }
    }

    /** O10: a pipeline pressed alone sends no API step, even where a released API pins it. */
    @Test
    @Order(32)
    fun `level 2 - O10 - a pipeline pressed alone sends no API step although an API pins it`() {
        val pipeline = releasedCalculator("test/s879/o10/pipe")
        publishApi("/s879/v1/o10", "GET", pipeline, 1)
        stub.answer(inventory(level = API_LEVEL))
        val pushesBefore = stub.pushes.size
        val press = press(ADMIN, listOf("name" to pipeline))
        val steps = stub.pushes.drop(pushesBefore).map { mapper.readTree(it) }
        assertSoftly {
            withClue("the press completed: ${press.block}") { press.block shouldContain "data-state=\"completed\"" }
            withClue("the pipeline's step only") {
                steps.map { it.path("family").asText() to it.path("entries").size() } shouldBe
                    listOf("pipeline" to 1)
            }
            withClue("no API entry in any step") { steps.count { it.path("family").asText() == "api_endpoint" } shouldBe 0 }
            withClue("the API is still a row afterwards: the page lists its route key") {
                endpointCandidates(ADMIN) shouldContain "/s879/v1/o10"
            }
        }
    }

    /** R4.1: an API ticked toward a target without api_endpoint family is refused before anything is sent, `steps_unsupported`. */
    @Test
    @Order(33)
    fun `level 2 - R4_1 - an API ticked toward a target without api_endpoint family - steps_unsupported, nothing sent`() {
        val pipeline = releasedCalculator("test/s879/r41/pipe")
        val path = "/s879/v1/r41"
        publishApi(path, "GET", pipeline, 1)
        stub.answer(inventory(rows = listOf(row("pipeline", pipeline)), level = 1))
        val press = refusedBefore(ADMIN, "endpoint" to path, state = "target without api_endpoint")
        codeOf(press.block) shouldBe STEPS_UNSUPPORTED
    }

    /**
     * A legacy route — its stored path one the grammar refuses — is never a row and builds no step: ticked by its stored
     * path it is the API's not-found, before any push. REPOSITORY FIXTURE: a published route's stored path rewritten to
     * an older spelling the grammar refuses, as rows from before the grammar hold it.
     */
    @Test
    @Order(34)
    fun `level 2 - a legacy route is not a row - ticked by its stored path it is not found, nothing sent`() {
        val pipeline = releasedCalculator("test/s879/legacy/pipe")
        publishApi("/s879/v1/legacy", "GET", pipeline, 1)
        val legacy = "/S879/v1/Legacy"
        jdbc.execute("UPDATE published_endpoints SET path_pattern = '$legacy' WHERE path_pattern = '/s879/v1/legacy'")
        val sibling = "/s879/v1/legacy_sibling"
        publishApi(sibling, "GET", pipeline, 1)
        stub.answer(inventory(rows = listOf(row("pipeline", pipeline)), level = API_LEVEL))
        // The page lists from the CACHED inventory; an earlier case left a level-1 answer there, so it is dropped first.
        dropCachedInventory()
        val candidates = endpointCandidates(ADMIN)
        assertSoftly {
            withClue("the floor: a valid route of the same pipeline IS a candidate: $candidates") { candidates shouldContain sibling }
            withClue("the legacy route is no candidate: $candidates") { candidates shouldNotContain legacy }
        }
        val press = refusedBefore(ADMIN, "endpoint" to legacy, state = "legacy route")
        codeOf(press.block) shouldBe ENDPOINT_NOT_FOUND
    }

    // ------------------------------------------------------------------ level 2: A9's API clause

    /**
     * A9's API clause, built as A9 is above: ONE route key in four states of the source and the stub, reached in turn and
     * ticked alone — (1) the route does not exist; (2) it exists with no RELEASED version; (3) it is released and the stub
     * stores that number; (4) its pointer is parked on a draft — by ONE promoter and by a workspace administrator. The
     * promoter's four result blocks are byte-equal; a fifth string the route-key reader does not read gives a block equal
     * to them once the submitted string alone is substituted. The administrator's five: `absent`, `not_released`,
     * `not_newer` (with `target_version`), `not_released`, `absent`. Every press is refused before any push. The floor:
     * in state (3) with a newer release, the promoter's press is planned and sent.
     */
    @Test
    @Order(35)
    fun `level 2 - A9 for an API - one route key in four states is one answer for the promoter and three codes for the administrator`() {
        val pipeline = releasedCalculator("test/s879/a9/pipe")
        val path = "/s879/v1/a9"
        val unreadable = "GET $path"
        stub.answer(inventory(rows = listOf(row("pipeline", pipeline)), level = API_LEVEL))
        val promoter = ArrayList<String>()
        val admin = ArrayList<Press>()

        fun both(state: String) {
            promoter += refusedBefore(PROMOTER, "endpoint" to path, state = "$state, promoter").block
            admin += refusedBefore(ADMIN, "endpoint" to path, state = "$state, administrator")
        }
        both("1 absent")
        val id = createApi(path, "GET", pipeline, 1)
        both("2 no released version")
        releaseApi(id, versionHash(id, 1))
        val stored = PromotionStubInventory.EndpointRow(path, "GET", 1, storedApiHash(path, "GET", 1))
        stub.answer(inventory(rows = listOf(row("pipeline", pipeline)), level = API_LEVEL, endpoints = listOf(stored)))
        both("3 released, the target stores it")
        // REPOSITORY FIXTURE — no route parks a pointer on a draft: the route writes draft 2, SQL moves the pointer to it.
        val draft = saveApiDraft(id, pipeline, 1, "the parked draft")
        jdbc.execute("UPDATE published_endpoints SET current_version = 2 WHERE id = '$id'")
        both("4 pointer parked on a draft")
        val fifthPromoter = refusedBefore(PROMOTER, "endpoint" to unreadable, state = "5 unreadable, promoter").block
        val fifthAdmin = refusedBefore(ADMIN, "endpoint" to unreadable, state = "5 unreadable, administrator")
        releaseApi(id, draft)
        val floor = press(PROMOTER, listOf("endpoint" to path))

        println("event=a9.api promoter_block=${promoter.first()}")
        assertSoftly {
            withClue("the promoter's four blocks are byte-equal") { promoter.distinct().size shouldBe 1 }
            withClue("the promoter's answer is the API's absent one") { codeOf(promoter.first()) shouldBe ENDPOINT_NOT_FOUND }
            withClue("the fifth block differs in the submitted string alone") {
                fifthPromoter.replace(unreadable, path) shouldBe promoter.first()
            }
            withClue("the administrator's five codes") {
                (admin + fifthAdmin).map { codeOf(it.block) } shouldContainExactly
                    listOf(ENDPOINT_NOT_FOUND, NOT_RELEASED, NOT_NEWER, NOT_RELEASED, ENDPOINT_NOT_FOUND)
            }
            withClue("not_newer names the stored number: ${admin[2].heldDetails}") {
                offenders(admin[2]).single()["target_version"] shouldBe 1
            }
            withClue("the floor: a newer release is planned for the promoter: ${floor.block}") {
                floor.block shouldContain "data-state=\"completed\""
                floor.pushes shouldBe 1
            }
        }
    }

    // ------------------------------------------------------------------ level 2: pair (c), a level-1 receiver

    /**
     * Pair (c) of §A — this lane's sender against a LEVEL-1 receiver, as a real exchange. The stub answers a level-1
     * inventory storing nothing, and its push handler is the predecessor's reader and writer: it binds each body with the
     * FROZEN copy of the base's `Batch` ([FrozenBaseBatch]) through the real binder, and answers what the FROZEN copy of
     * the base's `Applied` ([FrozenBaseApplied]) writes, built from the received body alone. (1) ONE pipeline of two
     * RELEASED versions → one push; the base's `Batch` binds it: two entries of ONE id, versions 1 and 2, every other arm
     * empty, `lake_references` `[]`; the run completes with that one step, and neither its row nor its object row holds a
     * key number — the new sender accepted the predecessor's answer.
     */
    @Test
    @Order(36)
    fun `level 2 - pair c - two releases to an envelope v1 receiver - receipt is accepted with no key numbers`() {
        val name = "test/s879/pairc/one"
        val run = pairC(name) { it }
        val id = pipelineIdOf(name)
        val pushed = run.pushed.singleOrNull()
        val step = (run.press.heldTree?.get("applied") as List<*>?)?.singleOrNull() as Map<*, *>?
        val row = (step?.get("objects") as List<*>?)?.singleOrNull() as Map<*, *>?
        assertSoftly {
            withClue("one push") { run.press.pushes shouldBe 1 }
            withClue("envelope v1 PushStep") {
                pushed.shouldNotBeNull()
                pushed.path("envelope_version").asInt() shouldBe 1
                pushed.path("family").asText() shouldBe "pipeline"
                pushed.path("entries").map { it.path("identity").path(0).asText() }.distinct() shouldBe listOf(id)
                pushed.path("entries").map { it.path("version").asInt() } shouldBe listOf(1, 2)
                pushed.path("lake_references").toList() shouldBe emptyList()
            }
            withClue("the run completed: ${run.press.block}") { run.press.heldTree?.get("state") shouldBe "completed" }
            withClue("its one step is the pipeline with 1 and 2") {
                step?.get("family") shouldBe "pipeline"
                row?.get("id") shouldBe id
                row?.get("versions") shouldBe listOf(1, 2)
            }
            withClue("no key number in the step's row: ${step?.keys}") {
                step
                    ?.keys
                    .orEmpty()
                    .filter { it in KEY_NUMBERS }
                    .shouldBeEmpty()
            }
            withClue("no key number in the object row: ${row?.keys}") {
                row
                    ?.keys
                    .orEmpty()
                    .filter { it in KEY_NUMBERS }
                    .shouldBeEmpty()
            }
        }
    }

    /** Pair (c) (2): receipt names another identity -> the run stops `unknown`. */
    @Test
    @Order(37)
    fun `level 2 - pair c - receipt naming another identity - the run stops unknown`() {
        val run =
            pairC("test/s879/pairc/other_id") { receipt ->
                (receipt["objects"][0] as com.fasterxml.jackson.databind.node.ObjectNode)
                    .putArray(
                        "identity",
                    ).add(UUID.randomUUID().toString())
                receipt
            }
        assertPairCUnknown(run)
    }

    /** Pair (c) (3): receipt's second outcome names version 3 -> the run stops `unknown`. */
    @Test
    @Order(38)
    fun `level 2 - pair c - receipt naming version 3 second - the run stops unknown`() {
        val run =
            pairC("test/s879/pairc/version_3") { receipt ->
                (receipt["objects"][0]["outcomes"][1] as com.fasterxml.jackson.databind.node.ObjectNode).put("version", 3)
                receipt
            }
        assertPairCUnknown(run)
    }

    private fun assertPairCUnknown(run: PairC) {
        val stopped = run.press.heldTree?.get("stopped") as Map<*, *>?
        assertSoftly {
            run.pushed
                .single()
                .path("entries")
                .map { it.path("version").asInt() } shouldBe listOf(1, 2)
            withClue("the run stopped at that step: ${run.press.block}") { run.press.heldTree?.get("state") shouldBe "unknown" }
            withClue("the answer rule's refusal: unknown") { stopped?.get("kind") shouldBe "unknown" }
        }
    }

    private class PairC(
        val press: Press,
        val pushed: List<JsonNode>,
    )

    private fun pairC(
        name: String,
        answer: (com.fasterxml.jackson.databind.node.ObjectNode) -> com.fasterxml.jackson.databind.node.ObjectNode,
    ): PairC {
        val id = createPipeline(name, calculatorNodes())
        releasePipeline(id)
        updatePipelineDraft(id, name)
        releasePipeline(id)
        stub.answer(inventory())
        val pushed = CopyOnWriteArrayList<JsonNode>()
        stub.handler.set { body ->
            val sent = mapper.readTree(body)
            pushed.add(sent)
            val receipt = answer(stub.buildReceiptNode(sent))
            """{"schema_version":1,"correlation_id":"stub","data":${mapper.writeValueAsString(receipt)}}"""
        }
        try {
            return PairC(press(ADMIN, listOf("name" to name)), pushed.toList())
        } finally {
            stub.handler.set(null)
        }
    }

    // ------------------------------------------------------------------ level 2: A26's API forms

    /**
     * A26 THE PIN for an API: the pipeline released as `old` at 1 and renamed `new` at 2 (one id); the stub knows that id
     * as `old`, serving 1 and then serving 2. A new GET API pinning `new` at 2, ticked alone → refused before any push
     * both times with R4a's established-name refusal, the same message word for word; `pinned_by` names the API release.
     */
    @Test
    @Order(40)
    fun `level 2 - A26 for an API - the pin - an API pinning new at 2, the target knowing old at 1 and 2 - refused, one message`() {
        val root = "test/s879/a26p"
        val path = "/s879/v1/a26p"
        val id = renamedHistory(root)
        publishApi(path, "GET", "$root/new", 2)
        stub.answer(inventory(rows = listOf(knownAs(id, "$root/old", 1)), level = API_LEVEL))
        val serving1 = refusedBefore(ADMIN, "endpoint" to path, state = "the target serves 1 as old")
        stub.answer(inventory(rows = listOf(knownAs(id, "$root/old", 2)), level = API_LEVEL))
        val serving2 = refusedBefore(ADMIN, "endpoint" to path, state = "the target serves 2 as old")
        val details = offenders(serving1).single()["details"] as Map<*, *>
        val message = serving1.heldMessage.orEmpty()
        println("event=a26.api.pin message=$message")
        assertSoftly {
            listOf(serving1.heldCode, serving2.heldCode) shouldBe listOf(PIN_NAME_UNKNOWN, PIN_NAME_UNKNOWN)
            listOf(details["case"], details["pinned_name"], details["known_name"]) shouldBe listOf("established", "$root/new", "$root/old")
            withClue("pinned_by names the API release") {
                (details["pinned_by"] as Map<*, *>).let { listOf(it["family"], it["name"], it["version"]) } shouldBe
                    listOf("api_endpoint", path, 1)
            }
            withClue("the same message serving 1 and serving 2") { serving2.heldMessage shouldBe message }
            message shouldContain "the promotion target knows that pipeline as '$root/old'"
            message shouldContain "Nothing done on the target changes the name it knows a pipeline by."
            message shouldContain "This selection pins the pipeline as '$root/new', and this target keeps '$root/old'"
            message shouldContain "so the selection cannot be promoted to this target as it is."
            message shouldContain "on the source, another pipeline under a name the target can take"
            message shouldContain "or, where the target is a test server, the target rebuilt empty."
            message shouldNotContain Regex("(?i)\\bswitch")
            message shouldNotContain Regex("(?i)\\btick")
            message shouldNotContain Regex("(?i)under another name")
            message shouldNotContain Regex("(?i)renam")
            message shouldNotContain Regex("(?i)\\b(can|cannot|can't|may not) (write|release|rename)")
        }
    }

    /**
     * A26 A HISTORY RENAMED BACK for an API: the pipeline at 3 as `old` again, the API's release that pins `new` discarded
     * and a new one pinning `old` at 3; the stub knows the id as `old`, serving 1 → the plan is the pipeline (2 and 3),
     * then the API (its release 2); it lands.
     */
    @Test
    @Order(41)
    fun `level 2 - A26 for an API - a history renamed back - the pipeline at 3 as old, the API re-pinned - pipeline then API, it lands`() {
        val root = "test/s879/a26b"
        val path = "/s879/v1/a26b"
        val id = renamedHistory(root)
        val api = publishApi(path, "GET", "$root/new", 2)
        releaseRenamed(id, "$root/old", "Sender fixture, draft 3")
        releaseApiDraft(api, "$root/old", 3, "re-pinned to old at 3")
        discardApiVersion(api, 1)
        stub.answer(inventory(rows = listOf(knownAs(id, "$root/old", 1)), level = API_LEVEL))
        val before = stub.pushes.size
        val press = press(ADMIN, listOf("endpoint" to path))
        assertSoftly {
            withClue("it lands: ${press.block}") { press.block shouldContain "data-state=\"completed\"" }
            stepsOf(stub.pushes.drop(before)) shouldBe listOf("pipelines" to listOf(id to 2, id to 3), "endpoints" to listOf(path to 2))
        }
    }

    /**
     * A26 THE OPTION THE MESSAGE NAMES for an API: ANOTHER pipeline (a new id under a name the stub does not hold) released
     * with the same content; the API's release that pins `new` discarded and a new one pinning the other pipeline at 1 →
     * the plan is that pipeline, then the API; nothing of the renamed pipeline is sent; it lands.
     */
    @Test
    @Order(42)
    fun `level 2 - A26 for an API - the option the message names - another pipeline, the API re-pinned - that pipeline then the API`() {
        val root = "test/s879/a26o"
        val path = "/s879/v1/a26o"
        val id = renamedHistory(root)
        val api = publishApi(path, "GET", "$root/new", 2)
        val other = pipelineIdOf(releasedCalculator("$root/another"))
        releaseApiDraft(api, "$root/another", 1, "pins another pipeline")
        discardApiVersion(api, 1)
        stub.answer(inventory(rows = listOf(knownAs(id, "$root/old", 1)), level = API_LEVEL))
        val before = stub.pushes.size
        val press = press(ADMIN, listOf("endpoint" to path))
        assertSoftly {
            withClue("it lands: ${press.block}") { press.block shouldContain "data-state=\"completed\"" }
            stepsOf(stub.pushes.drop(before)) shouldBe listOf("pipelines" to listOf(other to 1), "endpoints" to listOf(path to 2))
            withClue("the other pipeline is not the renamed one") { other shouldNotBe id }
        }
    }

    /**
     * A26 NOT YET NAMED for an API, alone: the pipeline released as `old` at 1 and 2, renamed `new` at 3, a GET API
     * released after the rename pinning `new` at 2. Ticked alone against an EMPTY stub → refused before any push: with
     * this selection the pipeline travels up to 2 and the first release made current would name it `old`; tick the
     * pipeline as well; no release to discard, no name the target knows. Then against a stub that stores the pipeline's
     * release 1 WITHOUT a pointer: the same code, the same details and the same message, word for word.
     */
    @Test
    @Order(43)
    fun `level 2 - A26 for an API - not yet named - refused alone, tick the pipeline as well - the same message without a pointer`() {
        val root = "test/s879/a26np"
        val path = "/s879/v1/a26np"
        val id = createPipeline("$root/old", calculatorNodes())
        releasePipeline(id)
        updatePipelineDraft(id, "$root/old")
        releasePipeline(id)
        releaseRenamed(id, "$root/new", "Sender fixture, draft 3")
        publishApi(path, "GET", "$root/new", 2)
        stub.answer(inventory(level = API_LEVEL))
        val empty = refusedBefore(ADMIN, "endpoint" to path, state = "an empty target")
        stub.answer(pointerless(inventory(rows = listOf(knownAs(id, "$root/old", 1)), level = API_LEVEL), id))
        val pointerless = refusedBefore(ADMIN, "endpoint" to path, state = "the pipeline stored without a pointer")
        val details = offenders(empty).single()["details"] as Map<*, *>
        val message = empty.heldMessage.orEmpty()
        println("event=a26.api.not_yet_named message=$message")
        assertSoftly {
            listOf(empty.heldCode, pointerless.heldCode) shouldBe listOf(PIN_NAME_UNKNOWN, PIN_NAME_UNKNOWN)
            listOf(details["case"], details["travels_to"], details["predicted_name"], details["can_tick"]) shouldBe
                listOf("not_yet_named", 2, "$root/old", true)
            withClue("the same details") { offenders(pointerless).single()["details"] shouldBe details }
            withClue("the same message, word for word") { pointerless.heldMessage shouldBe message }
            message shouldContain "travels up to release 2"
            message shouldContain "the first release made current on the promotion target would give it the name '$root/old'"
            message shouldContain "the pin needs '$root/new'"
            message shouldContain "Tick the pipeline '$root/new' as well."
            message shouldNotContain Regex("(?i)discard")
            message shouldNotContain Regex("(?i)\\bknows?\\b")
        }
    }

    /**
     * A26 NOT YET NAMED for an API, the pair ticked together against an EMPTY stub: the pipeline (`old` at 1, `new` at 2)
     * and a GET API pinning `new` at 1 → the pipeline's ONE step with releases 1 and 2, then the API's step; it lands.
     */
    @Test
    @Order(44)
    fun `level 2 - A26 for an API - not yet named - the pipeline and the API ticked together - one pipeline step, then the API`() {
        val root = "test/s879/a26n"
        val path = "/s879/v1/a26n"
        val id = renamedHistory(root)
        publishApi(path, "GET", "$root/new", 1)
        stub.answer(inventory(level = API_LEVEL))
        val before = stub.pushes.size
        val press = press(ADMIN, listOf("name" to "$root/new", "endpoint" to path))
        assertSoftly {
            withClue("it lands: ${press.block}") { press.block shouldContain "data-state=\"completed\"" }
            stepsOf(stub.pushes.drop(before)) shouldBe listOf("pipelines" to listOf(id to 1, id to 2), "endpoints" to listOf(path to 1))
        }
    }

    /**
     * A26 A FORMER NAME for an API: its release 1, made BEFORE the rename, pins `old` at 1; its release 2 pins `new` at 2.
     * Ticked: on the source `old` resolves to nothing, so planning refuses the tree naming `old`, before any push, with
     * nothing about the target. A separate fixture where ANOTHER pipeline has taken `old` on the source: release 1's tree
     * is that pipeline's and is planned as such — its step and the renamed pipeline's, then the API's; release 1's pins
     * row names the other pipeline by its id.
     */
    @Test
    @Order(45)
    fun `level 2 - A26 for an API - a former name - old resolves to nothing and is refused - another pipeline taking old is planned`() {
        val root = "test/s879/a26f"
        formerNameHistory(root, "/s879/v1/a26f")
        stub.answer(inventory(level = API_LEVEL))
        val refused = refusedBefore(ADMIN, "endpoint" to "/s879/v1/a26f", state = "a former name")
        val taken = "test/s879/a26ft"
        val takenPath = "/s879/v1/a26ft"
        val child = formerNameHistory(taken, takenPath)
        val other = pipelineIdOf(releasedCalculator("$taken/old"))
        val before = stub.pushes.size
        val planned = press(ADMIN, listOf("endpoint" to takenPath))
        val bodies = stub.pushes.drop(before)
        val steps = stepsOf(bodies)
        val firstPin =
            bodies
                .map { mapper.readTree(it) }
                .filter { it.path("family").asText() == "api_endpoint" }
                .flatMap { it.path("entries").toList() }
                .single { it.path("version").asInt() == 1 }
                .path("pins")
                .single()
        val message = refused.heldMessage.orEmpty()
        println("event=a26.api.former_name message=$message")
        assertSoftly {
            withClue("the tree refused: $message") { refused.heldCode shouldBe ENDPOINT_DEPENDENCY_NOT_RELEASED }
            offenders(refused).map { it["category"] } shouldBe listOf("missing")
            message shouldContain "pipeline '$root/old' version 1"
            message shouldContain "does not resolve on this server"
            message shouldNotContain Regex("(?i)target")
            withClue("the other pipeline's tree planned and sent: ${planned.block}") {
                planned.block shouldContain "data-state=\"completed\""
            }
            withClue("two pipeline steps, then the API's") {
                steps.dropLast(1).toSet() shouldBe setOf("pipelines" to listOf(child to 1, child to 2), "pipelines" to listOf(other to 1))
                steps.last() shouldBe ("endpoints" to listOf(takenPath to 1, takenPath to 2))
            }
            withClue("release 1 pins the other pipeline by its id") { firstPin.path("identity").path(0).asText() shouldBe other }
        }
    }

    /**
     * A26 THE HIDDEN PIPELINE for APIs: two GET APIs, A pinning `new` at 1 and B pinning `new` at 2; the pipeline's source
     * pointer is then parked on a draft, so its row is not listed. A alone → refused before any push: the pipeline would
     * travel up to 1 and first be saved as `old`, and has to travel up to a release that bears `new`; no other object, no
     * discard, no "no selection". A and B together → ONE step for the pipeline with 1 and 2, before both APIs.
     */
    @Test
    @Order(46)
    fun `level 2 - A26 for APIs - the hidden pipeline - A alone refused, travel up to a release that bears new - A and B land`() {
        val root = "test/s879/a26x"
        val pathA = "/s879/v1/a26x/a"
        val pathB = "/s879/v1/a26x/b"
        val id = renamedHistory(root)
        publishApi(pathA, "GET", "$root/new", 1)
        publishApi(pathB, "GET", "$root/new", 2)
        // REPOSITORY FIXTURE — no route parks a pointer on a draft: the route writes draft 3, SQL moves the pointer to it.
        updatePipelineDraft(id, "$root/new", "Sender fixture, draft 3")
        jdbc.execute("UPDATE pipelines SET current_version = 3 WHERE id = '$id'")
        stub.answer(inventory(level = API_LEVEL))
        val alone = refusedBefore(ADMIN, "endpoint" to pathA, state = "A alone")
        val before = stub.pushes.size
        val both = press(ADMIN, listOf("endpoint" to pathA, "endpoint" to pathB))
        val message = alone.heldMessage.orEmpty()
        println("event=a26.api.hidden message=$message")
        assertSoftly {
            alone.heldCode shouldBe PIN_NAME_UNKNOWN
            (offenders(alone).single()["details"] as Map<*, *>)["can_tick"] shouldBe false
            message shouldContain "travels up to release 1"
            message shouldContain "would give it the name '$root/old'"
            message shouldContain "has to carry the pipeline up to a release that bears '$root/new'"
            message shouldNotContain Regex("(?i)no selection")
            message shouldNotContain pathB
            message shouldNotContain Regex("(?i)discard")
            message shouldNotContain Regex("(?i)\\btick")
            withClue("A and B land: ${both.block}") { both.block shouldContain "data-state=\"completed\"" }
            stepsOf(stub.pushes.drop(before)) shouldBe
                listOf("pipelines" to listOf(id to 1, id to 2), "endpoints" to listOf(pathA to 1), "endpoints" to listOf(pathB to 1))
        }
    }

    /** The pipeline `<root>/old` released at 1 and renamed `<root>/new` at 2 (the rename seeded: [releaseRenamed]), ONE id; that id. */
    private fun renamedHistory(root: String): String {
        val id = createPipeline("$root/old", calculatorNodes())
        releasePipeline(id)
        releaseRenamed(id, "$root/new")
        return id
    }

    /**
     * The next release of the pipeline [id] under the name [name] — the rename at release a history made before #1158.
     * REPOSITORY FIXTURE: the draft's content through the route under the pipeline's stored name, then the draft's name
     * (and display name) rewritten and the draft released through the source deployment's own repository
     * ([PipelineRenameSeed]), since no route renames a pipeline any more.
     */
    private fun releaseRenamed(
        id: String,
        name: String,
        description: String = "Sender fixture, draft 2",
    ) {
        val context = checkNotNull(source)
        val pipelineId = UUID.fromString(id)
        updatePipelineDraft(id, PipelineRenameSeed.registryName(context, PromotionChainFixtures.WORKSPACE_ID, pipelineId), description)
        PipelineRenameSeed.renameAndRelease(
            context,
            PromotionChainFixtures.WORKSPACE_ID,
            pipelineId,
            name,
            UUID.fromString(OWNER.id),
            displayName = name,
        )
    }

    /**
     * A FORMER NAME's history: the pipeline released as `<root>/old` at 1, the API at [path] released pinning `old` at 1,
     * the pipeline renamed `<root>/new` at 2, the API released again pinning `new` at 2. The pipeline's id.
     */
    private fun formerNameHistory(
        root: String,
        path: String,
    ): String {
        val id = createPipeline("$root/old", calculatorNodes())
        releasePipeline(id)
        val api = publishApi(path, "GET", "$root/old", 1)
        releaseRenamed(id, "$root/new")
        releaseApiDraft(api, "$root/new", 2, "after the rename")
        return id
    }

    /** The stub's row for the pipeline [id] known there as [name], storing [version] with the source's hash of it. */
    private fun knownAs(
        id: String,
        name: String,
        version: Int,
    ): PromotionStubInventory.Row =
        PromotionStubInventory.Row(
            "pipeline",
            id,
            name,
            version,
            jdbc.scalar("SELECT body_hash FROM pipeline_versions WHERE pipeline_id = '$id' AND version = $version"),
        )

    /** [document] with the stored pipeline row of [id] written without a pointer (pointer `none`, no current number). */
    private fun pointerless(
        document: String,
        id: String,
    ): String {
        val tree = mapper.readTree(document)
        val rows =
            tree
                .path("data")
                .path("families")
                .path("pipeline")
                .path("stored_releases")
                .filter { it.path("identity").path(0).asText() == id }
        require(rows.isNotEmpty()) { "no pipeline row for $id in $document" }
        rows.forEach { row ->
            (row as com.fasterxml.jackson.databind.node.ObjectNode).put("pointer_state", "none").putNull("current_version")
        }
        return mapper.writeValueAsString(tree)
    }

    private fun pipelineIdOf(name: String): String = jdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$name'")

    /** Each recorded step as its arm with entries and their (id, or path for an API, number), in the order sent. */
    private fun stepsOf(bodies: List<String>): List<Pair<String, List<Pair<String, Int>>>> =
        bodies.map { body ->
            val step = mapper.readTree(body)
            val family = step.path("family").asText()
            val arm =
                when (family) {
                    "template" -> "templates"
                    "parameter_set" -> "parameter_sets"
                    "pipeline" -> "pipelines"
                    "visualization" -> "visualizations"
                    "dashboard" -> "dashboards"
                    "api_endpoint" -> "endpoints"
                    else -> family
                }
            arm to
                step.path("entries").map {
                    it.path("identity").path(0).asText() to it.path("version").asInt()
                }
        }

    /** The listed offenders of a held planning refusal. */
    private fun offenders(press: Press): List<Map<*, *>> =
        (press.heldDetails?.get("offenders") as List<*>?).orEmpty().map { it as Map<*, *> }

    /** Publishes [path] / [method] over [pipeline] at [version] on the source and releases it; the API's entity id. */
    private fun publishApi(
        path: String,
        method: String,
        pipeline: String,
        version: Int,
    ): String = createApi(path, method, pipeline, version).also { releaseApi(it, versionHash(it, 1)) }

    /** Creates [path] / [method] over [pipeline] at [version] on the source: its draft 1, no release; the entity id. */
    private fun createApi(
        path: String,
        method: String,
        pipeline: String,
        version: Int,
    ): String =
        given()
            .port(portSource)
            .contentType(ContentType.JSON)
            .asSession(ownerSession())
            .body("""{"path": "$path", "method": "$method", "pipeline": "$pipeline", "pipeline_version": $version}""")
            .`when`()
            .post("/api/v1/endpoints")
            .then()
            .extract()
            .also { withClue("publish $path: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_CREATED } }
            .jsonPath()
            .getString("data.id")

    /** A draft of the API [id] with another [description], saved and released: the API's next version. */
    private fun releaseApiDraft(
        id: String,
        pipeline: String,
        version: Int,
        description: String,
    ) = releaseApi(id, saveApiDraft(id, pipeline, version, description))

    /** A draft of the API [id] pinning [pipeline] at [version] with [description], saved through the route; its hash. */
    private fun saveApiDraft(
        id: String,
        pipeline: String,
        version: Int,
        description: String,
    ): String {
        val current =
            given()
                .port(portSource)
                .asSession(ownerSession())
                .get("/api/v1/endpoints/$id/versions")
                .jsonPath()
                .getString("data.find { it.is_current }.body_hash")
        return given()
            .port(portSource)
            .contentType(ContentType.JSON)
            .asSession(ownerSession())
            .header("If-Match", current)
            .body("""{"pipeline": "$pipeline", "pipeline_version": $version, "description": "$description"}""")
            .put("/api/v1/endpoints/$id/draft")
            .then()
            .extract()
            .also { withClue("draft of $id: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_OK } }
            .jsonPath()
            .getString("data.body_hash")
    }

    /** The API [id]'s release [version] discarded through the route. */
    private fun discardApiVersion(
        id: String,
        version: Int,
    ) {
        given()
            .port(portSource)
            .asSession(ownerSession())
            .post("/api/v1/endpoints/$id/versions/$version/discard")
            .then()
            .extract()
            .also { withClue("discard $id v$version: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_OK } }
    }

    private fun versionHash(
        id: String,
        version: Int,
    ): String =
        given()
            .port(portSource)
            .asSession(ownerSession())
            .get("/api/v1/endpoints/$id/versions/$version")
            .jsonPath()
            .getString("data.body_hash")

    private fun releaseApi(
        id: String,
        hash: String,
    ) {
        given()
            .port(portSource)
            .asSession(ownerSession())
            .header("If-Match", hash)
            .post("/api/v1/endpoints/$id/release")
            .then()
            .extract()
            .also { withClue("release API $id: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_OK } }
    }

    /** The source's stored hash of [pipeline] at [version], read from its version row. */
    private fun storedPipelineHash(
        pipeline: String,
        version: Int,
    ): String {
        val id = pipelineIdOf(pipeline)
        return jdbc.scalar("SELECT body_hash FROM pipeline_versions WHERE pipeline_id = '$id' AND version = $version")
    }

    /** An `endpoint` key minted on the source by the workspace administrator; its id. */
    private fun mintEndpointKey(name: String): String =
        given()
            .port(portSource)
            .contentType(ContentType.JSON)
            .asSession(E2eSession.jwt(JWT_SECRET, ADMIN.id, ADMIN.email, workspace = WORKSPACE))
            .body("""{"name": "$name", "kind": "endpoint", "bindings": []}""")
            .`when`()
            .post("/api/v1/auth/api-keys")
            .then()
            .extract()
            .also { withClue("mint $name: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_CREATED } }
            .jsonPath()
            .getString("data.id")

    /** The source's binding of [keyId] at [path]: a GET node binding, or the exact grant of [method]. */
    private fun bindOnSource(
        keyId: String,
        path: String,
        method: String?,
    ) {
        val body =
            method?.let { """{"api_key_id": "$keyId", "path_prefix": "$path", "method": "$it"}""" }
                ?: """{"api_key_id": "$keyId", "path_prefix": "$path"}"""
        given()
            .port(portSource)
            .contentType(ContentType.JSON)
            .asSession(E2eSession.jwt(JWT_SECRET, ADMIN.id, ADMIN.email, workspace = WORKSPACE))
            .body(body)
            .`when`()
            .post("/api/v1/endpoints/bindings")
            .then()
            .extract()
            .also { withClue("bind $keyId at $path: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_CREATED } }
    }

    /** Drops the source's cached target inventory, by the client's own `invalidate` (this module reaches web types by name). */
    private fun dropCachedInventory() {
        val client = Class.forName("co.datapipelines.web.pipelines.PromotionTargetClient")
        val bean = requireNotNull(source) { "the source server is booted" }.getBean(client)
        client.getMethod("invalidate", String::class.java).invoke(bean, WORKSPACE)
    }

    /** The route keys the promotion page offers [user] as API candidates (`selection="api_endpoint|..."`). */
    private fun endpointCandidates(user: User): List<String> {
        val html = page(portSource, E2eSession.jwt(JWT_SECRET, user.id, user.email, workspace = WORKSPACE), "/promotion", emptyList())
        return ENDPOINT_CHECKBOX
            .findAll(html)
            .map { decodeEndpointSelection(it.groupValues[1]) }
            .toList()
    }

    private fun decodeEndpointSelection(encoded: String): String {
        val parts = ArrayList<String>()
        var idx = 0
        while (idx < encoded.length) {
            val colon = encoded.indexOf(':', idx)
            if (colon <= idx) return encoded
            val len = encoded.substring(idx, colon).toIntOrNull() ?: return encoded
            val start = colon + 1
            if (start + len > encoded.length) return encoded
            parts += encoded.substring(start, start + len)
            idx = start + len
        }
        return if (parts.size == 2) {
            if (parts[1] == "GET") parts[0] else "${parts[1]} ${parts[0]}"
        } else {
            encoded
        }
    }

    /** The source's stored hash of the API's [version], read from its version row. */
    private fun storedApiHash(
        path: String,
        method: String,
        version: Int,
    ): String =
        jdbc.scalar(
            "SELECT v.body_hash FROM published_endpoint_versions v JOIN published_endpoints e ON e.id = v.endpoint_id " +
                "WHERE e.path_pattern = '$path' AND e.method = '$method' AND v.version = $version",
        )

    // ------------------------------------------------------------------ r9 §B: an EARLY planning read blocked

    /**
     * #523 r9 §B (R11) at the real boundary, on the boot whose `plan-deadline-seconds` is 2: the press's FIRST planning
     * data statement — the template family's grouped projection read, run 1's first — is held by the test's own
     * `ACCESS EXCLUSIVE` lock, taken on a separate connection by a hook armed after the page's GET. The statement is seen
     * WAITING on the lock in `pg_stat_activity`, then cancelled by the database (SQLSTATE 57014) at the press deadline
     * while the lock is still held. The refusal is the standalone `plan_limit_exceeded` whose held `details` are exactly
     * `{limit: plan_deadline_seconds, maximum: 2}`; one inventory GET, no push, no plan-ready event, and after the
     * cancelled statement the request thread ran no planning data statement.
     */
    @Test
    @Order(19)
    fun `r9 B - an early grouped projection read blocked by a lock ends at the press deadline, cancelled with the lock held`() {
        val run = earlyBlocked()
        println(
            "event=r9b.early table=${run.table} cancel_after_deadline_millis=${run.cancelMillis} " +
                "elapsed_from_inventory_millis=${run.elapsedMillis} waiting_seen_before_cancel_millis=${run.waitingBeforeCancelMillis} " +
                "lock_released_after_cancel_millis=${run.releasedAfterCancelMillis}",
        )
        run.afterCancel.forEach { println("event=r9b.after_cancel seq=${it.seq} bookkeeping=${it.bookkeeping} text=${it.text}") }
        assertSoftly {
            withClue("the first planning data statement is the template family's grouped read") { run.firstIsTemplates shouldBe true }
            withClue("the hook took its lock") { run.failure.shouldBeNull() }
            withClue("the statement was reached on the request thread") { run.reached shouldBe true }
            withClue("it was seen WAITING on the lock before it ended") { run.seenWaiting shouldBe true }
            withClue("the database cancelled it (57014)") { run.cancelled shouldBe true }
            withClue("at the press deadline, not before it: ${run.cancelMillis}ms") { run.atTheDeadline shouldBe true }
            withClue("with the lock still held") { run.lockHeldAtCancel shouldBe true }
            withClue("the refusal, alone: ${run.press.block}") {
                codeOf(run.press.block) shouldBe PLAN_LIMIT
                run.press.block shouldContain "planning took longer than $LATE_DEADLINE_SECONDS seconds"
                run.press.block shouldNotContain "data-promotion-offenders"
                run.press.heldCode shouldBe PLAN_LIMIT
                run.press.heldDetails shouldBe mapOf("limit" to "plan_deadline_seconds", "maximum" to LATE_DEADLINE_SECONDS.toInt())
            }
            withClue("the floor: one inventory GET, no push, no plan-ready event") {
                listOf(run.press.gets, run.press.pushes, run.planReady) shouldBe listOf(1, 0, 0)
            }
            withClue("no planning data statement after the cancelled one") { run.afterCancel.filter { !it.bookkeeping }.shouldBeEmpty() }
        }
    }

    /** r9 §B — what one early-blocked press showed: the press, the statement's three moments, and what ran after it. */
    private class EarlyBlocked(
        val press: Press,
        /** Run 1's first planning data statement: the one the hook held. */
        first: Event,
        val failure: Throwable?,
        val reached: Boolean,
        val cancelledAt: Long?,
        val waitingSeenAt: Long,
        val releasedAt: Long,
        val afterCancel: List<Event>,
        val planReady: Int,
    ) {
        private val deadlineAt = press.inventoryAt + TimeUnit.SECONDS.toNanos(LATE_DEADLINE_SECONDS)
        val table: String? = TABLE.find(first.text)?.groupValues?.get(1)
        val firstIsTemplates: Boolean = Regex("\\b${FAMILY_VERSION_TABLES.first()}\\b").containsMatchIn(first.text)
        val cancelled: Boolean get() = cancelledAt != null
        val cancelMillis: Long? get() = cancelledAt?.let { TimeUnit.NANOSECONDS.toMillis(it - deadlineAt) }
        val elapsedMillis: Long get() = TimeUnit.NANOSECONDS.toMillis(press.returnedAt - press.inventoryAt)
        val waitingBeforeCancelMillis: Long? get() = cancelledAt?.let { TimeUnit.NANOSECONDS.toMillis(it - waitingSeenAt) }
        val releasedAfterCancelMillis: Long? get() = cancelledAt?.let { TimeUnit.NANOSECONDS.toMillis(releasedAt - it) }
        val seenWaiting: Boolean get() = waitingSeenAt > 0 && (cancelledAt ?: Long.MIN_VALUE) > waitingSeenAt
        val lockHeldAtCancel: Boolean get() = releasedAt > (cancelledAt ?: Long.MAX_VALUE)
        val atTheDeadline: Boolean
            get() = (cancelMillis ?: Long.MIN_VALUE) in -MARK_TOLERANCE_MILLIS..TimeUnit.SECONDS.toMillis(ALLOWANCE_SECONDS)
    }

    /**
     * r9 §B — one press on the late boot whose FIRST planning data statement (run 1's) is held by the test's own lock: the
     * hook is armed after the page's GET (which runs the same projection text for the listing) and takes
     * `ACCESS EXCLUSIVE` on the statement's table on its own connection, then starts the `pg_stat_activity` watcher; the
     * lock is released when the POST returned (or 30 s after the send at the latest).
     */
    private fun earlyBlocked(): EarlyBlocked {
        val first = planning.firstData
        val table = checkNotNull(TABLE.find(first.text)?.groupValues?.get(1)) { "the first read names no table: ${first.text}" }
        val held = AtomicReference<Connection?>()
        val failure = AtomicReference<Throwable?>()
        val waitingSeenAt = AtomicLong(-1)
        val releasedAt = AtomicLong(-1)
        val hook =
            Hook(first.text, 1) {
                try {
                    held.set(lockHolder(table))
                    Thread { waitingSeenAt.set(waitingOn(table)) }.apply { isDaemon = true }.start()
                } catch (e: java.sql.SQLException) {
                    failure.set(e)
                }
            }

        fun release() {
            held.getAndSet(null)?.let { connection ->
                releasedAt.compareAndSet(-1, System.nanoTime())
                runCatching { connection.rollback() }
                connection.close()
            }
        }
        val root = a13Root()
        val start = counter.get()
        val press =
            try {
                press(ADMIN, listOf("name" to root), port = portLate, beforePost = { recorder.hook = hook }, release = ::release)
            } finally {
                recorder.hook = null
                release()
            }
        val window = events.filter { it.seq > start }
        val reached = window.firstOrNull { it.kind == Kind.STATEMENT && it.seq == hook.ranAt.get() }
        val cancelled = window.firstOrNull { it.kind == Kind.CANCELLED && it.thread == reached?.thread && it.text == first.text }
        val refused = window.firstOrNull { it.kind == Kind.LOG && it.text.startsWith(REFUSED_EVENT) }
        val afterCancel =
            cancelled
                ?.let { c ->
                    window.filter {
                        it.kind == Kind.STATEMENT && it.thread == c.thread && it.seq > c.seq && it.seq < (refused?.seq ?: Long.MAX_VALUE)
                    }
                }.orEmpty()
        return EarlyBlocked(
            press = press,
            first = first,
            failure = failure.get(),
            reached = reached != null,
            cancelledAt = cancelled?.at,
            waitingSeenAt = waitingSeenAt.get(),
            releasedAt = releasedAt.get(),
            afterCancel = afterCancel,
            planReady = window.count { it.text.startsWith(PLAN_READY_EVENT) },
        )
    }

    /** r9 — a connection of the test's own holding `ACCESS EXCLUSIVE` on [table] in an open transaction. */
    private fun lockHolder(table: String): Connection {
        val connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
        connection.autoCommit = false
        connection.createStatement().use { it.execute("SET lock_timeout = '2s'") }
        connection.createStatement().use { it.execute("LOCK TABLE $table IN ACCESS EXCLUSIVE MODE") }
        return connection
    }

    /** r9 — polls `pg_stat_activity` on its OWN connection until a backend waits on a lock reading [table]; when (nanoTime), or -1. */
    private fun waitingOn(table: String): Long =
        DriverManager.getConnection(database.jdbcUrl, database.username, database.password).use { connection ->
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(BLOCK_SEEN_SECONDS)
            var seen = -1L
            while (seen < 0 && System.nanoTime() < until) {
                if (lockWaiters(connection, table) > 0) seen = System.nanoTime() else Thread.sleep(PROBE_MILLIS)
            }
            seen
        }

    /** The backends other than [connection]'s that wait on a lock with a query naming [table]. */
    private fun lockWaiters(
        connection: Connection,
        table: String,
    ): Int =
        connection
            .prepareStatement(
                "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND state = 'active' " +
                    "AND pid <> pg_backend_pid() AND query ~ ?",
            ).use { statement ->
                statement.setString(1, "\\m$table\\M")
                statement.executeQuery().use { if (it.next()) it.getInt(1) else 0 }
            }

    // ------------------------------------------------------------------ A13's machinery

    /** What run 1 found: the result block, the plan-ready line, B and its table, both statement lists, B's occurrence. */
    private class Planning(
        val block: String,
        val planReady: String,
        val b: Event,
        val table: String,
        val occurrence: Int,
        val planningTexts: Set<String>,
        val afterTexts: Set<String>,
        val earlierOnTable: List<Event>,
        /** r9 — the planning list's FIRST data statement: the first grouped projection read (the template family's). */
        val firstData: Event,
    )

    /** One run 2: its block, the floor, whether B was reached, the statements after B, and the measured times. */
    private class Blocked(
        val press: Press,
        val reached: Boolean,
        val hookFailure: Throwable?,
        val afterB: List<Event>,
        val cancelMillis: Long,
    )

    /** Run 1 once per class: JUnit makes an instance per case, so the result lives in the companion. */
    private val planning: Planning get() = planned ?: runOne().also { planned = it }

    private fun runOne(): Planning {
        val root = a13Root()
        val start = counter.get()
        val press = press(ADMIN, listOf("name" to root))
        val window = events.filter { it.seq > start }
        val ready = window.single { it.kind == Kind.LOG && it.text.startsWith(PLAN_READY_EVENT) }
        val answered = window.first { it.kind == Kind.INVENTORY }
        val thread = window.filter { it.kind == Kind.STATEMENT && it.thread == ready.thread }
        val planningList = thread.filter { it.seq in answered.seq..ready.seq }
        val afterList = thread.filter { it.seq > ready.seq }
        val b = planningList.last { !it.bookkeeping }
        val table = checkNotNull(TABLE.find(b.text)?.groupValues?.get(1)) { "B names no table: ${b.text}" }
        val transactionStart =
            window.lastOrNull { it.connection == b.connection && it.kind != Kind.STATEMENT && it.seq < b.seq }?.seq ?: start
        val earlier =
            window.filter {
                it.kind == Kind.STATEMENT && it.connection == b.connection && it.seq in transactionStart until b.seq && !it.bookkeeping &&
                    Regex("\\b$table\\b").containsMatchIn(it.text)
            }
        val occurrence = thread.filter { !it.bookkeeping && it.text == b.text && it.seq <= b.seq }.size
        println("event=a13.run1 table=$table occurrence=$occurrence b=${b.text}")
        planningList.forEach { println("event=a13.run1.planning seq=${it.seq} conn=${it.connection} text=${it.text}") }
        afterList.forEach { println("event=a13.run1.after seq=${it.seq} conn=${it.connection} text=${it.text}") }
        return Planning(
            block = press.block,
            planReady = ready.text,
            b = b,
            table = table,
            occurrence = occurrence,
            planningTexts = planningList.filter { !it.bookkeeping }.map { it.text }.toSet(),
            afterTexts = afterList.filter { !it.bookkeeping }.map { it.text }.toSet(),
            earlierOnTable = earlier,
            firstData = planningList.first { !it.bookkeeping },
        )
    }

    /** Run 2 once: arms the hook for B, presses on the late boot, ends the lock in a `finally` 30 s after the send at the latest. */
    private fun blocked(): Blocked {
        val run = planning
        val held = AtomicReference<Connection?>()
        val failure = AtomicReference<Throwable?>()
        val hook =
            Hook(run.b.text, run.occurrence) {
                try {
                    val connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
                    held.set(connection)
                    connection.autoCommit = false
                    connection.createStatement().use { it.execute("SET lock_timeout = '2s'") }
                    connection.createStatement().use { it.execute("LOCK TABLE ${run.table} IN ACCESS EXCLUSIVE MODE") }
                } catch (e: java.sql.SQLException) {
                    failure.set(e)
                }
            }
        recorder.hook = hook
        val start = counter.get()
        val press =
            try {
                press(ADMIN, listOf("name" to a13Root()), port = portLate) {
                    held.getAndSet(null)?.let { connection ->
                        runCatching { connection.rollback() }
                        connection.close()
                    }
                }
            } finally {
                recorder.hook = null
                held.getAndSet(null)?.let { connection ->
                    runCatching { connection.rollback() }
                    connection.close()
                }
            }
        val window = events.filter { it.seq > start }
        val reachedAt = window.firstOrNull { it.kind == Kind.STATEMENT && it.text == run.b.text && hook.ranAt.get() == it.seq }
        val afterB =
            if (reachedAt ==
                null
            ) {
                emptyList()
            } else {
                window.filter { it.kind == Kind.STATEMENT && it.thread == reachedAt.thread && it.seq > reachedAt.seq }
            }
        afterB.forEach { println("event=a13.run2.after_b seq=${it.seq} bookkeeping=${it.bookkeeping} text=${it.text}") }
        val deadlineAt = press.inventoryAt + TimeUnit.SECONDS.toNanos(LATE_DEADLINE_SECONDS)
        return Blocked(press, hook.ran.get(), failure.get(), afterB, TimeUnit.NANOSECONDS.toMillis(press.returnedAt - deadlineAt))
    }

    private fun assertBlocked(run: Blocked) {
        val forbidden = planning.planningTexts + planning.afterTexts
        assertSoftly {
            withClue("the hook took its lock") { run.hookFailure.shouldBeNull() }
            withClue("B was reached: the hook ran") { run.reached shouldBe true }
            withClue("the refusal, alone: ${run.press.block}") {
                codeOf(run.press.block) shouldBe "pipeline.promotion.plan_limit_exceeded"
                run.press.block shouldContain "planning took longer than $LATE_DEADLINE_SECONDS seconds"
                run.press.block shouldNotContain "data-promotion-offenders"
            }
            withClue("the POST returned within the deadline plus 5 s") {
                TimeUnit.NANOSECONDS.toMillis(run.press.returnedAt - run.press.sentAt) shouldBeLessThanOrEqual
                    TimeUnit.SECONDS.toMillis(LATE_DEADLINE_SECONDS + ALLOWANCE_SECONDS)
            }
            withClue("the floor: one inventory GET, no push") {
                run.press.gets shouldBe 1
                run.press.pushes shouldBe 0
            }
            withClue(
                "no DATA statement of run 1's lists after B",
            ) { run.afterB.filter { !it.bookkeeping && it.text in forbidden }.shouldBeEmpty() }
        }
    }

    /** A13's fixture, made once: a pipeline over [DATASOURCE] pinning one template release the stub stores with the source's hash. */
    private fun a13Root(): String {
        val root = a13Fixture ?: releasedReader(A13_PIPELINE, releasedTemplate(A13_TEMPLATE)).also { a13Fixture = it }
        stub.answer(inventory(rows = listOf(row("template", A13_TEMPLATE))))
        return root
    }

    private fun tableIsMetadata(table: String): Boolean =
        jdbc.scalar("SELECT count(*)::text FROM information_schema.tables WHERE table_schema = 'public' AND table_name = '$table'") == "1"

    // ------------------------------------------------------------------ the press

    /** One press as the client saw it: the redirect, the held block, the stub's counters for the press, the clock around the POST. */
    private class Press(
        val location: String,
        val block: String,
        val page: String,
        val gets: Int,
        val pushes: Int,
        val sentAt: Long,
        val returnedAt: Long,
        /** When the stub answered the press's inventory GET: the press's deadline opens right after it. */
        val inventoryAt: Long,
        /** r9 — the refusal the session HELD for the redirect (code, details), read before the redirect took it; null for a run. */
        val heldCode: String? = null,
        val heldDetails: Map<*, *>? = null,
        /** level 2 — the held refusal's message, as the refusal carried it; null for a run. */
        val heldMessage: String? = null,
        /** level 2 — the run's tree the session HELD (§C), read before the redirect took it; null for a refusal. */
        val heldTree: Map<*, *>? = null,
        /** #792 — the lake questions the POST made (read before the redirect's GET). */
        val questions: Int = 0,
        /** #792 — the stub's ordered record of the POST's requests: `inventory`, `question <rows>`, `push`. */
        val log: List<String> = emptyList(),
        /** #792 — the `pipeline.promotion.plan_ready` events the POST wrote. */
        val planReady: Int = 0,
        /** #792 — the inventory GETs and the questions the redirect's page made (after the POST's window). */
        val reloadGets: Int = 0,
        val reloadQuestions: Int = 0,
    )

    /**
     * POSTs the form as [user], then reads the stub's counters (before the redirect's GET, which may read an inventory
     * of its own), then follows the redirect in the same session and cuts the result block. The client never follows
     * a redirect by itself and waits [CLIENT_WAIT_SECONDS]; [release] runs [HOLD_BOUND_SECONDS] after the send at the
     * latest, or as soon as the POST returned.
     */
    @Suppress("LongMethod") // the POST, the counters read in its window, the redirect and the reload counts, in one order
    private fun press(
        user: User,
        form: List<Pair<String, String>>,
        port: Int = portSource,
        /** r9 — runs after the page's GET and before the POST (a hook armed here sees the press's statements only). */
        beforePost: () -> Unit = {},
        release: () -> Unit = {},
    ): Press {
        val jwt = E2eSession.jwt(JWT_SECRET, user.id, user.email, workspace = WORKSPACE)
        page(port, jwt, "/promotion", emptyList())
        beforePost()
        val gets = stub.gets.get()
        val pushes = stub.pushes.size
        val questions = stub.questions.size
        val logStart = stub.log.size
        val planReadyBefore = planReadyEvents()
        val body = encodeSelectionForm(form).joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, StandardCharsets.UTF_8) }
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/promotion/promote"))
                .header("Cookie", E2eSession.cookieHeader(jwt))
                .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .timeout(Duration.ofSeconds(CLIENT_WAIT_SECONDS))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        val sentAt = System.nanoTime()
        val future: CompletableFuture<HttpResponse<String>> = client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        val early =
            try {
                future.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                null
            } finally {
                release()
            }
        val response = early ?: future.get(CLIENT_WAIT_SECONDS - HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
        val returnedAt = System.nanoTime()
        val inventoryAt = stub.answeredAt.get()
        val pressGets = stub.gets.get() - gets
        val pressPushes = stub.pushes.size - pushes
        val pressQuestions = stub.questions.size - questions
        val pressLog = stub.log.subList(logStart, stub.log.size).toList()
        val pressPlanReady = planReadyEvents() - planReadyBefore
        val getsAtReturn = stub.gets.get()
        val questionsAtReturn = stub.questions.size
        withClue("the press answers a redirect: ${response.body()}") { response.statusCode() shouldBe HTTP_FOUND }
        val location = response.headers().firstValue("Location").orElse("")
        val servlet = response.headers().allValues("Set-Cookie").map { it.substringBefore(';') }
        val context =
            checkNotNull(
                when (port) {
                    portLate -> late
                    portShort -> short
                    portBounded -> bounded
                    else -> source
                },
            )
        val held = heldRefusal(context, servlet)
        val heldContent = heldContent(context, servlet)
        val html = page(port, jwt, location, servlet)
        val marker = html.indexOf("data-promotion-result")
        withClue("the press's own session reads the result block ($location)") { marker shouldNotBe -1 }
        val start = html.lastIndexOf("<section", marker)
        val block = html.substring(start, html.indexOf("</section>", start) + "</section>".length)
        return Press(
            location,
            block,
            html,
            pressGets,
            pressPushes,
            sentAt,
            returnedAt,
            inventoryAt,
            held?.first,
            held?.second,
            heldMessage = heldContent?.let { member(it, "getMessage") as String? },
            heldTree = heldContent?.let { member(it, "getTree") as Map<*, *>? },
            questions = pressQuestions,
            log = pressLog,
            planReady = pressPlanReady,
            reloadGets = stub.gets.get() - getsAtReturn,
            reloadQuestions = stub.questions.size - questionsAtReturn,
        )
    }

    /** #792 — the `pipeline.promotion.plan_ready` events the capture stamped so far. */
    private fun planReadyEvents(): Int = events.count { it.kind == Kind.LOG && it.text.startsWith(PLAN_READY_EVENT) }

    /**
     * r9 — the refusal `PromotionRunFlash` held in the servlet session named by [cookies] (Tomcat's in-memory session),
     * read by reflection before the redirect's page load takes it (`PromotionTreeWalkE2eTest.heldTree`'s way): its code
     * and its `details`, which the page does not render. Null when the session holds a run or nothing.
     */
    private fun heldRefusal(
        context: ConfigurableApplicationContext,
        cookies: List<String>,
    ): Pair<String, Map<*, *>>? {
        val content = heldContent(context, cookies) ?: return null
        val details = runCatching { content.javaClass.getMethod("getDetails").invoke(content) as Map<*, *> }.getOrNull() ?: return null
        return content.javaClass.getMethod("getCode").invoke(content) as String to details
    }

    /** What `PromotionRunFlash` held in the servlet session named by [cookies]: a run or a refusal; null when nothing. */
    private fun heldContent(
        context: ConfigurableApplicationContext,
        cookies: List<String>,
    ): Any? {
        val server = context.javaClass.getMethod("getWebServer").invoke(context)
        val tomcat = server.javaClass.getMethod("getTomcat").invoke(server)
        val host = tomcat.javaClass.getMethod("getHost").invoke(tomcat)
        val web = checkNotNull((host.javaClass.getMethod("findChildren").invoke(host) as Array<*>).single())
        val manager = web.javaClass.getMethod("getManager").invoke(web)
        val session =
            cookies.firstNotNullOfOrNull { cookie ->
                manager.javaClass.getMethod("findSession", String::class.java).invoke(manager, cookie.substringAfter('='))
            } ?: return null
        val http = session.javaClass.getMethod("getSession").invoke(session)
        val entry = http.javaClass.getMethod("getAttribute", String::class.java).invoke(http, FLASH_KEY) ?: return null
        return entry.javaClass.getMethod("getContent").invoke(entry)
    }

    /** The getter [name] of the held [content], or null when that kind of content has none. */
    private fun member(
        content: Any,
        name: String,
    ): Any? = runCatching { content.javaClass.getMethod(name).invoke(content) }.getOrNull()

    /**
     * A GET of [path] as the session [jwt] plus the servlet [cookies]; the page's HTML. Before a press it is the page the
     * user presses from: its lens and listing read the CACHED inventory, so the press's own GET is the one fresh read.
     */
    private fun page(
        port: Int,
        jwt: String,
        path: String,
        cookies: List<String>,
    ): String {
        val response =
            client.send(
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$port").resolve(path))
                    .header("Cookie", (listOf(E2eSession.cookieHeader(jwt)) + cookies).joinToString("; "))
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        withClue("GET $path") { response.statusCode() shouldBe HTTP_OK }
        return response.body()
    }

    /**
     * A press refused before the first push, with the floor: exactly one more inventory GET and no POST after it. The
     * three are read together (assertSoftly), so a press that was accepted reports its push count beside its redirect.
     */
    private fun refusedBefore(
        user: User,
        vararg form: Pair<String, String>,
        state: String,
    ): Press {
        val press = press(user, form.toList())
        assertSoftly {
            withClue("$state: ${press.block}") {
                press.location shouldContain "error="
                press.gets shouldBe 1
                withClue("zero push requests") { press.pushes shouldBe 0 }
            }
        }
        return press
    }

    /**
     * A planning refusal of the ticked template [root], read from the result block: the code, and the offender [lines]
     * (by default ONE, naming the object it is about: [names]). The block renders an offender as its family, its name and its code; the
     * category travels in the held `details` and is not rendered, so two categories that share a code are told apart
     * here by the object their line names (the draft library, the unresolved key).
     */
    private fun assertPlanningRefused(
        root: String,
        code: String,
        category: String,
        names: String = root,
        lines: List<String> = listOf("template $names: $code"),
    ) {
        stub.answer(inventory())
        val press = refusedBefore(ADMIN, "template" to root, state = category)
        println("event=a9.planning category=$category block=${press.block}")
        assertSoftly {
            codeOf(press.block) shouldBe code
            withClue("the offender lines") { offenderLines(press.block) shouldContainExactly lines }
        }
    }

    private fun codeOf(block: String): String = checkNotNull(CODE.find(block)?.groupValues?.get(1)) { "no code in the block: $block" }

    private fun offenderLines(block: String): List<String> = OFFENDER.findAll(block).map { it.groupValues[1] }.toList()

    // ------------------------------------------------------------------ fixtures through the real routes

    private fun releasedCalculator(name: String): String = name.also { releasePipeline(createPipeline(it, calculatorNodes())) }

    /** A pipeline whose one DQL node reads [DATASOURCE] through [template] at [templateVersion], released. */
    private fun releasedReader(
        name: String,
        template: String,
        templateVersion: Int = 1,
    ): String = name.also { releasePipeline(createPipeline(it, listOf(dqlNode(template, templateVersion)))) }

    private fun releasedTemplate(name: String): String = name.also { releaseTemplate(it, createTemplate(it)) }

    /** Creates the template [name] (`SELECT 1 AS n`, H2, the literal file's type and dialect); answers its draft hash. */
    private fun createTemplate(name: String): String =
        given()
            .port(portSource)
            .contentType(ContentType.JSON)
            .asSession(ownerSession())
            .body(
                mapper.writeValueAsString(
                    mapOf(
                        "id" to name,
                        "dialect" to "H2",
                        "display_name" to "Sender $name",
                        "description" to "Sender fixture",
                        "is_library" to false,
                        "imports" to emptyList<Any>(),
                        "body" to TEMPLATE_BODY,
                    ),
                ),
            ).`when`()
            .post("/api/v1/templates")
            .then()
            .extract()
            .also { withClue("template $name: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_CREATED } }
            .jsonPath()
            .getString("data.body_hash")

    private fun releaseTemplate(
        name: String,
        hash: String,
    ) {
        given()
            .port(portSource)
            .contentType(ContentType.JSON)
            .asSession(ownerSession())
            .header("If-Match", hash)
            .body(mapper.writeValueAsString(mapOf("name" to name)))
            .`when`()
            .post("/api/v1/templates/release")
            .then()
            .extract()
            .also { withClue("release $name: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_OK } }
    }

    /** Version 2 of [name], released: the route's draft over the released 1 (a description change), then the release. */
    private fun releaseNewTemplateVersion(name: String) {
        val read =
            given()
                .port(portSource)
                .asSession(ownerSession())
                .`when`()
                .queryParam("name", name)
                .get("/api/v1/templates")
                .then()
                .extract()
        val tree = mapper.readTree(read.body().asString()).path("data") as com.fasterxml.jackson.databind.node.ObjectNode
        val draft =
            given()
                .port(portSource)
                .contentType(ContentType.JSON)
                .asSession(ownerSession())
                .header("If-Match", tree.path("body_hash").asText())
                .body(
                    mapper.writeValueAsString(
                        mapOf(
                            "id" to name,
                            "dialect" to "H2",
                            "display_name" to "Sender $name",
                            "description" to "Sender fixture, version 2",
                            "is_library" to false,
                            "imports" to emptyList<Any>(),
                            "body" to TEMPLATE_BODY_2,
                        ),
                    ),
                ).`when`()
                .put("/api/v1/templates")
                .then()
                .extract()
        withClue("draft 2 of $name: ${draft.body().asString()}") { draft.statusCode() shouldBe HTTP_OK }
        releaseTemplate(name, draft.jsonPath().getString("data.body_hash"))
    }

    /**
     * REPOSITORY FIXTURE — the save rules refuse these imports, so [importer]'s RELEASED version 1 is rewritten by SQL
     * to import [imported] at 1.
     */
    private fun plantImports(
        importer: String,
        imported: String,
    ) {
        DriverManager.getConnection(database.jdbcUrl, database.username, database.password).use { connection ->
            connection
                .prepareStatement(
                    "UPDATE template_versions tv SET imports_json = jsonb_build_array(jsonb_build_object('id', ?::text, 'version', 1, " +
                        "'alias', 'lib')) FROM templates t WHERE t.id = tv.template_id AND t.name = ? AND tv.version = 1",
                ).use { statement ->
                    statement.setString(1, imported)
                    statement.setString(2, importer)
                    statement.executeUpdate() shouldBe 1
                }
        }
    }

    /** Creates the pipeline [name] with [nodes]; answers its id. */
    private fun createPipeline(
        name: String,
        nodes: List<Map<String, Any?>>,
    ): String =
        given()
            .port(portSource)
            .contentType(ContentType.JSON)
            .asSession(ownerSession())
            .body(mapper.writeValueAsString(pipelineBody(name, nodes)))
            .`when`()
            .post("/api/v1/pipelines")
            .then()
            .extract()
            .also { withClue("pipeline $name: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_CREATED } }
            .jsonPath()
            .getString("data.id")

    private fun releasePipeline(id: String) {
        val hash = pipelineDocument(id).path("body_hash").asText()
        given()
            .port(portSource)
            .asSession(ownerSession())
            .header("If-Match", hash)
            .`when`()
            .post("/api/v1/pipelines/$id/release")
            .then()
            .extract()
            .also { withClue("release $id: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_OK } }
    }

    /**
     * A draft of the released pipeline [id] named [name] (its stored name: no route renames since #1158), through the route,
     * with [description].
     */
    private fun updatePipelineDraft(
        id: String,
        name: String,
        description: String = "Sender fixture, draft 2",
    ) {
        val hash = pipelineDocument(id).path("body_hash").asText()
        val tree = pipelineBody(name, calculatorNodes()) + ("description" to description)
        given()
            .port(portSource)
            .contentType(ContentType.JSON)
            .asSession(ownerSession())
            .header("If-Match", hash)
            .body(mapper.writeValueAsString(tree))
            .`when`()
            .put("/api/v1/pipelines/$id")
            .then()
            .extract()
            .also { withClue("draft 2 of $id: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_OK } }
    }

    private fun pipelineDocument(id: String): JsonNode =
        mapper
            .readTree(
                given()
                    .port(portSource)
                    .asSession(ownerSession())
                    .`when`()
                    .get("/api/v1/pipelines/$id")
                    .then()
                    .extract()
                    .body()
                    .asString(),
            ).path("data")

    /** Runs the draft of [id] through the real execute route and asserts its execution row ended SUCCESS. */
    private fun executeToSuccess(id: String) {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$portSource/api/v1/pipelines/$id/execute"))
                .header("Cookie", E2eSession.cookieHeader(ownerSession()))
                .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(CLIENT_WAIT_SECONDS))
                .POST(HttpRequest.BodyPublishers.ofString("""{"parameters":{}}"""))
                .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        withClue("execute $id: ${response.body().take(LOG_CUT)}") {
            response.statusCode() shouldBe HTTP_OK
            jdbc.scalar("SELECT string_agg(status, ',') FROM pipeline_executions WHERE pipeline_id = '$id'") shouldBe "SUCCESS"
        }
    }

    private fun pipelineBody(
        name: String,
        nodes: List<Map<String, Any?>>,
    ): Map<String, Any?> =
        mapOf("schema_version" to 1, "name" to name, "display_name" to name, "description" to "Sender fixture", "nodes" to nodes)

    /** A node that reads nothing (the rollback boundary class's calculator): a pipeline with no datasource and no template. */
    private fun calculatorNodes(): List<Map<String, Any?>> =
        listOf(
            mapOf(
                "id" to "fq",
                "type" to "CALCULATOR",
                "kind" to "fiscal_quarter",
                "context_key" to "quarter",
                "inputs" to mapOf("date" to "2026-01-15", "fiscal_start" to "01-01"),
            ),
        )

    private fun dqlNode(
        template: String,
        version: Int,
        source: String = DATASOURCE,
    ): Map<String, Any?> =
        mapOf(
            "id" to "read",
            "description" to "sender fixture read",
            "type" to "DQL",
            "source" to source,
            "template" to mapOf("id" to template, "version" to version),
            "output" to mapOf("target" to "caller"),
            "depends_on" to emptyList<String>(),
        )

    // ------------------------------------------------------------------ the stub's documents

    /** The level-1 inventory the stub answers: [rows] stored, [datasources] reported, the posture [authoring]. */
    private fun inventory(
        rows: List<PromotionStubInventory.Row> = emptyList(),
        datasources: List<String> = listOf(DATASOURCE),
        authoring: Boolean = false,
        level: Int = 1,
        endpoints: List<PromotionStubInventory.EndpointRow> = emptyList(),
        /** #792 — the JSON of `lake_table_states` (`true`, `false`, `null`), or null for no member. */
        lakeMember: String? = null,
    ): String =
        PromotionStubInventory.document(
            workspace = WORKSPACE,
            olderLists =
                "\"pipelines\":[],\"templates\":[],\"datasources\":${mapper.writeValueAsString(datasources)}" +
                    lakeMember?.let { ",\"lake_table_states\":$it" }.orEmpty(),
            rows = rows,
            authoringEnabled = authoring,
            promotionSteps = level,
            endpoints = endpoints,
        )

    /** r9 §A — incomplete envelope v1 inventories the client must refuse before projection. */
    private val incompleteInventories: List<Pair<String, String>> =
        listOf(
            "envelope v1, no families" to
                """{"schema_version":1,"correlation_id":"stub","data":{"envelope_version":1,"deployment":"r9",""" +
                """"authoring_enabled":false,"workspace":"$WORKSPACE","datasources":["$DATASOURCE"]}}""",
            "envelope v1, a null stored_releases list" to
                """{"schema_version":1,"correlation_id":"stub","data":{"envelope_version":1,"deployment":"r9",""" +
                """"authoring_enabled":false,"workspace":"$WORKSPACE","datasources":["$DATASOURCE"],""" +
                """"families":{"pipeline":{"transfer_classification":"portable","format_versions":[1],"stored_releases":null}}}}""",
        )

    private fun encodeSelectionForm(form: List<Pair<String, String>>): List<Pair<String, String>> {
        val prefixes =
            mapOf(
                "name" to "pipeline",
                "template" to "template",
                "parameter_set" to "parameter_set",
                "visualization" to "visualization",
                "dashboard" to "dashboard",
                "endpoint" to "api_endpoint",
            )
        return form.map { (k, v) -> prefixes[k]?.let { "selection" to "$it|$v" } ?: (k to v) }
    }

    /** An older target: the inventory without `promotion_steps` and `stored_releases`. */
    private fun withoutSteps(): String =
        """{"schema_version":1,"correlation_id":"stub","data":{"deployment":"pre-523","authoring_enabled":false,""" +
            """"workspace":"$WORKSPACE","pipelines":[],"templates":[],"datasources":["$DATASOURCE"]}}"""

    /** The stub's row at N = T for the source object [name] of [family], read from the source's rows (never typed). */
    private fun row(
        family: String,
        name: String,
    ): PromotionStubInventory.Row =
        PromotionStubInventory.rowOf(
            { DriverManager.getConnection(database.jdbcUrl, database.username, database.password) },
            WORKSPACE,
            family,
            name,
        )

    private fun literalEntries(
        file: String,
        arm: String,
    ): List<JsonNode> = checkNotNull(javaClass.getResourceAsStream(file)) { "no $file" }.use { mapper.readTree(it) }.path(arm).toList()

    private fun names(entry: JsonNode): Set<String> = entry.fieldNames().asSequence().toSet()

    private fun ownerSession(): String = E2eSession.jwt(JWT_SECRET, OWNER.id, OWNER.email, workspace = WORKSPACE)

    // ------------------------------------------------------------------ #792, the lake question inside Promote

    /**
     * #792 case 1 — a capable target answers `absent` for the one table the ticked pipeline reads: the press is refused
     * before any push with the code, `total` 1, `listed` 1 and ONE offender naming the pipeline, its version and its
     * node; the stub received ONE question and ZERO pushes, and the question's body holds the workspace and one row of
     * exactly `datasource` and `written`'s three members.
     */
    @Test
    @Order(20)
    fun `792 case 1 - a capable target answers absent - refused before any push, one question, the offender names the reader`() {
        val name = lakeReader("test/s792/c1/pipe", "lk.c1_events")
        stub.answer(lakeInventory())
        stub.lake.set { _, asked -> answerRows(asked) { "absent" } }

        val press = lakeRefused(name, "case 1")

        press.questions shouldBe 1
        val offender = onlyOffender(press)
        offender["family"] shouldBe "pipeline"
        offender["id"] shouldBe pipelineIdOf(name)
        offender["name"] shouldBe name
        offender["version"] shouldBe 1
        (offender["details"] as Map<*, *>) shouldBe
            mapOf("datasource" to LAKE_DS, "table" to "lk.c1_events", "state" to "absent", "node_id" to "read")
        val question = mapper.readTree(stub.questions.last())
        names(question) shouldBe setOf("workspace", "rows")
        question.path("workspace").asText() shouldBe WORKSPACE
        question.path("rows").size() shouldBe 1
        val row = question.path("rows").path(0)
        names(row) shouldBe setOf("datasource", "written")
        names(row.path("written")) shouldBe setOf("catalog", "schema", "table")
        row.path("datasource").asText() shouldBe LAKE_DS
        row.path("written").path("catalog").isNull shouldBe true
        row.path("written").path("schema").asText() shouldBe "lk"
        row.path("written").path("table").asText() shouldBe "c1_events"
    }

    /** #792 case 2 — the ONLY reader is the CHILD of the ticked pipeline (both planned; the parent reads no lake table). */
    @Test
    @Order(21)
    fun `792 case 2 - the only reader is the planned child - the same refusal, naming the child`() {
        val child = lakeReader("test/s792/c2/child", "lk.c2_events")
        val parent = "test/s792/c2/parent"
        releasePipeline(createPipeline(parent, calculatorNodes() + runChild(child)))
        stub.answer(lakeInventory())
        stub.lake.set { _, asked -> answerRows(asked) { "absent" } }

        val press = lakeRefused(parent, "case 2")

        val offender = onlyOffender(press)
        offender["name"] shouldBe child
        offender["id"] shouldBe pipelineIdOf(child)
        (offender["details"] as Map<*, *>)["table"] shouldBe "lk.c2_events"
    }

    /** #792 case 3 — the inventory has no `lake_table_states`: ZERO questions, and the pushes are made as on the base. */
    @Test
    @Order(22)
    fun `792 case 3 - a target without the member is not asked - the press runs and pushes`() {
        val name = lakeReader("test/s792/c3/pipe", "lk.c3_events")
        stub.answer(lakeInventory(member = null))
        stub.lake.set { _, asked -> answerRows(asked) { "absent" } }

        val press = press(ADMIN, listOf("name" to name))

        withClue("case 3: ${press.location} ${press.block}") {
            press.location shouldContain "ok="
            press.questions shouldBe 0
            press.pushes shouldBe 2
        }
    }

    /** #792 case 4 — the question is answered 404 `workspace.not_found`: that code relayed, its status, the target's message. */
    @Test
    @Order(23)
    fun `792 case 4 - the question answered 404 with a coded envelope - that code relayed, zero pushes`() {
        val name = lakeReader("test/s792/c4/pipe", "lk.c4_events")
        stub.answer(lakeInventory())
        stub.lake.set { _, _ ->
            LakeReply(
                status = HTTP_NOT_FOUND,
                body =
                    """{"schema_version":1,"correlation_id":"stub","error":{"code":"workspace.not_found",""" +
                        """"message":"Workspace 'default' not found.","details":{"workspace":"default"}}}""",
            )
        }

        val press = lakeRefused(name, "case 4", code = "workspace.not_found")

        press.heldDetails?.get("target_status") shouldBe HTTP_NOT_FOUND
        press.heldMessage shouldBe "The promotion target refused: Workspace 'default' not found."
        Regex("""class="ds-toast ds-toast-danger"""").findAll(press.page).count() shouldBe 1
        press.page shouldContain
            """<div class="ds-toast-body">The target has no workspace by this name. Create it there first.</div>"""
        press.page shouldNotContain "Workspace action refused"
    }

    /** #792 case 5 — the question is answered 500 with an EMPTY body: unreachable, `malformed_response`, status 500. */
    @Test
    @Order(24)
    fun `792 case 5 - the question answered 500 with an empty body - unreachable, malformed_response, zero pushes`() {
        val name = lakeReader("test/s792/c5/pipe", "lk.c5_events")
        stub.answer(lakeInventory())
        stub.lake.set { _, _ -> LakeReply(status = HTTP_SERVER_ERROR, body = "") }

        val press = lakeRefused(name, "case 5", code = TARGET_UNREACHABLE)

        press.heldDetails?.get("reason") shouldBe "malformed_response"
        press.heldDetails?.get("target_status") shouldBe HTTP_SERVER_ERROR
    }

    /** #792 case 6 — the answer leaves the asked row out: unreachable, `malformed_response`. */
    @Test
    @Order(25)
    fun `792 case 6 - the answer leaves the asked row out - unreachable, malformed_response, zero pushes`() {
        val name = lakeReader("test/s792/c6/pipe", "lk.c6_events")
        stub.answer(lakeInventory())
        stub.lake.set { _, _ -> LakeReply(body = LAKE_NO_ROWS) }

        val press = lakeRefused(name, "case 6", code = TARGET_UNREACHABLE)

        press.heldDetails?.get("reason") shouldBe "malformed_response"
    }

    /** #792 case 7 — the stub closes the connection on the question without answering: the exception's simple class name. */
    @Test
    @Order(26)
    fun `792 case 7 - the stub closes the connection on the question - unreachable, the exception's class, zero pushes`() {
        val name = lakeReader("test/s792/c7/pipe", "lk.c7_events")
        stub.answer(lakeInventory())
        stub.lake.set { _, _ -> LakeReply(close = true) }

        val press = lakeRefused(name, "case 7", code = TARGET_UNREACHABLE)

        println("event=792.sender_case7 reason=${press.heldDetails?.get("reason")}")
        press.heldDetails?.keys shouldBe setOf("target", "reason")
        (press.heldDetails?.get("reason") as String).shouldNotBeEmpty()
    }

    /**
     * #792 case 8 — the reader is a TICKED parameter set whose selector reads the table. REPOSITORY FIXTURE: a set
     * release probes its selector on the source's own datasource (SelectorProbe), and this source has no lake table to
     * probe, so the set is a released constants-only set and its one index row — selector `region` reading `lk.c8_events`
     * through the lake datasource — is written by SQL beside the scan row its release wrote. The gather reads the index
     * either way (§M.3). The offender is the set's, with `selector` and no `node_id`.
     */
    @Test
    @Order(27)
    fun `792 case 8 - a ticked parameter set whose selector is the reader - refused, the offender carries selector`() {
        val set = releasedConstantsSet("test/s792/c8/filters")
        seedSelectorRow(set, "region", "lk", "c8_events")
        stub.answer(lakeInventory())
        stub.lake.set { _, asked -> answerRows(asked) { "absent" } }

        val press = lakeRefused(set.second, "case 8", field = "parameter_set")

        val offender = onlyOffender(press)
        offender["family"] shouldBe "parameter_set"
        offender["id"] shouldBe set.first
        offender["name"] shouldBe set.second
        (offender["details"] as Map<*, *>) shouldBe
            mapOf("datasource" to LAKE_DS, "table" to "lk.c8_events", "state" to "absent", "selector" to "region")
    }

    /**
     * #792 case 9 — a pipeline with TWO planned releases: version 1 reads `lk.c9_events` (answered `available`), version
     * 2 reads `lk.c9_trips` (`absent`) → both rows asked, in that order; the offender names version 2. Then the stub
     * stores version 1, so the plan holds version 2 alone → the question holds ONE row: a released version outside the
     * plan is not asked about.
     */
    @Test
    @Order(28)
    fun `792 case 9 - two planned releases are both asked in order - a version outside the plan is not`() {
        val name = "test/s792/c9/pipe"
        val first = lakeTemplate("test/s792/c9/events.sql", "lk.c9_events")
        val second = lakeTemplate("test/s792/c9/trips.sql", "lk.c9_trips")
        val id = createPipeline(name, listOf(dqlNode(first, 1, LAKE_DS)))
        releasePipeline(id)
        updatePipelineNodes(id, name, listOf(dqlNode(second, 1, LAKE_DS)))
        releasePipeline(id)
        stub.lake.set { _, asked -> answerRows(asked) { if (it.path("table").asText() == "c9_trips") "absent" else "available" } }
        stub.answer(lakeInventory())

        val both = lakeRefused(name, "case 9, both releases")

        writtenTables(stub.questions.last()) shouldBe listOf("c9_events", "c9_trips")
        onlyOffender(both)["version"] shouldBe 2

        stub.answer(lakeInventory(rows = listOf(row("template", first), row("template", second), versionOne(name))))
        lakeRefused(name, "case 9, version 2 alone")

        writtenTables(stub.questions.last()) shouldBe listOf("c9_trips")
    }

    /**
     * #792 case 10 — THE PER-STEP REFUSAL STILL STOPS A PRESS: no member, and the stub answers the pipeline's step with
     * #791's 409 (one `unresolved` row) → ZERO questions; the run is `stopped` at that step with that code, nothing applied
     * beyond the template step the plan sends first.
     */
    @Test
    @Order(29)
    fun `792 case 10 - an older target - not asked, and the receiver's own 409 stops the run at the pipeline's step`() {
        val name = lakeReader("test/s792/c10/pipe", "c10_events", schema = null)
        stub.answer(lakeInventory(member = null))
        stub.pushReply.set { sent -> if (sent.path("family").asText() == "pipeline") HTTP_CONFLICT to stepLakeRefusal(name) else null }
        try {
            val press = press(ADMIN, listOf("name" to name))

            val tree = mapper.valueToTree<JsonNode>(press.heldTree)
            withClue("case 10: ${press.location} $tree") {
                press.questions shouldBe 0
                tree.path("state").asText() shouldBe "stopped"
                tree.path("applied").map { it.path("family").asText() } shouldBe listOf("template")
                val stopped = tree.path("stopped")
                stopped.path("family").asText() shouldBe "pipeline"
                stopped.path("refusal").path("code").asText() shouldBe LAKE_UNAVAILABLE
                stopped
                    .path("refusal")
                    .path("details")
                    .path("unavailable")
                    .path(0)
                    .path("state")
                    .asText() shouldBe "unresolved"
            }
        } finally {
            stub.pushReply.set(null)
        }
    }

    /** #792 case 11 (a) — R4.1 on a capable target: authoring on at the target is refused alone; zero questions, zero pushes. */
    @Test
    @Order(50)
    fun `792 case 11 (a) - R4_1 authoring on at a capable target - refused before the question`() {
        val name = lakeReader("test/s792/c11a/pipe", "lk.c11a_events")
        stub.answer(lakeInventory(authoring = true))

        val press = refusedBefore(ADMIN, "name" to name, state = "case 11 (a)")

        codeOf(press.block) shouldBe "pipeline.promotion.target_is_authoring"
        press.questions shouldBe 0
    }

    /**
     * #792 case 11 (b) — R4.2: the suite's PROMOTER ticks a lake pipeline that has a draft and NO released version → #523's
     * answer for a lensed caller, one offender `absent` / `pipeline.execution.not_found` with the submitted name and no id
     * or version; zero questions, zero pushes.
     */
    @Test
    @Order(51)
    fun `792 case 11 (b) - R4_2 a promoter ticks a pipeline with no release - the absent offender, no question`() {
        val name = "test/s792/c11b/pipe"
        createPipeline(name, listOf(dqlNode(lakeTemplate("test/s792/c11b/read.sql", "lk.c11b_events"), 1, LAKE_DS)))
        stub.answer(lakeInventory())

        val press = refusedBefore(PROMOTER, "name" to name, state = "case 11 (b)")

        press.questions shouldBe 0
        press.heldCode shouldBe ABSENT_PIPELINE
        Regex("""class="ds-toast ds-toast-danger"""").findAll(press.page).count() shouldBe 1
        press.page shouldContain
            """<div class="ds-toast-body">A selected object is not available to promote. The result below shows the refusal.</div>"""
        press.page shouldNotContain "The target has no workspace by this name."
        press.page shouldNotContain "No user or workspace with that identity exists."
        press.page shouldNotContain "Workspace action refused"
        @Suppress("UNCHECKED_CAST")
        val offenders = press.heldDetails?.get("offenders") as List<Map<String, Any?>>
        offenders.size shouldBe 1
        offenders.single()["category"] shouldBe "absent"
        offenders.single()["code"] shouldBe ABSENT_PIPELINE
        offenders.single()["family"] shouldBe "pipeline"
        offenders.single()["name"] shouldBe name
        offenders.single().keys.contains("id") shouldBe false
        offenders.single().keys.contains("version") shouldBe false
    }

    /**
     * #792 case 11 (d) — R4.4: a draft dependency. REPOSITORY FIXTURE (as #523's own case): the lake template the
     * pipeline pins has its stored imports rewritten, after the pipeline's release (which refuses a draft dependency),
     * to name a DRAFT-only library. Zero questions, zero pushes.
     */
    @Test
    @Order(52)
    fun `792 case 11 (d) - R4_4 a draft dependency under a lake reader - refused before the question`() {
        val template = lakeTemplate("test/s792/c11d/read.sql", "lk.c11d_events")
        val library = "test/s792/c11d/library.sql"
        val name = "test/s792/c11d/pipe".also { releasePipeline(createPipeline(it, listOf(dqlNode(template, 1, LAKE_DS)))) }
        createTemplate(library)
        plantImports(template, library)
        stub.answer(lakeInventory())

        val press = refusedBefore(ADMIN, "name" to name, state = "case 11 (d)")

        codeOf(press.block) shouldBe "template.release.dependency_not_released"
        press.questions shouldBe 0
    }

    /**
     * #792 case 12 — THE LARGE PLAN: two steps whose index rows hold 501 distinct written names, 500 under the child A and
     * the 501st under its parent B (REPOSITORY FIXTURE for the bulk: A's release indexes its one real row and 499 more
     * are written by SQL; §M.3). First press, all `available` but the 501st: TWO questions (500, then 1), ZERO pushes, one
     * offender naming B and `lk.t500`. Second press, all `available`: both questions come before the first push, and the
     * press completes with A and B applied.
     */
    @Test
    @Order(53)
    fun `792 case 12 - 501 names over two steps - two questions in plan order before any push, then the completed press`() {
        val large = largePlan()
        stub.answer(lakeInventory())
        stub.lake.set { _, asked -> answerRows(asked) { if (it.path("table").asText() == "t500") "absent" else "available" } }

        val refused = lakeRefused(large.parent, "case 12, first press")

        refused.questions shouldBe 2
        refused.log.filter { it.startsWith("question") } shouldBe listOf("question 500", "question 1")
        val offender = onlyOffender(refused)
        offender["name"] shouldBe large.parent
        (offender["details"] as Map<*, *>)["table"] shouldBe "lk.t500"

        stub.lake.set { _, asked -> answerRows(asked) { "available" } }
        val completed = press(ADMIN, listOf("name" to large.parent))

        val tree = mapper.valueToTree<JsonNode>(completed.heldTree)
        withClue("case 12, second press: ${completed.log} $tree") {
            completed.log.filter { it != "inventory" }.take(2) shouldBe listOf("question 500", "question 1")
            completed.log.indexOfFirst { it == "push" } shouldBe completed.log.indexOf("question 1") + 1
            tree.path("state").asText() shouldBe "completed"
            val pipelines = tree.path("applied").filter { it.path("family").asText() == "pipeline" }
            pipelines.map {
                it
                    .path("objects")
                    .path(0)
                    .path("name")
                    .asText()
            } shouldBe listOf(large.child, large.parent)
        }
    }

    /** #792 case 13 — the fixture of case 12, every name `absent` with its own `resolved`: 501 offenders, nothing cut. */
    @Test
    @Order(54)
    fun `792 case 13 - every missing table past the request cap - total 501, listed 501, the last offender is the 501st`() {
        val large = largePlan()
        stub.answer(lakeInventory())
        stub.lake.set { _, asked -> answerRows(asked) { "absent" } }

        val press = lakeRefused(large.parent, "case 13")

        press.questions shouldBe 2
        press.heldDetails?.get("total") shouldBe LARGE_NAMES
        press.heldDetails?.get("listed") shouldBe LARGE_NAMES
        @Suppress("UNCHECKED_CAST")
        val offenders = press.heldDetails?.get("offenders") as List<Map<String, Any?>>
        offenders.size shouldBe LARGE_NAMES
        offenders.last()["name"] shouldBe large.parent
        (offenders.last()["details"] as Map<*, *>)["table"] shouldBe "lk.t500"
    }

    /** #792 case 14 — the second question is held past the client's wait (a 2 s client, its own boot). */
    @Test
    @Order(55)
    fun `792 case 14 - the second question outlives the client's wait after a finding - the unreachable refusal, no run`() {
        val hold = CountDownLatch(1)
        try {
            secondRequestFails("case 14", port = shortPort(), release = { hold.countDown() }) { LakeReply(hold = hold) }
        } finally {
            hold.countDown()
        }
    }

    /** #792 case 15 — the second question's connection is closed without an answer. */
    @Test
    @Order(56)
    fun `792 case 15 - the second question's connection is closed after a finding - the unreachable refusal, no run`() {
        secondRequestFails("case 15") { LakeReply(close = true) }
    }

    /** #792 case 16 — the second answer holds NO row: the asked row is missing. */
    @Test
    @Order(57)
    fun `792 case 16 - the second answer misses the asked row after a finding - malformed, no run`() {
        secondRequestFails("case 16") { LakeReply(body = LAKE_NO_ROWS) }
    }

    /** #792 case 17 — the second answer holds the asked row and one that was not asked. */
    @Test
    @Order(58)
    fun `792 case 17 - the second answer holds an extra row after a finding - malformed, no run`() {
        secondRequestFails("case 17") { asked ->
            val extra = mapper.readTree("""{"rows":[{"datasource":"$LAKE_DS","written":{"catalog":null,"schema":"lk","table":"zz"}}]}""")
            answerRows(asked, extra = extra) { "available" }
        }
    }

    /** #792 case 18 — the second answer holds the asked row twice. */
    @Test
    @Order(59)
    fun `792 case 18 - the second answer holds the asked row twice after a finding - malformed, no run`() {
        secondRequestFails("case 18") { asked -> answerRows(asked, extra = asked) { "available" } }
    }

    /**
     * Cases 14 to 18: the fixture of case 12; the FIRST question answers 499 rows `available` and ONE (`lk.t0`) `absent`,
     * so a finding is in hand when the SECOND question is answered by [second]. Three observations kept apart. THE POST:
     * the refusal redirect of `target_unreachable`, never `ok=` and never the lake code; inside its window ONE inventory
     * GET, exactly two questions (500, then 1), ZERO pushes and no plan-ready event. THE PAGE: the refused block with
     * that code and nothing of the first answer's missing table. THE RELOAD: one more inventory GET and no question.
     */
    private fun secondRequestFails(
        case: String,
        port: Int = portSource,
        release: () -> Unit = {},
        second: (JsonNode) -> LakeReply,
    ) {
        val large = largePlan()
        stub.answer(lakeInventory())
        val first = stub.questions.size
        stub.lake.set { index, asked ->
            if (index == first) answerRows(asked) { if (it.path("table").asText() == "t0") "absent" else "available" } else second(asked)
        }

        val press = press(ADMIN, listOf("name" to large.parent), port = port, release = release)

        withClue("$case, the POST: ${press.location} ${press.log}") {
            press.location shouldContain "error=target_unreachable"
            press.location shouldContain "result="
            press.location shouldNotContain "ok="
            press.location shouldNotContain "lake_table_unavailable"
            press.gets shouldBe 1
            press.log.filter { it.startsWith("question") } shouldBe listOf("question 500", "question 1")
            press.pushes shouldBe 0
            press.planReady shouldBe 0
        }
        withClue("$case, the page: ${press.block}") {
            press.block shouldContain "data-state=\"refused\""
            codeOf(press.block) shouldBe TARGET_UNREACHABLE
            press.block shouldNotContain "data-promotion-lake-table"
            press.block shouldNotContain "lk.t0"
            press.block shouldNotContain "in all."
        }
        withClue("$case, the reload") {
            press.reloadGets shouldBe 1
            press.reloadQuestions shouldBe 0
        }
    }

    // ---- #1167, #1168, #1169: the target's answer is for the workspace asked, bounded in bytes and in time

    /** #1167 case (a) — the press's inventory read is answered with a VALID document for ANOTHER workspace. */
    @Test
    @Order(60)
    fun `1167 case a - the inventory answered for another workspace - unreachable, workspace_mismatch, zero pushes`() {
        val name = "test/s1167/a/pipe".also { releasePipeline(createPipeline(it, calculatorNodes())) }
        stub.answer(
            PromotionStubInventory.document(
                workspace = "elsewhere",
                olderLists = "\"pipelines\":[],\"templates\":[],\"datasources\":${mapper.writeValueAsString(listOf(DATASOURCE))}",
                rows = emptyList(),
            ),
        )

        val press = refusedBefore(ADMIN, "name" to name, state = "1167 case a")

        withClue("1167 case a: ${press.heldCode} ${press.heldDetails}") {
            press.heldCode shouldBe TARGET_UNREACHABLE
            press.heldDetails?.get("reason") shouldBe "workspace_mismatch"
            press.heldDetails?.get("target_status") shouldBe HTTP_OK
        }
    }

    /**
     * #1168 case (b) — a sender booted with `max-target-response-bytes=1048576` as a PROPERTY (the production bean reads
     * it; no test code builds the client) and a VALID inventory for the asked workspace padded to about 2 MiB.
     */
    @Test
    @Order(61)
    fun `1168 case b - an inventory over the configured ceiling - unreachable, answer_too_large, zero pushes`() {
        val name = "test/s1167/b/pipe".also { releasePipeline(createPipeline(it, calculatorNodes())) }
        stub.answer(inventory() + " ".repeat(TWO_MIB))

        val press = press(ADMIN, listOf("name" to name), port = boundedPort())

        withClue("1168 case b: ${press.location} ${press.heldCode} ${press.heldDetails}") {
            press.location shouldContain "error="
            press.gets shouldBe 1
            press.pushes shouldBe 0
            press.heldCode shouldBe TARGET_UNREACHABLE
            press.heldDetails?.get("reason") shouldBe "answer_too_large"
            press.heldDetails?.get("target_status") shouldBe HTTP_OK
        }
    }

    /**
     * #1169 case (c) — the 2 s sender ([shortPort]); the stub sends the inventory's headers and half its body and holds
     * the rest on a latch (30 s at most). The press is refused `answer_deadline` in under 10 s, while the latch is STILL
     * closed: the same reason arriving after the latch opened would be a failure.
     */
    @Test
    @Order(62)
    fun `1169 case c - an inventory body that stalls past the request wait - unreachable, answer_deadline, zero pushes`() {
        val name = "test/s1167/c/pipe".also { releasePipeline(createPipeline(it, calculatorNodes())) }
        stub.answer(inventory())
        val hold = CountDownLatch(1)
        val stillClosed = AtomicBoolean(false)
        val press =
            try {
                press(
                    ADMIN,
                    listOf("name" to name),
                    port = shortPort(),
                    beforePost = { stub.inventoryHold.set(hold) },
                    release = {
                        stillClosed.set(hold.count == 1L)
                        hold.countDown()
                    },
                )
            } finally {
                hold.countDown()
                stub.inventoryHold.set(null)
            }

        val seconds = TimeUnit.NANOSECONDS.toSeconds(press.returnedAt - press.sentAt)
        println("event=1169.case_c press_seconds=$seconds")
        withClue("1169 case c: ${press.location} ${press.heldCode} ${press.heldDetails}") {
            press.location shouldContain "error="
            press.gets shouldBe 1
            press.pushes shouldBe 0
            press.heldCode shouldBe TARGET_UNREACHABLE
            press.heldDetails?.get("reason") shouldBe "answer_deadline"
            press.heldDetails?.get("target_status") shouldBe HTTP_OK
            seconds shouldBeLessThanOrEqual PRESS_BOUND_SECONDS
            withClue("the latch was still closed when the press returned") { stillClosed.get() shouldBe true }
        }
    }

    // ---- #1190: a cold-cache press reads the target's inventory once

    /**
     * #1190 — the suite's PROMOTER presses with the source's cached inventory DROPPED after the page's GET and before
     * the POST (R1: `beforePost`, the default window, one workspace). The redirecting POST renders no view, so the
     * shell's lens is never asked and the press's own fresh read is the window's ONE inventory GET; zero questions,
     * zero pushes, the held R4.2 refusal, and ONE reload GET (the press cleared the entry on its way out).
     */
    @Test
    @Order(63)
    fun `1190 - a promoter's press on a cold cache - one inventory read, the held refusal, zero pushes`() {
        val name = "test/s1190/cold/pipe".also { createPipeline(it, calculatorNodes()) }
        stub.answer(inventory())

        val press = press(PROMOTER, listOf("name" to name), beforePost = { dropCachedInventory() })

        println("event=1190.cold_press gets=${press.gets} reload_gets=${press.reloadGets} log=${press.log}")
        assertSoftly {
            withClue("1190, the POST's window: ${press.location} ${press.log}") {
                press.location shouldContain "error="
                press.gets shouldBe 1
                press.pushes shouldBe 0
                press.questions shouldBe 0
                press.heldCode shouldBe ABSENT_PIPELINE
            }
            withClue("1190, the page: ${press.block}") {
                press.block shouldContain "data-state=\"refused\""
                codeOf(press.block) shouldBe ABSENT_PIPELINE
            }
            withClue("1190, the reload") { press.reloadGets shouldBe 1 }
        }
    }

    /** Case (b)'s boot, ONCE: the same database, the answer ceiling at 1 MiB as a boot property. */
    private fun boundedPort(): Int {
        if (bounded == null) {
            bounded =
                start(
                    planDeadlineSeconds = null,
                    boot = listOf("--datapipelines.deployment.promotion.max-target-response-bytes=$ONE_MIB"),
                )
            portBounded = portOf(bounded)
        }
        return portBounded
    }

    // ---- #792 fixtures

    /** The level-1 inventory with the lake datasource reported and, unless [member] is null, `lake_table_states`. */
    private fun lakeInventory(
        rows: List<PromotionStubInventory.Row> = emptyList(),
        member: String? = "true",
        authoring: Boolean = false,
    ): String {
        ensureLakeDatasource()
        return inventory(rows = rows, datasources = listOf(DATASOURCE, LAKE_DS), authoring = authoring, lakeMember = member)
    }

    /**
     * A press of [name] (under the form field [field]) refused before any push with [code]: the redirect's `error=`, one
     * inventory GET, zero pushes, zero plan-ready events, and after it ONE reload GET (the refused press cleared the cache).
     */
    private fun lakeRefused(
        name: String,
        case: String,
        code: String = LAKE_UNAVAILABLE,
        field: String = "name",
    ): Press {
        val press = refusedBefore(ADMIN, field to name, state = case)
        withClue("$case: ${press.heldCode} ${press.heldDetails}") {
            press.heldCode shouldBe code
            press.planReady shouldBe 0
            press.reloadGets shouldBe 1
        }
        return press
    }

    /** The one offender of a lake refusal with `total` and `listed` 1. */
    private fun onlyOffender(press: Press): Map<*, *> {
        press.heldDetails?.get("total") shouldBe 1
        press.heldDetails?.get("listed") shouldBe 1
        val offenders = press.heldDetails?.get("offenders") as List<*>
        offenders.size shouldBe 1
        val offender = offenders.single() as Map<*, *>
        offender["category"] shouldBe "lake_table_unavailable"
        offender["code"] shouldBe LAKE_UNAVAILABLE
        return offender
    }

    /** The written table of every row of the question [body], in order. */
    private fun writtenTables(body: String): List<String> =
        mapper.readTree(body).path("rows").map { it.path("written").path("table").asText() }

    /** [LAKE_DS] on the source, ONCE: a LAKE datasource through the real route, in-memory DuckDB, no table registered. */
    private fun ensureLakeDatasource() {
        if (lakeDatasourceReady) return
        given()
            .port(portSource)
            .contentType(ContentType.JSON)
            .asSession(ownerSession())
            .body(
                """{"name": "$LAKE_DS", "display_name": "Sender 792 lake", "dialect": "LAKE",
                   "jdbc_url": "jdbc:duckdb::memory:", "credential": {"kind": "none"}}""",
            ).`when`()
            .post("/api/v1/datasources")
            .then()
            .statusCode(HTTP_CREATED)
        lakeDatasourceReady = true
    }

    /** A released LAKE template [name] whose body reads [table]; answers its name. */
    private fun lakeTemplate(
        name: String,
        table: String,
    ): String {
        val hash =
            given()
                .port(portSource)
                .contentType(ContentType.JSON)
                .asSession(ownerSession())
                .body(
                    mapper.writeValueAsString(
                        mapOf(
                            "id" to name,
                            "dialect" to "LAKE",
                            "display_name" to "Sender $name",
                            "description" to "Sender 792 lake fixture",
                            "is_library" to false,
                            "imports" to emptyList<Any>(),
                            "body" to "SELECT id FROM $table",
                        ),
                    ),
                ).`when`()
                .post("/api/v1/templates")
                .then()
                .extract()
                .also { withClue("lake template $name: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_CREATED } }
                .jsonPath()
                .getString("data.body_hash")
        releaseTemplate(name, hash)
        return name
    }

    /** A released pipeline of one DQL node `read` reading [table], schema-qualified or not, through [LAKE_DS]; answers its name. */
    private fun lakeReader(
        name: String,
        table: String,
        schema: String? = null,
    ): String {
        ensureLakeDatasource()
        val template = lakeTemplate("$name.sql".replace("/pipe.sql", "/read.sql"), listOfNotNull(schema, table).joinToString("."))
        return name.also { releasePipeline(createPipeline(it, listOf(dqlNode(template, 1, LAKE_DS)))) }
    }

    /** A PIPELINE node that runs [child] at version 1. */
    private fun runChild(child: String): Map<String, Any?> =
        mapOf(
            "id" to "run_child",
            "description" to "run the child",
            "type" to "PIPELINE",
            "pipeline" to mapOf("name" to child, "version" to 1),
            "depends_on" to emptyList<String>(),
        )

    /** A draft of the released pipeline [id] with [nodes], through the route. */
    private fun updatePipelineNodes(
        id: String,
        name: String,
        nodes: List<Map<String, Any?>>,
    ) {
        val hash = pipelineDocument(id).path("body_hash").asText()
        given()
            .port(portSource)
            .contentType(ContentType.JSON)
            .asSession(ownerSession())
            .header("If-Match", hash)
            .body(mapper.writeValueAsString(pipelineBody(name, nodes)))
            .`when`()
            .put("/api/v1/pipelines/$id")
            .then()
            .extract()
            .also { withClue("draft of $id: ${it.body().asString()}") { it.statusCode() shouldBe HTTP_OK } }
    }

    /** The stub's row for release 1 of the source pipeline [name], read from the source's rows. */
    private fun versionOne(name: String): PromotionStubInventory.Row {
        val id = pipelineIdOf(name)
        val hash = jdbc.scalar("SELECT body_hash FROM pipeline_versions WHERE pipeline_id = '$id' AND version = 1")
        return row("pipeline", name).copy(version = 1, hash = hash)
    }

    /** A released parameter set of one constants parameter `region`; answers its id and name. */
    private fun releasedConstantsSet(name: String): Pair<String, String> {
        val parameters =
            listOf(
                mapOf(
                    "name" to "region",
                    "label" to "Region",
                    "type" to "STRING",
                    "kind" to "SELECT",
                    "cardinality" to "SINGLE",
                    "source" to mapOf("constants" to listOf(mapOf("value" to "north", "display_value" to "North", "is_default" to true))),
                ),
            )
        val created =
            given()
                .port(portSource)
                .contentType(ContentType.JSON)
                .asSession(ownerSession())
                .body(
                    mapper.writeValueAsString(
                        mapOf("name" to name, "display_name" to name, "description" to "", "parameters" to parameters),
                    ),
                ).post("/api/v1/parameter-sets")
        withClue("set $name: ${created.asString()}") { created.statusCode shouldBe HTTP_CREATED }
        val data = mapper.readTree(created.asString()).path("data")
        val id = data.path("id").asText()
        val released =
            given()
                .port(portSource)
                .asSession(ownerSession())
                .contentType(ContentType.JSON)
                .header("If-Match", data.path("body_hash").asText())
                .post("/api/v1/parameter-sets/$id/release")
        withClue("release $name: ${released.asString()}") { released.statusCode shouldBe HTTP_OK }
        return id to name
    }

    /** REPOSITORY FIXTURE — one index row of [set]'s version 1: its [selector] reads `[schema].[table]` through [LAKE_DS]. */
    private fun seedSelectorRow(
        set: Pair<String, String>,
        selector: String,
        schema: String,
        table: String,
    ) {
        val workspace = jdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$WORKSPACE'")
        jdbc.execute(
            "INSERT INTO lake_reference_scans (workspace_id, family, entity_id, version, name, status, scanner_version) " +
                "VALUES ('$workspace', 'parameter_set', '${set.first}', 1, '${set.second}', 'exact', 2) ON CONFLICT DO NOTHING",
        )
        jdbc.execute(
            "INSERT INTO lake_table_references (workspace_id, family, entity_id, version, ordinal, selector, template_id, " +
                "template_version, datasource_name, written_schema, written_table, resolved, namespace, table_name, statement_index) " +
                "VALUES ('$workspace', 'parameter_set', '${set.first}', 1, 0, '$selector', 'test/s792/c8/selector.sql', 1, " +
                "'$LAKE_DS', '$schema', '$table', TRUE, ARRAY['$schema'], '$table', 0)",
        )
    }

    /** Case 12's fixture: the child and its parent. */
    private class LargePlan(
        val child: String,
        val parent: String,
    )

    /**
     * Case 12's fixture, ONCE per run: the child A reads `lk.t0` through its release's real scan and 499 more names
     * `lk.t1` to `lk.t499` written by SQL as further rows of the same version; the parent B runs A at version 1 and reads
     * `lk.t500`. 501 distinct written names, 500 under A's step and the 501st under B's.
     */
    private fun largePlan(): LargePlan {
        largeFixture?.let { return it }
        val child = lakeReader("test/s792/large/child", "t0", schema = "lk")
        val childId = pipelineIdOf(child)
        val workspace = jdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$WORKSPACE'")
        val first =
            jdbc.row(
                "SELECT ordinal::text AS o, template_id AS t FROM lake_table_references WHERE entity_id = '$childId' AND version = 1",
            )
        val start = first.getValue("o").toInt() + 1
        val values =
            (1 until LARGE_NAMES - 1).joinToString(", ") { n ->
                "('$workspace', 'pipeline', '$childId', 1, ${start + n - 1}, 'read', '${first.getValue("t")}', 1, '$LAKE_DS', " +
                    "'lk', 't$n', TRUE, ARRAY['lk'], 't$n', 0)"
            }
        jdbc.execute(
            "INSERT INTO lake_table_references (workspace_id, family, entity_id, version, ordinal, node_id, template_id, " +
                "template_version, datasource_name, written_schema, written_table, resolved, namespace, table_name, " +
                "statement_index) VALUES $values",
        )
        val parentTemplate = lakeTemplate("test/s792/large/parent.sql", "lk.t500")
        val parent = "test/s792/large/parent"
        releasePipeline(createPipeline(parent, listOf(dqlNode(parentTemplate, 1, LAKE_DS)) + runChild(child)))
        return LargePlan(child, parent).also { largeFixture = it }
    }

    /** #791's step refusal for [name]'s pipeline: one `unresolved` row, the receiver's own 409 envelope. */
    private fun stepLakeRefusal(name: String): String =
        """{"schema_version":1,"correlation_id":"stub","error":{"code":"$LAKE_UNAVAILABLE","message":"The step reads a lake """ +
            """table this deployment cannot serve.","details":{"unavailable":[{"family":"pipeline","name":"$name","version":1,""" +
            """"node_id":"read","datasource":"$LAKE_DS","table":"c10_events","state":"unresolved","via":[]}],""" +
            """"unavailable_truncated":false}}}"""

    /** The 2 s client's boot (case 14), ONCE: the same database, [ShortWait] rebuilding the client. */
    private fun shortPort(): Int {
        if (short == null) {
            short = start(planDeadlineSeconds = null, extra = listOf(ShortWait))
            portShort = portOf(short)
        }
        return portShort
    }

    // ------------------------------------------------------------------ the recorder, the capture and the stub

    /** What the one counter stamps. */
    enum class Kind { STATEMENT, BEGIN, END, INVENTORY, LOG, CANCELLED }

    /** One stamped event: its number from the ONE counter, its kind, its thread, its connection (a checkout) and its text. */
    class Event(
        val seq: Long,
        val kind: Kind,
        val thread: Long,
        val connection: Int,
        val text: String,
        /** r9 — when it was stamped (`System.nanoTime`, this JVM's: the booted servers run in it). */
        val at: Long = System.nanoTime(),
    ) {
        /** The bounded reader's own statements (`StatementCeiling`): they read no table, and are never B. */
        val bookkeeping: Boolean get() = kind == Kind.STATEMENT && text in BOOKKEEPING
    }

    /** ONE armed hook: before the [occurrence]-th DATA execution of [text] on a request thread, [action] runs once. */
    class Hook(
        val text: String,
        val occurrence: Int,
        val action: () -> Unit,
    ) {
        val seen = AtomicInteger()
        val ran = AtomicBoolean()
        val ranAt = AtomicLong(-1)
    }

    /**
     * Wraps the metadata `DataSource` bean (test code only, the idea of `CountingDataSource`): every connection checkout
     * is numbered, `setAutoCommit(false)` stamps a transaction's start, `commit` and `rollback` its end, and every
     * statement execution is stamped with its text before it runs. An exception of the wrapped call passes unchanged.
     */
    class Recorder : BeanPostProcessor {
        @Volatile
        var hook: Hook? = null

        private val checkouts = AtomicInteger()

        override fun postProcessAfterInitialization(
            bean: Any,
            beanName: String,
        ): Any {
            if (beanName != DATA_SOURCE_BEAN || bean !is DataSource) return bean
            return proxy(bean, DataSource::class.java, Closeable::class.java) { method, args ->
                val result = call(bean, method, args)
                if (method.name == "getConnection") connection(result as Connection) else result
            }
        }

        private fun connection(target: Connection): Connection {
            val id = checkouts.incrementAndGet()
            lateinit var self: Connection
            self =
                proxy(target, Connection::class.java) { method, args ->
                    when (method.name) {
                        "prepareStatement", "prepareCall" -> {
                            statement(
                                call(target, method, args) as Statement,
                                self,
                                id,
                                args?.get(0) as String,
                            )
                        }

                        "createStatement" -> {
                            statement(call(target, method, args) as Statement, self, id, null)
                        }

                        "setAutoCommit" -> {
                            call(target, method, args).also { if (args?.get(0) == false) stamp(Kind.BEGIN, id, "") }
                        }

                        "commit", "rollback" -> {
                            call(target, method, args).also { stamp(Kind.END, id, method.name) }
                        }

                        else -> {
                            call(target, method, args)
                        }
                    }
                }
            return self
        }

        private fun statement(
            target: Statement,
            owner: Connection,
            id: Int,
            prepared: String?,
        ): Statement {
            val type =
                when (target) {
                    is CallableStatement -> CallableStatement::class.java
                    is PreparedStatement -> PreparedStatement::class.java
                    else -> Statement::class.java
                }
            return proxy(target, type) { method, args ->
                when {
                    method.name == "getConnection" -> {
                        owner
                    }

                    method.name.startsWith("execute") && method.name != "executeBatch" -> {
                        val text = (args?.firstOrNull() as? String) ?: prepared.orEmpty()
                        val event = stamp(Kind.STATEMENT, id, text)
                        armed(event)
                        try {
                            call(target, method, args)
                        } catch (e: java.sql.SQLException) {
                            // r9 — a statement the database cancelled at its timeout (SQLSTATE 57014), stamped when it ended.
                            if (e.sqlState == QUERY_CANCELED) stamp(Kind.CANCELLED, id, text)
                            throw e
                        }
                    }

                    else -> {
                        call(target, method, args)
                    }
                }
            }
        }

        private fun armed(event: Event) {
            val current = hook ?: return
            if (event.bookkeeping || event.text != current.text || !Thread.currentThread().name.startsWith("http-nio")) return
            if (current.seen.incrementAndGet() == current.occurrence && current.ran.compareAndSet(false, true)) {
                current.ranAt.set(event.seq)
                current.action()
            }
        }
    }

    /** The log events the counter stamps: `pipeline.promotion.plan_ready` and the action's refusal line. */
    class Capture : AppenderBase<ILoggingEvent>() {
        override fun append(event: ILoggingEvent) {
            val message = event.formattedMessage
            if (message.startsWith(PLAN_READY_EVENT) || message.startsWith(REFUSED_EVENT)) stamp(Kind.LOG, 0, message)
        }
    }

    /** The recording stub target. */
    class Stub {
        private val document = AtomicReference("")
        val gets = AtomicInteger()
        val pushes = CopyOnWriteArrayList<String>()
        val answeredAt = AtomicLong()

        /** level 2, pair (c) — when set, the push answer: the predecessor's reader and writer stand in for [reply]. */
        val handler = AtomicReference<((String) -> String)?>(null)

        /** #792 — the lake questions' bodies, in arrival order. */
        val questions = CopyOnWriteArrayList<String>()

        /** #792 — every request in arrival order: `inventory`, `question <rows>`, `push`. */
        val log = CopyOnWriteArrayList<String>()

        /** #792 — the answer to the question at index (0-based, over the run) with its body; every row `available` by default. */
        val lake = AtomicReference<(Int, JsonNode) -> LakeReply> { _, asked -> answerRows(asked) { "available" } }

        /** #792 — when set and answering non-null, the push's status and body (case 10: the receiver's own 409). */
        val pushReply = AtomicReference<((JsonNode) -> Pair<Int, String>?)?>(null)

        val server: HttpServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/api/v1/promotion/inventory") { exchange ->
                    gets.incrementAndGet()
                    log += "inventory"
                    stamp(Kind.INVENTORY, 0, exchange.requestURI.toString())
                    answeredAt.set(System.nanoTime())
                    val held = inventoryHold.get()
                    if (held == null) respond(exchange, document.get()) else halfThenHold(exchange, document.get(), held)
                }
                createContext("/api/v1/promotion/push") { exchange ->
                    val body = exchange.requestBody.use { String(it.readAllBytes(), StandardCharsets.UTF_8) }
                    pushes += body
                    log += "push"
                    val custom = pushReply.get()?.invoke(mapper.readTree(body))
                    if (custom != null) {
                        respond(exchange, custom.second, custom.first)
                    } else {
                        respond(exchange, handler.get()?.invoke(body) ?: reply(mapper.readTree(body)))
                    }
                }
                createContext("/api/v1/promotion/lake-table-states") { exchange ->
                    val body = exchange.requestBody.use { String(it.readAllBytes(), StandardCharsets.UTF_8) }
                    val index = questions.size
                    questions += body
                    val asked = mapper.readTree(body)
                    log += "question ${asked.path("rows").size()}"
                    val answer = lake.get()(index, asked)
                    val held = answer.hold
                    when {
                        held != null -> {
                            held.await(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
                            // The client gave up while the answer was held: its connection is gone, nothing to write.
                            runCatching { exchange.close() }
                        }

                        answer.close -> {
                            exchange.close()
                        }

                        else -> {
                            respond(exchange, answer.body, answer.status)
                        }
                    }
                }
                start()
            }

        fun answer(inventory: String) = document.set(inventory)

        /** #1167 case (c) — when set, the inventory answer's headers and half its body, the rest held on this latch. */
        val inventoryHold = AtomicReference<CountDownLatch?>(null)

        /** Headers (the declared length) and the first half of [body] flushed; the rest after [hold] opens, 30 s at most. */
        private fun halfThenHold(
            exchange: HttpExchange,
            body: String,
            hold: CountDownLatch,
        ) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(HTTP_OK, bytes.size.toLong())
            exchange.responseBody.write(bytes, 0, bytes.size / 2)
            exchange.responseBody.flush()
            hold.await(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
            // The client gave up while the rest was held: its connection may be gone.
            runCatching { exchange.responseBody.use { it.write(bytes, bytes.size / 2, bytes.size - bytes.size / 2) } }
        }

        private fun respond(
            exchange: HttpExchange,
            body: String,
            status: Int = HTTP_OK,
        ) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        /** Builds an envelope v1 `StepReceipt` node for [sent]. */
        fun buildReceiptNode(sent: JsonNode): com.fasterxml.jackson.databind.node.ObjectNode {
            val data = mapper.createObjectNode()
            data.put("envelope_version", 1)
            data.put("operation_id", sent.path("operation_id").asText())
            data.put("step_id", sent.path("step_id").asInt(1))
            data.put("plan_sha256", sent.path("plan_sha256").asText())
            data.put("payload_sha256", sent.path("payload_sha256").asText())
            data.put("workspace", sent.path("workspace").asText(WORKSPACE))
            data.put("family", sent.path("family").asText())
            data.put("format_version", sent.path("format_version").asInt(1))
            val visibility = if (sent.path("stage_required").asBoolean(false)) "staged" else "eligible"
            val objects = data.putArray("objects")
            var totalAdded = 0
            var totalStaged = 0
            val byId = LinkedHashMap<List<String>, MutableList<JsonNode>>()
            sent.path("entries").forEach { entry ->
                val key = entry.path("identity").map { it.asText() }
                byId.getOrPut(key) { ArrayList() }.add(entry)
            }
            byId.forEach { (idParts, entries) ->
                val row = objects.addObject()
                val idArr = row.putArray("identity")
                idParts.forEach { idArr.add(it) }
                row.put("object_created", true)
                val outcomes = row.putArray("outcomes")
                entries.forEach { e ->
                    outcomes
                        .addObject()
                        .put("version", e.path("version").asInt())
                        .put("body_hash", e.path("body_hash").asText())
                        .put("result", "added")
                        .put("visibility", visibility)
                    totalAdded++
                    if (visibility == "staged") totalStaged++
                }
                row.putObject("metadata")
            }
            data
                .putObject("counts")
                .put("objects", byId.size)
                .put("added", totalAdded)
                .put("unchanged", 0)
                .put("staged", totalStaged)
            val lw = data.putObject("lake_warnings")
            lw.put("compared", true)
            lw.put("total", 0)
            lw.putArray("rows")
            return data
        }

        /** The answer the sender's rule accepts for the envelope v1 step [sent]. */
        private fun reply(sent: JsonNode): String =
            """{"schema_version":1,"correlation_id":"stub","data":${mapper.writeValueAsString(buildReceiptNode(sent))}}"""
    }

    /** A seeded member: its id and email; the role is written at the seed. */
    class User(
        val id: String,
        val email: String,
    )

    companion object {
        private const val HTTP_OK = 200
        private const val HTTP_CREATED = 201
        private const val HTTP_FOUND = 302
        private const val WORKSPACE = "default"
        private const val SOURCE_ENV = "dev"
        private const val DATASOURCE = "promo_s523_ds"
        private const val DATA_SOURCE_BEAN = "dataSource"
        private const val TEMPLATE_BODY = "SELECT 1 AS n"
        private const val TEMPLATE_BODY_2 = "SELECT 2 AS n"
        private const val A13_TEMPLATE = "test/s523/a13/read.sql"
        private const val A13_PIPELINE = "test/s523/a13/pipe"
        private const val TEMPLATE_FILE = "/promotion-step/template-step.json"
        private const val PIPELINE_FILE = "/promotion-step/pipeline-step.json"

        /** A fixture, deliberately self-describing: the compare is over bytes and no scanner should take it for a secret. */
        private const val SERVER_KEY = "promotion-523-sender-key-not-a-real-secret"

        private const val ABSENT_PIPELINE = "pipeline.execution.not_found"
        private const val NOT_RELEASED = "pipeline.promotion.not_released"
        private const val NOT_NEWER = "pipeline.promotion.not_newer"
        private const val STEPS_UNSUPPORTED = "pipeline.promotion.steps_unsupported"
        private const val MISSING_DATASOURCES = "pipeline.promotion.missing_datasources"

        /** A9's unsupported dependency: the template [UnsupportedOne] answers UNSUPPORTED (r5 D19). */
        private const val UNSUPPORTED_TEMPLATE = "test/s523/unsupported/odd.sql"
        private const val TEMPLATE_FAMILY_BEAN = "templateDependencyFamily"
        private const val PLAN_READY_EVENT = "event=pipeline.promotion.plan_ready"
        private const val REFUSED_EVENT = "event=ui.promotion.refused"

        /** A hash no release has: the target's "other content" at T. */
        private val OTHER_HASH = "0".repeat(64)

        /** One more than the builder's default depth bound (`max-depth` 32) plus the root: a chain the walk cannot finish. */
        private const val DEPTH_CHAIN = 34

        /** One read per portable family (page and shape since #1348), and the staged rows. */
        private const val PROJECTION_STATEMENTS = 9
        private const val CANCEL_RUNS = 10
        private const val LATE_DEADLINE_SECONDS = 2L
        private const val ALLOWANCE_SECONDS = 5L
        private const val HOLD_BOUND_SECONDS = 30L
        private const val CLIENT_WAIT_SECONDS = 40L
        private const val LOG_CUT = 400
        private const val QUERY_CANCELED = "57014"
        private const val FLASH_KEY = "dp.promotion.run.flash"
        private const val TARGET_UNREACHABLE = "pipeline.promotion.target_unreachable"
        private const val PLAN_LIMIT = "pipeline.promotion.plan_limit_exceeded"
        private const val BLOCK_SEEN_SECONDS = 10L
        private const val PROBE_MILLIS = 20L

        /** r9 — the cancelled statement may end up to this long before the test's deadline mark (clock reads differ). */
        private const val MARK_TOLERANCE_MILLIS = 50L

        private val ARMS = listOf("templates", "parameter_sets", "pipelines", "visualizations", "dashboards")
        private val FAMILY_VERSION_TABLES =
            listOf(
                "template_versions",
                "parameter_set_versions",
                "pipeline_versions",
                "visualization_versions",
                "dashboard_versions",
                "published_endpoint_versions",
                "page_versions",
                "shape_versions",
            )

        /** Envelope v1: an API entry payload's members, in the order the codec writes them (pins sit on StepEntry). */
        private val API_PAYLOAD_MEMBERS =
            listOf("path", "method", "version", "body_hash", "pipeline", "pipeline_version", "timeout_seconds", "description")
        private const val API_LEVEL = 2
        private const val ENDPOINT_NOT_FOUND = "endpoint.not_found"

        /** One API candidate's uniform selection checkbox on the promotion page. */
        private val ENDPOINT_CHECKBOX = Regex("""<input type="checkbox" name="selection" value="api_endpoint\|([^"]*)"""")
        private const val PIN_NAME_UNKNOWN = "pipeline.promotion.pin_name_unknown"
        private const val ENDPOINT_DEPENDENCY_NOT_RELEASED = "endpoint.release.dependency_not_released"

        /** The two numbers of a created API (never emitted in envelope v1 receipts). */
        private val KEY_NUMBERS = setOf("callable_keys", "bound_nodes")

        /** Envelope v1: the members a pipeline entry payload carries beyond its stored body (pins sit on StepEntry). */
        private val PIPELINE_PAYLOAD_MEMBERS = setOf("id", "version", "body_hash", "released_at", "caller_output")

        /** `StatementCeiling`'s two bookkeeping texts, exactly. */
        private val BOOKKEEPING = setOf("SELECT current_setting('statement_timeout')", "SELECT set_config('statement_timeout', ?, true)")

        private val TABLE = Regex("""\b(?:FROM|JOIN)\s+([a-z_]+)""", RegexOption.IGNORE_CASE)
        private val CODE = Regex("""<code>([a-z0-9_.]+)</code>""")
        private val OFFENDER = Regex("""<li>([^<]*)</li>""")

        private val mapper = ObjectMapper()
        private val client: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
        private val counter = AtomicLong()
        private val events = CopyOnWriteArrayList<Event>()
        private val recorder = Recorder()
        private val capture = Capture()
        private val stub by lazy { Stub() }

        private val JWT_SECRET: String = E2eSession.newSecret()
        private val OWNER = User(UUID.randomUUID().toString(), "owner@sender523.test")
        private val ADMIN = User(UUID.randomUUID().toString(), "admin@sender523.test")
        private val PROMOTER = User(UUID.randomUUID().toString(), "promoter@sender523.test")

        private val database = SharedE2e.scratchDatabase("promo523_sender")
        private val jdbc = LakeReferenceIndexE2eTest.ScratchJdbc(database.jdbcUrl, database.username, database.password)

        private var planned: Planning? = null
        private var a13Fixture: String? = null
        private var source: ConfigurableApplicationContext? = null
        private var late: ConfigurableApplicationContext? = null
        private var portSource = 0
        private var portLate = 0

        /** #792 — case 14's boot with the 2 s client, made on first use. */
        private var short: ConfigurableApplicationContext? = null
        private var portShort = -1

        /** #1167 case (b) — the boot whose answer ceiling is 1 MiB, made on first use. */
        private var bounded: ConfigurableApplicationContext? = null
        private var portBounded = -1
        private var lakeDatasourceReady = false
        private var largeFixture: LargePlan? = null

        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_CONFLICT = 409
        private const val HTTP_SERVER_ERROR = 500
        private const val LAKE_DS = "promo792_lake"
        private const val LAKE_UNAVAILABLE = "pipeline.promotion.lake_table_unavailable"
        private const val LAKE_NO_ROWS = """{"schema_version":1,"correlation_id":"stub","data":{"rows":[]}}"""

        /** Case 12: 500 names under the child's step and the 501st under the parent's. */
        private const val LARGE_NAMES = 501
        private const val CLIENT_CLASS = "co.datapipelines.web.pipelines.PromotionTargetClient"

        /** `PromotionTargetClient`'s constructor: [ShortWait] finds it by this count, so a new parameter must change it. */
        private const val CLIENT_PARAMETERS = 7
        private const val CONNECT_WAIT_SECONDS = 10L
        private const val SHORT_WAIT_SECONDS = 2L

        /** #1168 case (b): the boot's ceiling, and the padding that passes it (far under the default 16 MiB). */
        private const val ONE_MIB = 1_048_576
        private const val TWO_MIB = 2 * ONE_MIB

        /** #1169 case (c): the press returns within this many seconds (it is refused at the 2 s client's instant). */
        private const val PRESS_BOUND_SECONDS = 9L

        /** #792 — how the stub answers one question: a status and body, a closed connection, or an answer held on a latch. */
        class LakeReply(
            val status: Int = HTTP_OK,
            val body: String = "",
            val close: Boolean = false,
            val hold: CountDownLatch? = null,
        )

        /**
         * #792 — one answer row per row of [asked] and then of [extra], each with its `written` three members and the
         * state [state] gives its `written`; `available` and `absent` rows carry a `resolved` (the written schema, or `lk`,
         * and the table).
         */
        fun answerRows(
            asked: JsonNode,
            extra: JsonNode? = null,
            state: (JsonNode) -> String,
        ): LakeReply {
            val rows = mapper.createArrayNode()
            (asked.path("rows").toList() + extra?.path("rows")?.toList().orEmpty()).forEach { row ->
                val written = row.path("written")
                val out = rows.addObject()
                out.put("datasource", row.path("datasource").asText())
                val echoed = out.putObject("written")
                listOf("catalog", "schema").forEach { member ->
                    if (written.path(member).isTextual) echoed.put(member, written.path(member).asText()) else echoed.putNull(member)
                }
                echoed.put("table", written.path("table").asText())
                val word = state(written)
                out.put("state", word)
                if (word == "available" || word == "absent") {
                    val resolved = out.putObject("resolved")
                    resolved.putArray("namespace").add(if (written.path("schema").isTextual) written.path("schema").asText() else "lk")
                    resolved.put("table", written.path("table").asText())
                }
            }
            return LakeReply(body = """{"schema_version":1,"correlation_id":"stub","data":{"rows":${mapper.writeValueAsString(rows)}}}""")
        }

        /**
         * #792 case 14 — rebuilds the `PromotionTargetClient` bean with a 2 s wait for an answer, on the mould of
         * `PromotionTreeWalkE2eTest`'s private `ShortWait` (test code only; ONE bean replaced, owned and closed by its
         * context). It finds the client's constructor by its parameter COUNT ([CLIENT_PARAMETERS]): a later lane that adds
         * a parameter to the client must change it here too.
         *
         * #1169 (R5) — the client owns a deadline timer, and a context closes the instance its factory CREATED, not this
         * replacement: [built] keeps every client this builds and `@AfterAll` closes them after the contexts.
         */
        private object ShortWait : BeanPostProcessor {
            val built = CopyOnWriteArrayList<AutoCloseable>()

            override fun postProcessAfterInitialization(
                bean: Any,
                beanName: String,
            ): Any {
                if (bean.javaClass.name != CLIENT_CLASS) return bean

                fun field(name: String): Any? =
                    bean.javaClass
                        .getDeclaredField(name)
                        .apply { isAccessible = true }
                        .get(bean)
                val clock: () -> Long = System::nanoTime
                return bean.javaClass.constructors
                    .single { it.parameterCount == CLIENT_PARAMETERS }
                    .newInstance(
                        field("promotionProperties"),
                        null,
                        field("meterRegistry"),
                        clock,
                        Duration.ofSeconds(CONNECT_WAIT_SECONDS),
                        Duration.ofSeconds(SHORT_WAIT_SECONDS),
                        field("maxResponseBytes"),
                    ).also { built += it as AutoCloseable }
            }
        }

        fun stamp(
            kind: Kind,
            connection: Int,
            text: String,
        ): Event = Event(counter.incrementAndGet(), kind, Thread.currentThread().threadId(), connection, text).also(events::add)

        @Suppress("UNCHECKED_CAST")
        private fun <T> proxy(
            target: Any,
            type: Class<T>,
            vararg more: Class<*>,
            handler: (Method, Array<out Any?>?) -> Any?,
        ): T =
            Proxy.newProxyInstance(PromotionSenderIntegrationTest::class.java.classLoader, arrayOf(type, *more)) { _, method, args ->
                if (method.declaringClass == Any::class.java) call(target, method, args) else handler(method, args)
            } as T

        /** The wrapped call, its own exception unchanged (a cancelled statement stays the driver's `SQLException`). */
        private fun call(
            target: Any,
            method: Method,
            args: Array<out Any?>?,
        ): Any? =
            try {
                method.invoke(target, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }

        /**
         * r5 D19 — the ONE wrapped release provider: the template family descriptor's `provider` replaced, before any bean
         * uses it, by a proxy whose `resolveMany` answers the request for [UNSUPPORTED_TEMPLATE] with `Outcome.Unsupported`
         * and every other request with the provider's own answer; every other call is the provider's. Reflection: this
         * module does not compile against the dependency contract (and its `FamilyKey` is a value class, so the
         * descriptor's constructor is not callable by its plain signature).
         */
        private object UnsupportedOne : BeanPostProcessor {
            /** Answers UNSUPPORTED only while armed: the case arms it around its press (the template's own release walks too). */
            @Volatile var armed: Boolean = false

            override fun postProcessAfterInitialization(
                bean: Any,
                beanName: String,
            ): Any {
                if (beanName != TEMPLATE_FAMILY_BEAN) return bean

                fun read(
                    target: Any,
                    getter: String,
                ): Any = target.javaClass.getMethod(getter).invoke(target)
                val field = bean.javaClass.getDeclaredField("provider").apply { isAccessible = true }
                val provider = checkNotNull(field.get(bean))
                val loader = bean.javaClass.classLoader
                val unsupported =
                    Class
                        .forName(
                            "co.datapipelines.dependencies.Outcome\$Unsupported",
                            true,
                            loader,
                        ).getField("INSTANCE")
                        .get(null)
                val wrapped =
                    Proxy.newProxyInstance(loader, interfacesOf(provider.javaClass)) { _, method, args ->
                        val answer = call(provider, method, args)
                        if (method.name != "resolveMany") {
                            answer
                        } else {
                            (answer as Map<*, *>).mapValues { (request, outcome) ->
                                val key = read(read(checkNotNull(request), "getAddress"), "getLookupKey")
                                if (armed && key == UNSUPPORTED_TEMPLATE) unsupported else outcome
                            }
                        }
                    }
                field.set(bean, wrapped)
                return bean
            }

            private fun interfacesOf(type: Class<*>): Array<Class<*>> =
                generateSequence(type) { it.superclass }
                    .flatMap { it.interfaces.asSequence() }
                    .distinct()
                    .toList()
                    .toTypedArray()
        }

        @BeforeAll
        @JvmStatic
        fun boot() {
            source = start(planDeadlineSeconds = null)
            portSource = portOf(source)
            // The second boot of A13 case 3's run 2: the same database, `plan-deadline-seconds` 2.
            late = start(planDeadlineSeconds = LATE_DEADLINE_SECONDS)
            portLate = portOf(late)
            seedMembers()
            registerDatasource()
        }

        @AfterAll
        @JvmStatic
        fun close() {
            short?.close()
            bounded?.close()
            late?.close()
            source?.close()
            ShortWait.built.forEach { it.close() }
            runCatching { stub.server.stop(0) }
        }

        /**
         * One boot with the recorder and the capture installed by an initializer, before any bean exists. The reader's
         * statement limit is 20 s (A13: in run 2 nothing but the PRESS deadline may end B inside the allowance).
         */
        private fun start(
            planDeadlineSeconds: Long?,
            extra: List<BeanPostProcessor> = emptyList(),
            /** #1167 case (b) — boot arguments of one boot, after the shared ones; none by default. */
            boot: List<String> = emptyList(),
        ): ConfigurableApplicationContext {
            val args =
                listOfNotNull(
                    "--server.port=0",
                    "--management.server.port=0",
                    "--spring.datasource.url=${database.jdbcUrl}",
                    "--spring.datasource.username=${database.username}",
                    "--spring.datasource.password=${database.password}",
                    "--datapipelines.redis.password=",
                    "--datapipelines.redis.host=${SharedE2e.redis.host}",
                    "--datapipelines.redis.port=${SharedE2e.redisPort}",
                    "--datapipelines.jwt.secret=$JWT_SECRET",
                    "--datapipelines.db.encryption-key=${E2eSession.newSecret()}",
                    "--datapipelines.auth.local.enabled=true",
                    "--datapipelines.auth.base-url=http://localhost:8080",
                    "--datapipelines.env=$SOURCE_ENV",
                    "--datapipelines.posture=development",
                    "--datapipelines.deployment.authoring-enabled=true",
                    "--datapipelines.deployment.promotion.target.base-url=http://127.0.0.1:${stub.server.address.port}",
                    "--datapipelines.deployment.promotion.target.server-key=$SERVER_KEY",
                    "--datapipelines.release.dependencies.statement-timeout-seconds=20",
                    planDeadlineSeconds?.let { "--datapipelines.deployment.promotion.plan-deadline-seconds=$it" },
                ).plus(boot).toTypedArray()
            return SpringApplicationBuilder(DatapipelinesApplication::class.java)
                .initializers(
                    ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                        context.beanFactory.addBeanPostProcessor(recorder)
                        context.beanFactory.addBeanPostProcessor(UnsupportedOne)
                        extra.forEach(context.beanFactory::addBeanPostProcessor)
                        if (!capture.isStarted) capture.start()
                        LOGGERS.forEach { (LoggerFactory.getLogger(it) as Logger).addAppender(capture) }
                    },
                ).run(*args)
        }

        private val LOGGERS = listOf("co.datapipelines.web.pipelines.PromotionService", "co.datapipelines.web.ui.PromotionUiController")

        private fun portOf(context: ConfigurableApplicationContext?): Int =
            checkNotNull(context?.environment?.getProperty("local.server.port")).toInt()

        /** The three members: the fixture's owner (a super admin who authors), a workspace administrator and a promoter. */
        private fun seedMembers() {
            listOf(Triple(OWNER, "workspace_admin", true), Triple(ADMIN, "workspace_admin", false), Triple(PROMOTER, "promoter", false))
                .forEach { (user, role, superAdmin) ->
                    jdbc.execute(
                        SharedE2e.withHumanDirectory(
                            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                                "('${user.id}', '${user.email}', '$role', 'test', '${user.email}', TRUE, $superAdmin)",
                        ),
                    )
                    jdbc.execute(
                        "INSERT INTO workspace_members (workspace_id, user_id, role) " +
                            "SELECT id, '${user.id}', '$role' FROM workspaces WHERE name = '$WORKSPACE'",
                    )
                }
        }

        /** [DATASOURCE] on the source, through the real route: an H2 database in this JVM's memory. */
        private fun registerDatasource() {
            given()
                .port(portSource)
                .contentType(ContentType.JSON)
                .asSession(E2eSession.jwt(JWT_SECRET, OWNER.id, OWNER.email, workspace = WORKSPACE))
                .body(
                    """
                    {"name": "$DATASOURCE", "display_name": "Sender 523", "dialect": "H2",
                     "jdbc_url": "jdbc:h2:mem:promo523_sender;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
                     "username": "sa", "password": "sa"}
                    """.trimIndent(),
                ).`when`()
                .post("/api/v1/datasources")
                .then()
                .statusCode(HTTP_CREATED)
        }
    }

    /*
     * FROZEN — level 2, pair (c) of §A: copies of the BASE's (`c46bd9563`) `PromotionWire.Batch` and `PromotionWire.Applied`
     * with every type they hold, their annotations included, renamed with the `FrozenBase` prefix. They are what a level-1
     * receiver reads and writes; they are never edited to follow the live types (a copy that stops binding is the finding).
     * The web module's test sources are not visible here, so the copies live in this module; the receiver's group case
     * (`PromotionApiStepReceiveIntegrationTest`) reads its answer with [FrozenBaseApplied] too.
     */

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenBaseBatch(
        @field:JsonProperty("source_env") @get:JsonProperty("source_env") @param:JsonProperty("source_env")
        val sourceEnv: String,
        @field:JsonProperty("key_fingerprint") @get:JsonProperty("key_fingerprint") @param:JsonProperty("key_fingerprint")
        val keyFingerprint: String,
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
        val templates: List<JsonNode> = emptyList(),
        @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
        val pipelines: List<JsonNode> = emptyList(),
        @field:JsonProperty("endpoints") @get:JsonProperty("endpoints") @param:JsonProperty("endpoints")
        val endpoints: List<FrozenBaseEndpointEntry> = emptyList(),
        @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
        val parameterSets: List<JsonNode> = emptyList(),
        @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
        val visualizations: List<JsonNode> = emptyList(),
        @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
        val dashboards: List<JsonNode> = emptyList(),
        @field:JsonProperty("lake_references") @get:JsonProperty("lake_references") @param:JsonProperty("lake_references")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val lakeReferences: List<FrozenBaseLakeReference>? = null,
        @field:JsonProperty("run_id") @get:JsonProperty("run_id") @param:JsonProperty("run_id")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val runId: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenBaseLakeReference(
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
        val written: FrozenBaseLakeWrittenName,
        @field:JsonProperty("resolved") @get:JsonProperty("resolved") @param:JsonProperty("resolved")
        val resolved: FrozenBaseLakeIdentity,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenBaseLakeWrittenName(
        @field:JsonProperty("catalog") @get:JsonProperty("catalog") @param:JsonProperty("catalog")
        val catalog: String? = null,
        @field:JsonProperty("schema") @get:JsonProperty("schema") @param:JsonProperty("schema")
        val schema: String? = null,
        @field:JsonProperty("table") @get:JsonProperty("table") @param:JsonProperty("table")
        val table: String,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenBaseLakeIdentity(
        @field:JsonProperty("namespace")
        @get:JsonProperty("namespace")
        @param:JsonProperty("namespace")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        val namespace: List<String>,
        @field:JsonProperty("table") @get:JsonProperty("table") @param:JsonProperty("table")
        val table: String,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenBaseLakeWarnings(
        @field:JsonProperty("compared") @get:JsonProperty("compared") @param:JsonProperty("compared")
        val compared: Boolean,
        @field:JsonProperty("total") @get:JsonProperty("total") @param:JsonProperty("total")
        val total: Int = 0,
        @field:JsonProperty("rows") @get:JsonProperty("rows") @param:JsonProperty("rows")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        val rows: List<FrozenBaseLakeWarning> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenBaseLakeWarning(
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
        val written: FrozenBaseLakeWrittenName,
        @field:JsonProperty("sender") @get:JsonProperty("sender") @param:JsonProperty("sender")
        val sender: FrozenBaseLakeIdentity,
        @field:JsonProperty("target") @get:JsonProperty("target") @param:JsonProperty("target")
        val target: FrozenBaseLakeIdentity,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenBaseEndpointEntry(
        @field:JsonProperty("path") @get:JsonProperty("path") @param:JsonProperty("path")
        val path: String,
        @field:JsonProperty("pipeline") @get:JsonProperty("pipeline") @param:JsonProperty("pipeline")
        val pipeline: String,
        @field:JsonProperty("timeout_seconds") @get:JsonProperty("timeout_seconds") @param:JsonProperty("timeout_seconds")
        val timeoutSeconds: Int? = null,
        @field:JsonProperty("description") @get:JsonProperty("description") @param:JsonProperty("description")
        val description: String = "",
        @field:JsonProperty("method") @get:JsonProperty("method") @param:JsonProperty("method")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val method: String? = null,
        @field:JsonProperty("pipeline_version") @get:JsonProperty("pipeline_version") @param:JsonProperty("pipeline_version")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val pipelineVersion: Int? = null,
        @field:JsonProperty("pipeline_body_hash")
        @get:JsonProperty("pipeline_body_hash")
        @param:JsonProperty("pipeline_body_hash")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val pipelineBodyHash: String? = null,
        @field:JsonProperty("request_body") @get:JsonProperty("request_body") @param:JsonProperty("request_body")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val requestBody: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenBaseApplied(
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
        @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
        val visualizations: Int = 0,
        @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
        val dashboards: Int = 0,
        @field:JsonProperty("lake_warnings") @get:JsonProperty("lake_warnings") @param:JsonProperty("lake_warnings")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val lakeWarnings: FrozenBaseLakeWarnings? = null,
        @field:JsonProperty("objects") @get:JsonProperty("objects") @param:JsonProperty("objects")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val objects: List<FrozenBaseAppliedObject>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenBaseAppliedObject(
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
        val outcomes: List<FrozenBaseAppliedOutcome>,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenBaseAppliedOutcome(
        @field:JsonProperty("version") @get:JsonProperty("version") @param:JsonProperty("version")
        val version: Int,
        @field:JsonProperty("outcome") @get:JsonProperty("outcome") @param:JsonProperty("outcome")
        val outcome: String,
    )

    /**
     * The predecessor at the push, for pair (c): [bind] reads a body with the base's `Batch` through the product's own strict
     * binder (`StrictRequestBodies.bind`, reached by reflection: this module may name only `app`); [applied] builds the
     * base's answer from what was received and nothing typed; [write] writes it as a level-1 receiver does; [readApplied]
     * reads an answer's bytes as a level-1 sender does.
     */
    object FrozenBase {
        private const val BINDER = "co.datapipelines.web.requestlimits.StrictRequestBodies"
        private val mapper = jacksonObjectMapper()

        /** The base's arm of each family, in the wire's order, with the family word an `objects` row carries. */
        private val ARMS =
            listOf<Pair<String, (FrozenBaseBatch) -> List<JsonNode>>>(
                "template" to { it.templates },
                "parameter_set" to { it.parameterSets },
                "pipeline" to { it.pipelines },
                "visualization" to { it.visualizations },
                "dashboard" to { it.dashboards },
            )

        fun bind(body: JsonNode): FrozenBaseBatch {
            val binder = Class.forName(BINDER)
            val instance = binder.getField("INSTANCE").get(null)
            return try {
                binder.getMethod("bind", JsonNode::class.java, Class::class.java).invoke(instance, body, FrozenBaseBatch::class.java)
                    as FrozenBaseBatch
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        /**
         * The base's answer to [batch]: the received `workspace` and `source_env`; the count of each arm; `lake_warnings` in
         * its compared, nothing-differs form; ONE `objects` row of the arm that holds entries — its entries' one `id`,
         * `object_created` true, `serving_version` the last entry's `version`, one `added` outcome per entry in the order
         * received.
         */
        fun applied(batch: FrozenBaseBatch): FrozenBaseApplied {
            val (family, entries) = ARMS.map { (family, arm) -> family to arm(batch) }.single { it.second.isNotEmpty() }
            return FrozenBaseApplied(
                workspace = batch.workspace,
                sourceEnv = batch.sourceEnv,
                templates = batch.templates.size,
                pipelines = batch.pipelines.size,
                endpoints = batch.endpoints.size,
                parameterSets = batch.parameterSets.size,
                visualizations = batch.visualizations.size,
                dashboards = batch.dashboards.size,
                lakeWarnings = FrozenBaseLakeWarnings(compared = true, total = 0, rows = emptyList()),
                objects =
                    listOf(
                        FrozenBaseAppliedObject(
                            family = family,
                            id = entries.map { it.path("id").asText() }.distinct().single(),
                            objectCreated = true,
                            servingVersion = entries.last().path("version").asInt(),
                            outcomes = entries.map { FrozenBaseAppliedOutcome(it.path("version").asInt(), "added") },
                        ),
                    ),
            )
        }

        /** [applied] as a level-1 receiver's answer document. */
        fun write(applied: FrozenBaseApplied): String =
            """{"schema_version":1,"correlation_id":"frozen-base","data":${mapper.writeValueAsString(applied)}}"""

        /** An answer document's `data`, read with the base's `Applied`. */
        fun readApplied(document: String): FrozenBaseApplied =
            mapper.treeToValue(mapper.readTree(document).path("data"), FrozenBaseApplied::class.java)
    }
}
