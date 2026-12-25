package co.datapipelines.application.registry

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Native client redirects (#1293 round 5, K4; R5-D5, R5-D7): an exact `https` URI with a host whose origin the operator
 * lists in `native-redirect-origins`; anything else is refused at create and at update, and a refused update leaves the
 * redirect rows as they were. A browser client is unaffected by either list.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NativeRedirectApprovalIntegrationTest {
    private val rig = RegistryRig()
    private val listed = rig.businessOver(rig.bed.authority, BusinessTrustedOrigins(nativeRedirect = setOf(LISTED_ORIGIN)))

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `K4 a - a listed https origin is created, a custom scheme and loopback http are invalid_native_redirect`() {
        val operator = rig.callers.live(rig.biz.bootstrapAdmin())
        val created = listed.createClient(operator, native("$LISTED_ORIGIN/callback"))
        created.shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>().status shouldBe RegistryCommandOutcome.HTTP_CREATED
        listOf("com.example.app:/callback", "http://127.0.0.1/cb").forEach { uri ->
            withClue(uri) {
                refused(listed.createClient(operator, native(uri)), "invalid_native_redirect")
            }
        }
        rig.count("business_auth.clients", "kind = 'native'") shouldBe 1L
    }

    @Test
    fun `K4 b - an unlisted https origin, and any URI with the list empty, are native_redirect_not_approved`() {
        val operator = rig.callers.live(rig.biz.bootstrapAdmin())
        refused(listed.createClient(operator, native("https://elsewhere.example.test/callback")), "native_redirect_not_approved")
        refused(rig.business.createClient(operator, native("$LISTED_ORIGIN/callback")), "native_redirect_not_approved")
        rig.count("business_auth.clients", "kind = 'native'") shouldBe 0L
    }

    @Test
    fun `K4 c - an update that adds an unlisted URI is refused and the redirect rows are unchanged`() {
        val operator = rig.callers.live(rig.biz.bootstrapAdmin())
        val client =
            listed
                .createClient(operator, native("$LISTED_ORIGIN/callback"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val before = redirects(client.id)
        before shouldBe listOf("$LISTED_ORIGIN/callback")
        val change = ClientUpdateCmd(client.revision, redirects = listOf("$LISTED_ORIGIN/callback", "https://elsewhere.example.test/cb"))
        refused(listed.updateClient(operator, client.id, change), "native_redirect_not_approved")
        redirects(client.id) shouldBe before
        rig.registryRepo.findClient(client.id) shouldBe client
    }

    @Test
    fun `K4 control - a browser client with its origin and redirect is created with both lists empty`() {
        val operator = rig.callers.live(rig.biz.bootstrapAdmin())
        val origin = "https://browser.example.test"
        val created =
            rig.business
                .createClient(
                    operator,
                    ClientCreateCmd(
                        code = "browser-${UUID.randomUUID().toString().take(8)}",
                        displayName = "browser",
                        kind = "browser",
                        browserOrigin = origin,
                        redirects = listOf("$origin/return"),
                        audiences = listOf(AUDIENCE),
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
        created.status shouldBe RegistryCommandOutcome.HTTP_CREATED
        redirects(created.value.client.id) shouldBe listOf("$origin/return")
    }

    private fun refused(
        outcome: RegistryCommandOutcome<*>,
        reason: String,
    ) {
        val rejected = outcome.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        rejected.status shouldBe HTTP_BAD_REQUEST
        rejected.reason shouldBe reason
    }

    private fun redirects(clientId: UUID): List<String> =
        rig.bed.migrator
            .queryForList(
                "SELECT exact_uri FROM business_auth.client_redirects WHERE client_id = ? ORDER BY exact_uri",
                String::class.java,
                clientId,
            ).map { checkNotNull(it) { "client_redirects.exact_uri is NOT NULL" } }

    private fun native(redirect: String) =
        ClientCreateCmd(
            code = "native-${UUID.randomUUID().toString().take(8)}",
            displayName = "native",
            kind = "native",
            redirects = listOf(redirect),
            audiences = listOf(AUDIENCE),
        )

    private companion object {
        const val LISTED_ORIGIN = "https://app.example.test"
        const val AUDIENCE = "https://api.example/native"
        const val HTTP_BAD_REQUEST = 400
    }
}
