package co.datapipelines.pages

import co.datapipelines.pages.PagesFixtures.DIRECTORY
import co.datapipelines.pages.PagesFixtures.bytes
import co.datapipelines.pages.PagesFixtures.context
import co.datapipelines.pages.consumer.PagesApiConsumer
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * B line 521 / I line 353, compiler portion: start from a valid releasable design and vary one thing per case.
 * Each expected path and code is written here, independently of the compiler; P2 replays these inputs at its
 * command and receiver boundaries.
 */
class PagesValidationCasesTest {
    private val compiler = Pages.compiler()
    private val contexts = listOf(DesignOperation.SAVE, DesignOperation.RECEIVE, DesignOperation.RELEASE)

    /** The reusable invalid inputs: body, expected path, expected code. */
    val invalidCases: List<Triple<String, String, String>> =
        listOf(
            Triple(
                PagesFixtures
                    .staticPage()
                    .replace("\"props\":{\"text\":\"Welcome\"}", "\"props\":{\"text\":\"Welcome\",\"color\":\"red\"}"),
                "/slots/main/0/props/color",
                PagesErrorCodes.PAGE_INVALID_DESIGN,
            ),
            Triple(
                PagesFixtures.staticPage().replace("<p>Read <a href=\\\"/faq\\\">the FAQ</a></p>", "<p>Hi</p><script>alert(1)</script>"),
                "/slots/main/2/props/html",
                PagesErrorCodes.PAGE_UNSAFE_HTML,
            ),
            Triple(
                PagesFixtures.staticPage().replace("<p>Read <a href=\\\"/faq\\\">the FAQ</a></p>", "<p style=\\\"color:red\\\">Hi</p>"),
                "/slots/main/2/props/html",
                PagesErrorCodes.PAGE_UNSAFE_HTML,
            ),
            Triple(
                DIRECTORY.replace("\"inputs\":{\"job\":", "\"inputs\":{\"workspace_id\":"),
                "/bindings/people/inputs/workspace_id",
                PagesErrorCodes.PAGE_RESERVED_SELECTOR,
            ),
        )

    @Test
    fun `the valid controls compile in save, receive and release`() {
        for (operation in contexts) {
            compiler.compile(bytes(PagesFixtures.staticPage()), context(operation)).status shouldBe 200
            compiler.compile(bytes(DIRECTORY), context(operation)).status shouldBe 200
        }
    }

    @Test
    fun `each single variation is refused at its own path with its own code in every context`() {
        for ((body, path, code) in invalidCases) {
            for (operation in contexts) {
                val result = PagesApiConsumer.compile(compiler, bytes(body), context(operation))
                result.issues shouldContainExactly listOf(path to code)
                result.status shouldBe 400
            }
        }
    }

    /** B line 93, seeded here: every reserved selector, as a source parameter and as a destination input. */
    private val reserved =
        listOf(
            "workspace_id",
            "site_id",
            "actor_id",
            "user_id",
            "end_user_id",
            "subject",
            "tenant_id",
            "role",
            "access_policy",
            "org_currency_name",
            "org_currency_symbol",
            "org_fiscal_start_date",
            "org_week_start",
            "org_timezone",
            "org_locale",
            "org_currency_code",
            "current_date",
            "current_timestamp",
            "execution_id",
        )

    @Test
    fun `an allowed author parameter and an internal trusted organization read compile`() {
        val facts =
            PagesFixtures.DIRECTORY_FACTS.copy(
                parameters = PagesFixtures.DIRECTORY_FACTS.parameters + PipelineParameter("org_currency_code", PagesType.STRING, true),
                evidence = PagesFixtures.DIRECTORY_FACTS.evidence + "org_currency_code",
            )
        compiler.compile(bytes(DIRECTORY), context(reader = PagesFixtures.Reader(facts))).status shouldBe 200
    }

    @Test
    fun `every reserved selector is refused as a source and as a destination in save, release and receive`() {
        for (name in reserved) {
            val source =
                DIRECTORY
                    .replace("\"title_filter\":{\"from\"", "\"$name\":{\"from\"")
                    .replace("{\"parameter\":\"title_filter\"}", "{\"parameter\":\"$name\"}")
                    .replace("\"inputs\":{\"title_filter\":", "\"inputs\":{\"$name\":")
            val destination = DIRECTORY.replace("\"inputs\":{\"job\":", "\"inputs\":{\"$name\":")
            for (operation in contexts) {
                val asSource = PagesApiConsumer.compile(compiler, bytes(source), context(operation))
                val selectorPaths = asSource.issues.filter { it.second == PagesErrorCodes.PAGE_RESERVED_SELECTOR }.map { it.first }
                selectorPaths shouldBe listOf("/parameters/$name")
                val asDestination = PagesApiConsumer.compile(compiler, bytes(destination), context(operation))
                asDestination.issues.map { it.first to it.second } shouldBe
                    listOf("/bindings/people/inputs/$name" to PagesErrorCodes.PAGE_RESERVED_SELECTOR)
                for ((key, input) in listOf("offset_input" to "start_row", "limit_input" to "fetch_rows")) {
                    val paged = DIRECTORY.replace("\"$key\":\"$input\"", "\"$key\":\"$name\"")
                    PagesApiConsumer.compile(compiler, bytes(paged), context(operation)).issues.map { it.first to it.second } shouldBe
                        listOf("/bindings/people/paging/$key" to PagesErrorCodes.PAGE_RESERVED_SELECTOR)
                }
            }
        }
    }

    @Test
    fun `a parameter named after a generated paging key is refused`() {
        val body =
            DIRECTORY
                .replace("\"title_filter\":{\"from\"", "\"p_people\":{\"from\"")
                .replace("{\"parameter\":\"title_filter\"}", "{\"parameter\":\"p_people\"}")
                .replace("\"inputs\":{\"title_filter\":", "\"inputs\":{\"p_people\":")
        val paths = PagesApiConsumer.compile(compiler, bytes(body), context()).issues.map { it.first }
        paths shouldContainExactly listOf("/parameters/p_people")
    }

    @Test
    fun `a route intersecting a reservation is refused and its segment neighbor is admitted`() {
        for (route in listOf("/pages-admin", "/pages-admin/sites", "/_pages/x", "/preview/site-one")) {
            val body = PagesFixtures.staticPage(route = route)
            val result = PagesApiConsumer.compile(compiler, bytes(body), context())
            result.issues.map { it.first } shouldBe listOf("/route")
        }
        compiler.compile(bytes(PagesFixtures.staticPage(route = "/pages-administration")), context()).status shouldBe 200
    }

    @Test
    fun `a stored body that hits a reservation is invalid while another stored failure is incompatible`() {
        val stored = context(DesignOperation.RELEASE, BodyOrigin.STORED)
        val route = PagesApiConsumer.compile(compiler, bytes(PagesFixtures.staticPage(route = "/preview/site-one")), stored)
        (route.status to route.code) shouldBe (400 to PagesErrorCodes.PAGE_INVALID_DESIGN)
        val selector = DIRECTORY.replace("\"inputs\":{\"job\":", "\"inputs\":{\"workspace_id\":")
        val asSelector = PagesApiConsumer.compile(compiler, bytes(selector), stored)
        (asSelector.status to asSelector.code) shouldBe (400 to PagesErrorCodes.PAGE_RESERVED_SELECTOR)
        val other = PagesApiConsumer.compile(compiler, bytes(PagesFixtures.staticPage(route = "/About")), stored)
        (other.status to other.code) shouldBe (409 to PagesErrorCodes.PAGE_INCOMPATIBLE)
    }

    @Test
    fun `a missing component returns the supported identifiers`() {
        val body = PagesFixtures.staticPage().replace("\"component\":\"heading@1\"", "\"component\":\"carousel@1\"")
        val issue = (compiler.compile(bytes(body), context()) as CompileResult.Invalid).issues.single()
        issue.path shouldBe "/slots/main/0/component"
        issue.instance shouldBe "intro"
        issue.message.contains("table@1") shouldBe true
    }
}
