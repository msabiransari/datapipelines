package co.datapipelines.integration

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.core.env.Environment

/**
 * Effective-property witness on the two-provider OIDC canonical root (#1259 D2/D3).
 *
 * Proves that without any class-level `@TestPropertySource`, the canonical root resolves
 * `datapipelines.workspaces.member-datasources-enabled` to `"false"` (the shipped YAML default)
 * and `datapipelines.scheduler.enabled` to `"false"` (the module default in
 * `config/application.properties` outranking `application.yml`). Paired with
 * [SharedTwoProviderMemberDatasourcesPropertyWitnessTest].
 */
class SharedTwoProviderRootPropertyWitnessTest : SharedTwoProviderOidcE2eBase() {
    @Autowired
    private lateinit var environment: Environment

    @Test
    fun `canonical root resolves member-datasources default false and module scheduler default false`() {
        environment.getProperty("datapipelines.workspaces.member-datasources-enabled") shouldBe "false"
        environment.getProperty("datapipelines.scheduler.enabled") shouldBe "false"
    }
}
