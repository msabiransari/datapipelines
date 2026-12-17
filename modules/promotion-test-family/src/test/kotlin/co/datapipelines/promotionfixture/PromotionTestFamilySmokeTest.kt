package co.datapipelines.promotionfixture

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PromotionTestFamilySmokeTest {
    @Test
    fun `module marker identifies promotion-test-family`() {
        PromotionFixtureModule.MODULE_NAME shouldBe "promotion-test-family"
    }
}
