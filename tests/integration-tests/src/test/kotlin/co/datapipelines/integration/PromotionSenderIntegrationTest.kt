package co.datapipelines.integration

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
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
        val templateEntries = steps.flatMap { it.path("templates").toList() }
        val pipelineEntries = steps.flatMap { it.path("pipelines").toList() }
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
        val expected = storedNames + PIPELINE_SERVER_MEMBERS
        println(
            "event=frozen.entries steps=${steps.size} template=${templateEntries.map(::names)} pipeline=${pipelineEntries.map(::names)}",
        )
        assertSoftly {
            withClue("the press completed: ${press.block}") { press.block shouldContain "data-state=\"completed\"" }
            withClue("two recorded steps, the template's then the pipeline's") {
                steps.map { step -> ARMS.filter { step.path(it).size() > 0 } } shouldBe listOf(listOf("templates"), listOf("pipelines"))
            }
            names(templateEntries.single()) shouldBe names(literalEntries(TEMPLATE_FILE, "templates").single())
            names(pipelineEntries.single()) shouldBe expected
            literalEntries(PIPELINE_FILE, "pipelines").forEach { names(it) shouldBe names(pipelineEntries.single()) }
            withClue("released_at is the stored row's instant") {
                java.time.Instant.parse(pipelineEntries.single().path("released_at").asText()) shouldBe
                    java.time.Instant.parse(stored.getValue("released_at"))
            }
            withClue("caller_output is the stored row's JSON value") {
                pipelineEntries.single().path("caller_output") shouldBe mapper.readTree(stored.getValue("caller"))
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
        stub.answer(inventory(rows = listOf(row("pipeline", pipeline)), level = API_LEVEL))
        val pushesBefore = stub.pushes.size
        val press = press(ADMIN, listOf("endpoint" to path))
        val bodies = stub.pushes.drop(pushesBefore)
        val step = mapper.readTree(bodies.single())
        val entry = step.path("endpoints").single()
        println("event=api.bytes members=${entry.fieldNames().asSequence().toList()}")
        assertSoftly {
            withClue("the press completed: ${press.block}") { press.block shouldContain "data-state=\"completed\"" }
            withClue("one inventory GET, one push") {
                press.gets shouldBe 1
                press.pushes shouldBe 1
            }
            withClue("every other arm is written and empty") { ARMS.map { step.path(it).size() } shouldBe ARMS.map { 0 } }
            entry.fieldNames().asSequence().toList() shouldBe API_ENTRY_MEMBERS
            entry.path("path").asText() shouldBe path
            entry.path("method").asText() shouldBe "GET"
            entry.path("version").asInt() shouldBe 1
            withClue("the stored hash travels") { entry.path("body_hash").asText() shouldBe storedApiHash(path, "GET", 1) }
            withClue("the one pins row names the pipeline release") {
                val pin = entry.path("pins").single()
                listOf(pin.path("family").asText(), pin.path("key").asText(), pin.path("version").asInt()) shouldBe
                    listOf("pipeline", pipeline, 1)
            }
            withClue("the floor: the bytes hold the run id and the path") {
                bodies.single() shouldContain "\"run_id\""
                bodies.single() shouldContain path
            }
            bodies.single() shouldNotContain "\"bindings\""
            bodies.single() shouldNotContain "\"grants\""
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
        val entries = stub.pushes.drop(pushesBefore).flatMap { mapper.readTree(it).path("endpoints").toList() }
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
            withClue("the pipeline's step only") { steps.map { step -> step.path("pipelines").size() } shouldBe listOf(1) }
            withClue("no API entry in any step") { steps.sumOf { it.path("endpoints").size() } shouldBe 0 }
        }
    }

    /** R4.1: an API ticked toward a level-1 target is refused before anything is sent, `required` 2 and `reported` 1. */
    @Test
    @Order(33)
    fun `level 2 - R4_1 - an API ticked toward a level-1 target - steps_unsupported, required 2, reported 1, nothing sent`() {
        val pipeline = releasedCalculator("test/s879/r41/pipe")
        val path = "/s879/v1/r41"
        publishApi(path, "GET", pipeline, 1)
        stub.answer(inventory(rows = listOf(row("pipeline", pipeline))))
        val press = refusedBefore(ADMIN, "endpoint" to path, state = "level-1 target")
        assertSoftly {
            codeOf(press.block) shouldBe STEPS_UNSUPPORTED
            press.heldDetails?.get("required") shouldBe API_LEVEL
            press.heldDetails?.get("reported") shouldBe 1
        }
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
        stub.answer(inventory(rows = listOf(row("pipeline", pipeline)), level = API_LEVEL))
        val press = refusedBefore(ADMIN, "endpoint" to legacy, state = "legacy route")
        codeOf(press.block) shouldBe ENDPOINT_NOT_FOUND
    }

    /** Publishes [path] / [method] over [pipeline] at [version] on the source and releases it; the API's entity id. */
    private fun publishApi(
        path: String,
        method: String,
        pipeline: String,
        version: Int,
    ): String {
        val id =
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
        releaseApi(id, versionHash(id, 1))
        return id
    }

    /** A draft of the API [id] with another [description], saved and released: the API's next version. */
    private fun releaseApiDraft(
        id: String,
        pipeline: String,
        version: Int,
        description: String,
    ) {
        val current =
            given()
                .port(portSource)
                .asSession(ownerSession())
                .get("/api/v1/endpoints/$id/versions")
                .jsonPath()
                .getString("data.find { it.is_current }.body_hash")
        val saved =
            given()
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
        releaseApi(id, saved)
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
        val gets: Int,
        val pushes: Int,
        val sentAt: Long,
        val returnedAt: Long,
        /** When the stub answered the press's inventory GET: the press's deadline opens right after it. */
        val inventoryAt: Long,
        /** r9 — the refusal the session HELD for the redirect (code, details), read before the redirect took it; null for a run. */
        val heldCode: String? = null,
        val heldDetails: Map<*, *>? = null,
    )

    /**
     * POSTs the form as [user], then reads the stub's counters (before the redirect's GET, which may read an inventory
     * of its own), then follows the redirect in the same session and cuts the result block. The client never follows
     * a redirect by itself and waits [CLIENT_WAIT_SECONDS]; [release] runs [HOLD_BOUND_SECONDS] after the send at the
     * latest, or as soon as the POST returned.
     */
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
        val body = form.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, StandardCharsets.UTF_8) }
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
        withClue("the press answers a redirect: ${response.body()}") { response.statusCode() shouldBe HTTP_FOUND }
        val location = response.headers().firstValue("Location").orElse("")
        val servlet = response.headers().allValues("Set-Cookie").map { it.substringBefore(';') }
        val held = heldRefusal(checkNotNull(if (port == portLate) late else source), servlet)
        val html = page(port, jwt, location, servlet)
        val marker = html.indexOf("data-promotion-result")
        withClue("the press's own session reads the result block ($location)") { marker shouldNotBe -1 }
        val start = html.lastIndexOf("<section", marker)
        val block = html.substring(start, html.indexOf("</section>", start) + "</section>".length)
        return Press(location, block, pressGets, pressPushes, sentAt, returnedAt, inventoryAt, held?.first, held?.second)
    }

    /**
     * r9 — the refusal `PromotionRunFlash` held in the servlet session named by [cookies] (Tomcat's in-memory session),
     * read by reflection before the redirect's page load takes it (`PromotionTreeWalkE2eTest.heldTree`'s way): its code
     * and its `details`, which the page does not render. Null when the session holds a run or nothing.
     */
    private fun heldRefusal(
        context: ConfigurableApplicationContext,
        cookies: List<String>,
    ): Pair<String, Map<*, *>>? {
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
        val content = entry.javaClass.getMethod("getContent").invoke(entry)
        val details = runCatching { content.javaClass.getMethod("getDetails").invoke(content) as Map<*, *> }.getOrNull() ?: return null
        return content.javaClass.getMethod("getCode").invoke(content) as String to details
    }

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

    /** Draft 2 of the released pipeline [id] named [name], through the route: the created body with another description. */
    private fun updatePipelineDraft(
        id: String,
        name: String,
    ) {
        val hash = pipelineDocument(id).path("body_hash").asText()
        val tree = pipelineBody(name, calculatorNodes()) + ("description" to "Sender fixture, draft 2")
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
    ): Map<String, Any?> =
        mapOf(
            "id" to "read",
            "description" to "sender fixture read",
            "type" to "DQL",
            "source" to DATASOURCE,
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
    ): String =
        PromotionStubInventory.document(
            workspace = WORKSPACE,
            olderLists = "\"pipelines\":[],\"templates\":[],\"datasources\":${mapper.writeValueAsString(datasources)}",
            rows = rows,
            authoringEnabled = authoring,
            promotionSteps = level,
            endpoints = endpoints,
        )

    /** r9 §A — step-capable inventories the client must refuse: the older lists, a level, and incomplete stored releases. */
    private val incompleteInventories: List<Pair<String, String>> =
        listOf(
            "level 1, no stored_releases" to stepCapable(1, ""),
            "level 2, a null family list" to
                stepCapable(
                    2,
                    ""","stored_releases":{"templates":[],"parameter_sets":[],"pipelines":null,"visualizations":[],""" +
                        """"dashboards":[]}""",
                ),
        )

    private fun stepCapable(
        level: Int,
        storedReleases: String,
    ): String =
        """{"schema_version":1,"correlation_id":"stub","data":{"deployment":"r9","authoring_enabled":false,""" +
            """"workspace":"$WORKSPACE","pipelines":[],"templates":[],"datasources":["$DATASOURCE"],"promotion_steps":$level""" +
            """$storedReleases}}"""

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

        val server: HttpServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/api/v1/promotion/inventory") { exchange ->
                    gets.incrementAndGet()
                    stamp(Kind.INVENTORY, 0, exchange.requestURI.toString())
                    answeredAt.set(System.nanoTime())
                    respond(exchange, document.get())
                }
                createContext("/api/v1/promotion/push") { exchange ->
                    val body = exchange.requestBody.use { String(it.readAllBytes(), StandardCharsets.UTF_8) }
                    pushes += body
                    respond(exchange, reply(mapper.readTree(body)))
                }
                start()
            }

        fun answer(inventory: String) = document.set(inventory)

        private fun respond(
            exchange: HttpExchange,
            body: String,
        ) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(HTTP_OK, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        /** The answer the sender's rule accepts for the step [sent]: its counts, one `added` row per entry, nothing served. */
        private fun reply(sent: JsonNode): String {
            val data = mapper.createObjectNode()
            data.put("workspace", WORKSPACE)
            data.put("source_env", SOURCE_ENV)
            ARMS.forEach { arm -> data.put(arm, sent.path(arm).size()) }
            val apis = sent.path("endpoints")
            data.put("endpoints", apis.size())
            val objects = data.putArray("objects")
            ARMS.zip(FAMILY_WORDS).forEach { (arm, family) ->
                sent.path(arm).groupBy { it.path("id").asText() }.forEach { (id, entries) ->
                    val row = objects.addObject()
                    row.put("family", family)
                    row.put("id", id)
                    row.put("object_created", true)
                    row.putNull("serving_version")
                    val outcomes = row.putArray("outcomes")
                    entries.forEach { outcomes.addObject().put("version", it.path("version").asInt()).put("outcome", "added") }
                }
            }
            // level 2: an API step's one object is named by its route key (the bare path of a GET, `METHOD path`
            // otherwise); a created route's answer carries the two numbers, here the stub's own zeros.
            if (apis.size() > 0) {
                val first = apis[0]
                val method = first.path("method").asText()
                val key = if (method == "GET") first.path("path").asText() else "$method ${first.path("path").asText()}"
                val row = objects.addObject()
                row.put("family", "api_endpoint")
                row.put("id", key)
                row.put("object_created", true)
                row.putNull("serving_version")
                val outcomes = row.putArray("outcomes")
                apis.forEach { outcomes.addObject().put("version", it.path("version").asInt()).put("outcome", "added") }
                data.put("callable_keys", 0)
                data.put("bound_nodes", 0)
            }
            return """{"schema_version":1,"correlation_id":"stub","data":${mapper.writeValueAsString(data)}}"""
        }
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
        private const val PROJECTION_STATEMENTS = 6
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
        private val FAMILY_WORDS = listOf("template", "parameter_set", "pipeline", "visualization", "dashboard")
        private val FAMILY_VERSION_TABLES =
            listOf(
                "template_versions",
                "parameter_set_versions",
                "pipeline_versions",
                "visualization_versions",
                "dashboard_versions",
                "published_endpoint_versions",
            )

        /** §A: an API entry's members, in the order the sender writes them, `pins` appended. */
        private val API_ENTRY_MEMBERS =
            listOf("path", "method", "version", "body_hash", "pipeline", "pipeline_version", "timeout_seconds", "description", "pins")
        private const val API_LEVEL = 2
        private const val ENDPOINT_NOT_FOUND = "endpoint.not_found"

        /** §A: the members a pipeline entry carries beyond its stored body. */
        private val PIPELINE_SERVER_MEMBERS = setOf("id", "version", "body_hash", "released_at", "caller_output", "pins")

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
            late?.close()
            source?.close()
            runCatching { stub.server.stop(0) }
        }

        /**
         * One boot with the recorder and the capture installed by an initializer, before any bean exists. The reader's
         * statement limit is 20 s (A13: in run 2 nothing but the PRESS deadline may end B inside the allowance).
         */
        private fun start(planDeadlineSeconds: Long?): ConfigurableApplicationContext {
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
                ).toTypedArray()
            return SpringApplicationBuilder(DatapipelinesApplication::class.java)
                .initializers(
                    ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                        context.beanFactory.addBeanPostProcessor(recorder)
                        context.beanFactory.addBeanPostProcessor(UnsupportedOne)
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
                        "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                            "('${user.id}', '${user.email}', '$role', 'test', '${user.email}', TRUE, $superAdmin)",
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
}
