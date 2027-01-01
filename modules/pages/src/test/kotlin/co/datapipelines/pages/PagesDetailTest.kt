package co.datapipelines.pages

import co.datapipelines.pages.PagesFixtures.DETAIL
import co.datapipelines.pages.PagesFixtures.bytes
import co.datapipelines.pages.PagesFixtures.context
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

private class Reads(
    private val data: Map<String, BindingValues>,
) : AbstractMap<String, BindingValues>() {
    val accessed = mutableSetOf<String>()
    override val entries: Set<Map.Entry<String, BindingValues>>
        get() {
            accessed.addAll(data.keys)
            return data.entries
        }

    override fun get(key: String): BindingValues? {
        accessed.add(key)
        return data[key]
    }

    override fun containsKey(key: String): Boolean {
        accessed.add(key)
        return data.containsKey(key)
    }
}

class PagesDetailTest {
    private val scope = "/preview/staff-detail/hash"
    private val slug = "engineer-1"
    private val path = "/directory/$slug"
    private val profile = BindingValues.Rows(listOf(staffRow("Taylor", "Profile")), hasNext = false)
    private val card = mapOf("profile" to profile)
    private val all = card + people
    private val plan = requireNotNull(compiled(DETAIL).plan)
    private val query = "title_filter=manager"
    private val fragment = "/_pages/fragment/staff-detail/4/staff/fp"
    private val scopedFragment = "$scope/fragment/staff/fp"

    private fun call(
        preview: Boolean = false,
        position: Int = 2,
    ): RenderRequest {
        val base = if (preview) scope else "/_pages"
        val url = if (preview) runtime.previewPath(base) else runtime.path()
        val queryValues = mapOf("title_filter" to "manager")
        val navigation = PageNavigation("staff-detail", 4, if (preview) scope else path, queryValues, mapOf("people" to position), base)
        return RenderRequest(
            plan,
            all,
            RenderAssets(null, null, url),
            englishSite,
            navigation,
            if (preview) RenderVariant.PREVIEW else RenderVariant.CUSTOMER,
            fingerprint = "fp",
        )
    }

    private fun supplied(
        request: RenderRequest,
        value: String = slug,
    ) = request.copy(navigation = request.navigation.copy(detail = value))

    @Test
    fun `a path requires the primary record binding`() {
        val withoutProfile =
            DETAIL
                .replace(Regex("""\{"id":"card".*?\]\}\},""", RegexOption.DOT_MATCHES_ALL), "")
                .replace(Regex(""""profile":\{[^}]+},"""), "")
        val result = Pages.compiler().compile(bytes(withoutProfile), context()) as CompileResult.Invalid
        result.issues.map { it.path } shouldBe listOf("/bindings")
    }

    @Test
    fun `document reads both bindings and only fragment queries carry the person`() {
        val values = Reads(all)
        val doc = parsed(supplied(call()).copy(values = values))
        values.accessed shouldBe setOf("profile", "people")
        doc.select("#dp-c-card,#dp-c-staff").size shouldBe 2
        doc.checkPager(path, fragment, query, "person=$slug&")
    }

    private fun staff(preview: Boolean) = call(preview).copy(instance = "staff", values = people)

    private fun checkStaff(request: RenderRequest) {
        val doc = parsed(request)
        doc.select("#dp-c-staff").size shouldBe 1
        doc.select("#dp-c-card").size shouldBe 0
        if (request.variant == RenderVariant.PREVIEW) {
            doc.within(scope)
            doc.outerHtml() shouldNotContain "/_pages/"
            doc.checkPager(scope, scopedFragment, query, "person=$slug&")
        } else {
            doc.checkPager(path, fragment, query, "person=$slug&")
        }
    }

    @Test
    fun `staff fragment needs people alone`() {
        checkStaff(supplied(staff(false)))
    }

    @Test
    fun `scoped staff fragment needs people alone`() {
        checkStaff(supplied(staff(true)))
    }

    @Test
    fun `preview full document uses the same scoped pager as staff`() {
        val doc = parsed(supplied(call(true)))
        doc.select("#dp-c-card,#dp-c-staff").size shouldBe 2
        doc.within(scope)
        doc.checkPager(scope, scopedFragment, query, "person=$slug&")
    }

    @Test
    fun `absent required data fails only its own component or the full document`() {
        rendered(supplied(call()).copy(values = people)) shouldBe "rejected:/values/profile"
        rendered(supplied(staff(false)).copy(values = card)) shouldBe "rejected:/values/people"
    }

    @Test
    fun `staff does not inspect the card even when both bindings are present`() {
        for (preview in listOf(false, true)) {
            val values = Reads(all)
            val request = supplied(staff(preview))
            rendered(request.copy(values = values)) shouldBe rendered(request)
            values.accessed shouldBe setOf("people")
        }
    }

    @Test
    fun `invalid sibling rows are ignored only for staff`() {
        val invalid = people + ("profile" to BindingValues.Rows(profile.rows + profile.rows, hasNext = false))
        val request = supplied(staff(false))
        rendered(request.copy(values = invalid)) shouldBe rendered(request)
        rendered(supplied(call()).copy(values = invalid)) shouldBe "rejected:/values/profile"
    }

    @Test
    fun `a document without a fingerprint uses just the resolved path`() {
        val doc = parsed(call().copy(fingerprint = null))
        doc.checkPager(path, null, query)
        doc.select("[hx-get]").size shouldBe 0
    }

    @Test
    fun `card has no pager and reads only profile even without detail`() {
        for (preview in listOf(false, true)) {
            val request = call(preview).copy(instance = "card", values = card)
            val values = Reads(all)
            val html = rendered(request)
            html shouldContain "dp-c-card"
            html shouldNotContain "hx-get"
            rendered(supplied(request)) shouldBe html
            rendered(request.copy(values = values)) shouldBe html
            values.accessed shouldBe setOf("profile")
        }
    }

    @Test
    fun `page one without a successor needs no detail`() {
        val request = call(position = 1).copy(values = card + ("people" to team.copy(hasNext = false)))
        parsed(request).select("#dp-c-staff").size shouldBe 1
        rendered(request) shouldNotContain "hx-get"
    }

    private fun missing(request: RenderRequest) {
        shouldThrow<IllegalArgumentException> { Pages.renderer().render(request) }
    }

    @Test
    fun `customer staff needs detail for fragment links`() {
        checkStaff(supplied(staff(false)))
        missing(staff(false))
    }

    @Test
    fun `preview staff needs detail for fragment links`() {
        checkStaff(supplied(staff(true)))
        missing(staff(true))
    }

    @Test
    fun `a next link alone needs detail`() {
        val request = call(position = 1)
        parsed(supplied(request)).checkPager(path, fragment, query, "person=$slug&", listOf("next" to 2))
        missing(request)
    }

    @Test
    fun `a previous link alone needs detail`() {
        val request = call().copy(values = card + ("people" to team.copy(hasNext = false)))
        parsed(supplied(request)).checkPager(path, fragment, query, "person=$slug&", listOf("prev" to 1))
        missing(request)
    }

    @Test
    fun `a supplied detail must fit the plan even without fragment links`() {
        for (preview in listOf(false, true)) {
            for (fp in listOf(null, "fp")) {
                val detail = call(preview).copy(fingerprint = fp)
                missing(supplied(detail, "Engineer"))
                missing(supplied(detail, "a/b"))
                missing(supplied(directory(preview = preview).copy(fingerprint = fp)))
            }
        }
    }

    @Test
    fun `detail validation is bounded even when it is printed twice`() {
        val value = "a-".repeat(1999) + "a"
        val request = staff(false)
        onSmallStack {
            parsed(supplied(request, value)).checkPager(path, fragment, query, "person=$value&")
            missing(supplied(request, value.dropLast(1) + "A"))
        }
    }
}
