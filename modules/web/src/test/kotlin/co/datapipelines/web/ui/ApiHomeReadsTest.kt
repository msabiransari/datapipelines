package co.datapipelines.web.ui

import co.datapipelines.application.lens.LensedView
import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.pipeline.ReadLens
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * [ApiHomeReads.lensed] (promotion-tree-walk R2a at level 2, §E) reads the API arm — the arm that decides the API home's
 * rows — not the pipeline arm. The controller and render tests mock `lensed`; nothing else would see the arm it reads.
 */
class ApiHomeReadsTest {
    private fun reads(view: () -> LensedView) = ApiHomeReads(mockk(), mockk(), mockk(), PromoterLens { view() })

    private val principal = mockk<AuthenticatedPrincipal>()

    @Test
    fun `an API arm that narrows while the pipeline arm admits everything is lensed`() {
        val view = LensedView(ReadLens.Everything, ReadLens.Everything, endpoints = ReadLens.Only(setOf("/acme/v1/orders")))
        reads { view }.lensed(principal) shouldBe true
    }

    @Test
    fun `EVERYTHING is not lensed, and a pipeline arm that narrows alone is not either`() {
        reads { LensedView.EVERYTHING }.lensed(principal) shouldBe false
        reads { LensedView(ReadLens.NOTHING, ReadLens.NOTHING) }.lensed(principal) shouldBe false
    }

    @Test
    fun `an unreadable view reads as lensed`() {
        reads { error("the target could not be read") }.lensed(principal) shouldBe true
    }
}
