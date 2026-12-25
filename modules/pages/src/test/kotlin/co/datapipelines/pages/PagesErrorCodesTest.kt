package co.datapipelines.pages

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** The 28 base codes of behavior record §7 and their statuses, written out here independently of the constants. */
class PagesErrorCodesTest {
    private val expected =
        mapOf(
            "page.invalid_design" to 400,
            "page.reserved_selector" to 400,
            "page.invalid_request" to 400,
            "page.unsafe_html" to 400,
            "page.invalid_asset" to 400,
            "page.authoring_disabled" to 403,
            "page.not_found" to 404,
            "page.limit_exceeded" to 413,
            "page.conflict" to 409,
            "page.enrollment_required" to 409,
            "page.requirement_missing" to 409,
            "page.incompatible" to 409,
            "page.recovery_hold" to 409,
            "page.busy" to 429,
            "page.binding_invalid" to 500,
            "page.unavailable" to 503,
            "page.release.busy" to 409,
            "page.release.metadata_unavailable" to 503,
            "shape.invalid_design" to 400,
            "shape.authoring_disabled" to 403,
            "shape.not_found" to 404,
            "shape.conflict" to 409,
            "shape.release.busy" to 409,
            "shape.release.metadata_unavailable" to 503,
            "content.invalid_record" to 400,
            "content.not_found" to 404,
            "content.conflict" to 409,
            "content.quota" to 409,
        )

    @Test
    fun `the base codes and their statuses are exactly the record's`() {
        PagesErrorCodes.ALL shouldBe expected
        PagesErrorCodes.ALL.keys.toList() shouldBe expected.keys.toList()
        expected.forEach { (code, status) -> PagesErrorCodes.status(code) shouldBe status }
    }

    @Test
    fun `a code outside the base set has no status`() {
        shouldThrow<IllegalArgumentException> { PagesErrorCodes.status("page.locale.unsupported") }
    }

    @Test
    fun `every refusal result reports the status of its own code`() {
        CompileResult.Conflict(emptyList()).status shouldBe 409
        CompileResult.Incompatible(emptyList()).status shouldBe 409
        CompileResult.LimitRefused(LimitSetting.MAX_ROWS, 1).status shouldBe 413
        CompileResult.ProviderUnavailable.status shouldBe 503
        CompileResult.Invalid(listOf(DesignIssue("/x", "page.unsafe_html", "m", null))).status shouldBe 400
    }
}
