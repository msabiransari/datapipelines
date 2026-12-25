package co.datapipelines.pages

import co.datapipelines.pages.PagesFixtures.DIRECTORY
import co.datapipelines.pages.PagesFixtures.bytes
import co.datapipelines.pages.PagesFixtures.context
import co.datapipelines.pages.consumer.PagesApiConsumer
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

internal const val SCOPE = "/preview/directory/hash"
internal val runtime = RuntimeAsset(byteArrayOf(), "ab".repeat(32))

internal fun staffRow(
    name: String,
    title: String,
) = mapOf("name" to PagesValue.Text(name), "title" to PagesValue.Text(title))

internal val team = BindingValues.Rows(listOf(staffRow("Alex", "engineer-1")), hasNext = true)
internal val people = mapOf("people" to team)
internal val englishSite = PagesPresentations.productionDefault(null)

internal fun compiled(body: String) = Pages.compiler().compile(bytes(body), context()) as CompileResult.Compiled

internal fun directory(
    body: String = DIRECTORY,
    preview: Boolean = true,
): RenderRequest {
    val path = if (preview) SCOPE else "/directory"
    val base = if (preview) SCOPE else "/_pages"
    val url = if (preview) runtime.previewPath(base) else runtime.path()
    val navigation = PageNavigation("directory", 3, path, mapOf("title_filter" to "مدير"), mapOf("people" to 2), base)
    return RenderRequest(
        requireNotNull(compiled(body).plan),
        people,
        RenderAssets(null, null, url),
        englishSite,
        navigation,
        if (preview) RenderVariant.PREVIEW else RenderVariant.CUSTOMER,
        fingerprint = "fp",
    )
}

internal fun rendered(request: RenderRequest) = PagesApiConsumer.render(Pages.renderer(), request)

internal fun parsed(request: RenderRequest): Document {
    val html = rendered(request)
    html shouldNotContain "rejected:/values/"
    if (request.instance != null) html.contains("<html") shouldBe false
    return Jsoup.parse(html)
}

internal fun Document.within(scope: String) {
    for (key in listOf("href", "src", "action", "hx-get")) {
        select("[$key]").map { it.attr(key) }.filterNot { it.startsWith("$scope/") || it.startsWith("$scope?") } shouldBe
            emptyList<String>()
    }
}

internal fun Document.checkPager(
    path: String,
    fragment: String?,
    filter: String,
    detail: String = "",
    targets: List<Pair<String, Int>> = listOf("prev" to 1, "next" to 3),
) {
    select(".dp-pager a").map { it.attr("rel") } shouldBe targets.map { it.first }
    for ((rel, position) in targets) {
        val link = select("#dp-c-staff-$rel").single()
        val query = if (position == 1) filter else "$filter&p_people=$position"
        link.attr("href") shouldBe "$path?$query"
        if (fragment == null) {
            link.hasAttr("hx-get") shouldBe false
        } else {
            val url = link.attr("hx-get")
            url shouldBe "$fragment?$detail$query"
            val pairs = url.substringAfter('?').split('&')
            val keys = pairs.map { it.substringBefore('=') }
            val expected = if (detail.isEmpty()) emptyList() else listOf("person")
            keys shouldBe expected + query.split('&').map { it.substringBefore('=') }
            pairs.filterNot { it.startsWith("person=") }.joinToString("&") shouldBe link.attr("href").substringAfter('?')
        }
    }
}
