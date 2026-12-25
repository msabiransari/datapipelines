package co.datapipelines.pages

import co.datapipelines.pages.PagesFixtures.DIRECTORY
import co.datapipelines.pages.PagesFixtures.Resolver
import co.datapipelines.pages.PagesFixtures.bytes
import co.datapipelines.pages.PagesFixtures.context
import co.datapipelines.pages.PagesFixtures.staticPage
import co.datapipelines.pages.consumer.PagesApiConsumer
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.util.concurrent.FutureTask

internal fun onSmallStack(check: () -> Unit) {
    val task = FutureTask(check, Unit)
    val thread = Thread(null, task, "slug", 524288)
    thread.start()
    thread.join()
    task.get()
}

internal fun staffList(
    path: String = "/directory/{person}",
    slug: String = "engineer-1",
): String {
    val list =
        """{"id":"staff","component":"list@1","binding":"people",""" +
            """"props":{"text_field":"name","detail_path":"$path","slug_field":"title"}}"""
    return DIRECTORY
        .replace(Regex("""\{"id":"staff","component":"table@1".*?\]\}\}""", RegexOption.DOT_MATCHES_ALL), list)
        .replace(""""title":"مهندس"}]""", """"title":"$slug"}]""")
}

class PagesSlugTest {
    private val long = "a-".repeat(10000) + "a"
    private val shape = PagesFixtures.STAFF_SUMMARY.replace(""""id":"title",""", """"id":"title","max_length":16384,""")
    private val resolver = Resolver(shapes = mapOf("StaffSummary@1" to (shape to true)))

    private fun verify(
        body: String,
        error: String? = null,
    ) {
        val result = Pages.compiler().compile(bytes(body), context(resolver = resolver))
        if (error == null) {
            if (result is CompileResult.Invalid) error(result.issues.toString())
            result.status shouldBe 200
        } else {
            (result as CompileResult.Invalid).issues.map { it.path to it.code } shouldBe
                listOf(error to PagesErrorCodes.PAGE_INVALID_DESIGN)
        }
    }

    @Test
    fun `routes accept long segments and many segments only when well formed`() {
        onSmallStack {
            verify(staticPage("/$long"))
            verify(staticPage("/${long}A"), "/route")
            verify(staticPage("/$long-"), "/route")
            verify(staticPage("/a".repeat(10000)))
            verify(staticPage("/a".repeat(10000) + "/A"), "/route")
        }
    }

    @Test
    fun `list templates check every literal`() {
        onSmallStack {
            verify(staffList("/$long/{person}"))
            verify(staffList("/$long-/{person}"), "/slots/main/0/props/detail_path")
        }
    }

    @Test
    fun `navigation checks the entire link`() {
        onSmallStack {
            verify(staticPage().replace(""""path":"/"""", """"path":"/$long""""))
            verify(staticPage().replace(""""path":"/"""", """"path":"/$long-""""), "/slots/main/3/props/links/0/path")
        }
    }

    @Test
    fun `demo path inputs up to the text limit`() {
        val slug = "a-".repeat(1999) + "a"

        fun body(value: String): String {
            val row = """{"name":"Name","title":"Title"}"""
            return PagesFixtures.DETAIL.dropLast(1) +
                ""","demo":{"inputs":{"person":"$value","title_filter":"manager"},"rows":{"profile":[$row],"people":[]}}}"""
        }
        onSmallStack {
            verify(body(slug))
            verify(body(slug.dropLast(1) + "A"), "/demo/inputs/person")
        }
    }

    @Test
    fun `demo list links check the projected slug`() {
        val slug = "a-".repeat(8191) + "a"
        onSmallStack {
            verify(staffList(slug = slug))
            verify(staffList(slug = slug.dropLast(1) + "A"), "/demo/rows/people/0/title")
        }
    }

    @Test
    fun `live rows validate the full slug before building the link`() {
        val plan =
            requireNotNull((Pages.compiler().compile(bytes(staffList()), context(resolver = resolver)) as CompileResult.Compiled).plan)

        fun render(value: String): String {
            val row = mapOf("name" to PagesValue.Text("Person"), "title" to PagesValue.Text(value))
            val request =
                RenderRequest(
                    plan,
                    mapOf("people" to BindingValues.Rows(listOf(row), hasNext = false)),
                    RenderAssets(null, null, "/runtime.js"),
                    PagesPresentations.productionDefault(null),
                    PageNavigation("directory", 3, "/directory"),
                )
            return PagesApiConsumer.render(Pages.renderer(), request)
        }
        val slug = "a-".repeat(8191) + "a"
        onSmallStack {
            render(slug) shouldContain "href=\"/directory/$slug\""
            render(slug.dropLast(1) + "A") shouldBe "rejected:/values/people/0/title"
        }
    }

    @Test
    fun `inventory literals overlap only slug placeholders they satisfy`() {
        onSmallStack {
            PageRouteReservations.overlaps("/$long", listOf("{slug}")) shouldBe true
            PageRouteReservations.overlaps("/$long-", listOf("{slug}")) shouldBe false
        }
    }
}
