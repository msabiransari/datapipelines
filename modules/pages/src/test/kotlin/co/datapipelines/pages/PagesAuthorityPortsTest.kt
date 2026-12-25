package co.datapipelines.pages

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test

/**
 * The stock refusing ports of P1–P8: an unresolved requirement for private preparation, 409 for a direct
 * protected or uncertain selection, 503 only with the in-process observation, and never a grant.
 */
class PagesAuthorityPortsTest {
    private val resource = PagesFixtures.pin("page", "Directory", 1)
    private val unavailable = RequiredReaderUnavailable("policy-provider")

    private fun policy(observation: RequiredReaderUnavailable? = null) =
        PolicyRequest(
            PagesFixtures.WORKSPACE,
            "site:community",
            AuthorityOperation.PREPARE,
            PagesChannel.UI,
            ReadPurpose.SITE_READ,
            resource,
            emptyList(),
            observation,
        )

    private fun selection(
        mode: SelectionMode,
        observation: RequiredReaderUnavailable? = null,
    ) = SelectionRequest(
        PagesFixtures.WORKSPACE,
        mode,
        PagesChannel.UI,
        resource,
        listOf(resource),
        emptyList(),
        emptyList(),
        emptyMap(),
        observation,
    )

    @Test
    fun `the refusing policy port resolves nothing and reports an outage only when observed`() {
        val port = RefusingPolicyPort()
        port.check(policy()).shouldBeInstanceOf<PolicyDecision.Unresolved>()
        for (operation in AuthorityOperation.entries) {
            (port.check(policy().copy(operation = operation)) is PolicyDecision.Approved) shouldBe false
        }
        port.check(policy(unavailable)) shouldBe PolicyDecision.ProviderUnavailable
    }

    @Test
    fun `the refusing selection port separates preparation, direct change and outage`() {
        val port = RefusingProtectedSelectionPort()
        port.classify(selection(SelectionMode.PREPARE)).shouldBeInstanceOf<SelectionDecision.UnresolvedRequirement>()
        val direct = port.classify(selection(SelectionMode.DIRECT))
        direct shouldBe SelectionDecision.ActivationConflict(SelectionImpact.UNCERTAIN)
        (direct as SelectionDecision.ActivationConflict).status shouldBe 409
        direct.code shouldBe "pipeline.promotion.activation_conflict"
        for (mode in SelectionMode.entries) {
            port.classify(selection(mode, unavailable)) shouldBe SelectionDecision.ProviderUnavailable
        }
    }
}
