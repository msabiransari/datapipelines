package co.datapipelines.web.ui

import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.pipelines.PromotionSendFence
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID

/** #1349 D-2: a withheld step pauses its operation, and steps before it may be saved, so the message never says nothing was. */
class PromotionPausedRefusalViewTest {
    private val hold = DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "The pages are on a recovery hold.")

    @Test
    fun `a refusal that paused an operation says so and names the step`() {
        val toast = toastOf(PromotionSendFence.paused(hold, UUID.randomUUID(), 2))
        toast.title shouldBe "Promotion paused"
        toast.message shouldBe
            "The pages are on a recovery hold. Step 2 was not handed to the target. " +
            "Steps already saved there stay; resume the operation later."
    }

    @Test
    fun `a refusal before any operation was saved keeps saying nothing was promoted`() {
        val toast = toastOf(hold)
        toast.title shouldBe "Nothing was promoted"
        toast.message shouldBe "The pages are on a recovery hold."
    }

    private fun toastOf(refusal: DatapipelinesException) =
        PromotionResultView
            .of(PromotionRunFlash.Content.Refusal(refusal.code, refusal.message.orEmpty(), refusal.details))
            .toast
}
