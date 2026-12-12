package co.datapipelines.integration

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.core.env.Environment

/**
 * Effective-property witness on the two-provider member-datasources variant base (#1259 D2/D3).
 *
 * Proves that the Tier-3 variant base's `@TestPropertySource` override takes effect in Spring's
 * `Environment` (and is not shadowed by any scalar registered in the Tier-2 root's
 * `@DynamicPropertySource`). Paired with [SharedTwoProviderRootPropertyWitnessTest].
 */
class SharedTwoProviderMemberDatasourcesPropertyWitnessTest : SharedTwoProviderMemberDatasourcesE2eBase() {
    @Autowired
    private lateinit var environment: Environment

    @Test
    fun `variant base TestPropertySource enables member datasources in Spring Environment`() {
        environment.getProperty("datapipelines.workspaces.member-datasources-enabled") shouldBe "true"
    }
}
