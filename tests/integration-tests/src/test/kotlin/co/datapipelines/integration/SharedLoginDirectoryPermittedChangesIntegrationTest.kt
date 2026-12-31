package co.datapipelines.integration

import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.ProviderView
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ProviderNamespaceBackfill
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.auth.business.BusinessEnrollmentReservation
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessPrincipalStatus
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

/**
 * #1337 r7 piece 5: every start proves every staged row, so what the application may do after the cutover must not look
 * like a loss. Each case changes an installation that upgraded people and links and reached `READY`, through the
 * application's own services under the runtime login, and then runs the reconciliation twice. The last two cases are H5:
 * the deletions the application is allowed to make never reach a staged link or its binding.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedLoginDirectoryPermittedChangesIntegrationTest {
    private val idp = RegistryContractFixtures.startMultiIssuerIdp()
    private val issuer get() = idp.issuer("permitted")

    @AfterAll
    fun stopIdp() = idp.close()

    @Test
    fun `a disabled person stays settled`() =
        onReady("disabled") {
            replica.systemUserService().deactivate(federated, operator.userId) shouldBe true
            db.jdbc.queryForObject("SELECT is_active FROM public.users WHERE id = ?", Boolean::class.java, federated) shouldBe false
        }

    @Test
    fun `a reset identity keeps its binding as a revoked one and stays settled`() =
        onReady("reset") {
            replica.systemUserService().resetIdentity(federated, operator.userId) shouldBe true
            bindingStates(federated) shouldBe listOf("system:$PERSON_SUBJECT:REVOKED")
            db.secondConnection().storedLogin(federated) shouldNotBe storedLogin
        }

    @Test
    fun `a revoked Business link stays settled`() =
        onReady("link_revoked") {
            business.applied(BusinessAdminCommand.RevokeIdentityLink(link, 1L, "left the company"), administrator)
            linkStatus(link) shouldBe "REVOKED"
            bindingStates(owner) shouldBe listOf("business:$LINK_SUBJECT:REVOKED")
        }

    @Test
    fun `a person, a link and a binding created after the cutover change no staged row`() =
        onReady("created") {
            val users = replica.systemUserService()
            val local = users.createLocalAccount("new.local@example.test", "New")
            val credential = VerifiedCredentialInput(provider, 1L, NamespaceKind.OIDC_ISSUER, issuer, "new-subject")
            val claimed = users.claimFederatedLogin("new@example.test", "New", null, CORP, "new-subject", credential).user
            val human = business.human(administrator)
            val created = business.stageVerifiedPendingLink(human, "new.link@example.test", "new-link", provider, issuer)
            business.applied(BusinessAdminCommand.ActivateIdentityLink(created, 1L), administrator)

            listOf(local.id, claimed.id).forEach { db.userRow(it) shouldNotBe null }
            bindingStates(claimed.id) shouldBe listOf("system:new-subject:ACTIVE")
            linkStatus(created) shouldBe "ACTIVE"
            bindingStates(human) shouldBe listOf("business:new-link:ACTIVE")
        }

    @Test
    fun `provider edits that keep the subjects leave every binding settled`() =
        onReady("rotated") {
            RegistryContractReplica(replica, harness.digests, RegistryContractReplica.newKeyBase64()).use { registry ->
                listOf(
                    ProviderUpdateCommand(1L, displayName = "Renamed"),
                    ProviderUpdateCommand(2L, clientSecret = "rotated"),
                    ProviderUpdateCommand(3L, systemEnabled = false),
                    ProviderUpdateCommand(4L, systemEnabled = true),
                ).forEach { edit ->
                    withClue(edit) {
                        registry.systemService
                            .updateProvider(operator, provider, edit)
                            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                    }
                }
            }
            db.jdbc.queryForObject("SELECT revision FROM public.auth_providers WHERE id = ?", Long::class.java, provider) shouldBe 5L
        }

    @Test
    fun `an enrollment can take neither the ID nor the credential of a staged link`() =
        onReady("h5_refused") {
            val before = everyLinkAndBinding()
            val stranger = business.human(administrator)
            val linkOwner =
                db.jdbc.queryForObject(
                    "SELECT principal_id FROM business_auth.identity_links WHERE id = ?",
                    UUID::class.java,
                    waiting,
                )
            val refusals =
                listOf(requireNotNull(linkOwner), stranger).flatMap { principal ->
                    val named = listOf(waiting to "another-subject", waiting to WAITING_SUBJECT, UUID.randomUUID() to WAITING_SUBJECT)
                    named.map { (linkId, subject) ->
                        val refused = shouldThrowAny { reserve(principal, linkId, subject) }
                        withClue("$principal reserves link $linkId for $subject") {
                            attempts() shouldBe 0L
                            everyLinkAndBinding() shouldBe before
                            business.number("SELECT count(*) FROM public.auth_identities WHERE normalized_email = '$ENROLLED'") shouldBe 0L
                        }
                        (refused as? BusinessSetupException)?.code ?: refused.toString()
                    }
                }
            // The link's own key refuses its ID a second time, and the directory answers any duplicate key with its generic code.
            val perPrincipal = listOf("login_email_unavailable", "credential_unavailable", "credential_unavailable")
            refusals shouldBe perPrincipal + perPrincipal
            linkStatus(waiting) shouldBe "QUARANTINED"
            db.jdbc.queryForList(
                "SELECT b.state || ':' || b.ever_active FROM public.auth_identity_bindings b " +
                    "JOIN business_auth.identity_links l ON l.auth_binding_id = b.id WHERE l.id = ?",
                String::class.java,
                waiting,
            ) shouldBe listOf("QUARANTINED:false")
        }

    @Test
    fun `an enrollment that is reserved and aborted deletes its own rows only`() =
        onReady("h5_aborted") {
            val before = everyLinkAndBinding()
            val reserved = reserve(business.human(administrator), UUID.randomUUID(), "changed-my-mind")
            everyLinkAndBinding() shouldHaveSize before.size + 2
            replica.enrollment.abortPending(reserved.attemptId, reserved.generation)
            everyLinkAndBinding() shouldBe before
            attempts("ABORTED") shouldBe 1L
        }

    /**
     * #1337 r14 N1: the tombstone a repaired link leaves (block G) is to its principal what the binding of a link revoked
     * before the upgrade is: enrolling, disabling, enabling and closing do the same to both principals.
     */
    @Test
    fun `a principal with the tombstone of a repaired link behaves as one with a revoked link`() =
        onReady("repaired_link", repairedLink = true) {
            val (repaired, compared) = requireNotNull(repair)
            val steps =
                listOf<Pair<String, (UUID, String) -> Unit>>(
                    "upgraded" to { _, _ -> },
                    "enrolled" to { principal, name ->
                        val link = business.stageVerifiedPendingLink(principal, "$name@example.test", "$name-new", provider, issuer)
                        business.applied(BusinessAdminCommand.ActivateIdentityLink(link, 1L), administrator)
                    },
                    "disabled" to { principal, _ -> setStatus(principal, BusinessPrincipalStatus.DISABLED) },
                    "enabled" to { principal, _ -> setStatus(principal, BusinessPrincipalStatus.ACTIVE) },
                    "closed" to { principal, _ -> setStatus(principal, BusinessPrincipalStatus.REVOKED) },
                )
            steps.forEach { (name, step) ->
                step(repaired, REPAIRED)
                step(compared, COMPARED)
                val states = bindingStates(repaired).map { it.replace(REPAIRED, "") }.sorted()
                println("tombstone and revoked link, $name: $states")
                withClue(name) {
                    states.filter { ":-old:" in it } shouldBe listOf("business:-old:REVOKED")
                    states shouldBe bindingStates(compared).map { it.replace(COMPARED, "") }.sorted()
                }
            }
        }

    private fun Ready.setStatus(
        principal: UUID,
        status: BusinessPrincipalStatus,
    ) {
        business.applied(BusinessAdminCommand.SetPrincipalStatus(principal, status, "contract"), administrator)
    }

    /** An upgraded installation at `READY`, and the services of one replica of the application on it. */
    private inner class Ready(
        val db: UpgradedInstallation,
        ref: SharedE2e.SharedPostgresRef,
        repairedLink: Boolean,
    ) : AutoCloseable {
        val federated = db.legacyUser("person@example.test", CORP, PERSON_SUBJECT)
        val storedLogin = db.secondConnection().storedLogin(federated)
        val owner = db.businessHuman()
        val link = db.legacyLink(owner, issuer, LINK_SUBJECT, "ACTIVE")
        val waiting = db.legacyLink(db.businessHuman(), issuer, WAITING_SUBJECT, "PENDING")
        val harness = BusinessMetadataContractHarness(ref)
        val provider = db.provider(CORP)

        /** The principal whose link comes back with another subject and is repaired, and one who had a link revoked before. */
        val repair = if (repairedLink) db.businessHuman() to db.businessHuman() else null
        private val contradicted = repair?.let { (repaired, _) -> db.legacyLink(repaired, issuer, "$REPAIRED-old", "ACTIVE") }

        init {
            db.legacyUser("local@example.test", "local", "local@example.test")
            repair?.let { (_, compared) ->
                db.legacyLink(compared, issuer, "$COMPARED-old", "REVOKED")
                db.legacyLink(compared, issuer, "$COMPARED-current", "ACTIVE")
            }
            db.migratePublic("78")
            val source = DriverManagerDataSource(ref.jdbcUrl, MetadataLogins.MIGRATOR, ref.password)
            val mapper = ObjectMapper()
            ProviderNamespaceBackfill(
                AuthProviderRepository(db.jdbc, mapper),
                DataSourceTransactionManager(source),
                history = V78ProviderNamespaceHistory(db.jdbc, mapper),
            ).run() shouldBe 1
            contradicted?.let(::acceptAnotherSubject)
            db.startDirectorySteps(business = true) shouldBe null
            db.migratePublic("latest")
            db.migrateBusiness("latest")
            db.readiness() shouldBe "READY:-"
        }

        val replica = harness.openReplica()
        val business = BusinessContractScenario(harness, replica)
        val operator = RegistryContractFixtures.seedSuperAdmin(harness)
        val administrator = business.administrator()

        private fun acceptAnotherSubject(contradicted: UUID) {
            val current = "$REPAIRED-current"
            db.jdbc.update("UPDATE business_auth.identity_links SET subject = ? WHERE id = ?", current, contradicted) shouldBe 1
            db.startDirectorySteps(business = true)
            db.disposition(contradicted) shouldBe "CONFLICT_AMBIGUOUS_OWNER"
            db.runbook.decide { acceptLinkCredential(contradicted, issuer, current) }
        }

        fun reserve(
            principal: UUID,
            linkId: UUID,
            subject: String,
        ): BusinessEnrollmentReservation =
            replica.enrollment.reservePending(
                VerifiedBusinessEnrollmentAttempt(
                    attemptId = UUID.randomUUID(),
                    linkId = linkId,
                    principalId = principal,
                    providerId = provider,
                    providerRevision = 1L,
                    issuer = issuer,
                    subject = subject,
                    verifiedEmail = ENROLLED,
                ),
            )

        fun attempts(state: String = "%"): Long =
            business.number("SELECT count(*) FROM business_auth.identity_link_attempts WHERE state LIKE '$state'")

        fun bindingStates(account: UUID): List<String> =
            db.jdbc
                .queryForList(
                    "SELECT concat_ws(':', side, subject, state) FROM public.auth_identity_bindings WHERE local_account_id = ?",
                    String::class.java,
                    account,
                ).map { checkNotNull(it) { "the query selects only non-null values" } }

        fun linkStatus(id: UUID): String? = business.text("SELECT status FROM business_auth.identity_links WHERE id = ?", id)

        /** Every link and every binding, whole. */
        fun everyLinkAndBinding(): List<String> =
            db.jdbc
                .queryForList(
                    "SELECT to_jsonb(l)::text FROM business_auth.identity_links l " +
                        "UNION ALL SELECT to_jsonb(b)::text FROM public.auth_identity_bindings b ORDER BY 1",
                    String::class.java,
                ).map { checkNotNull(it) { "the query selects only non-null values" } }

        fun stagedRows(): List<String> =
            db.jdbc
                .queryForList(
                    "SELECT to_jsonb(i)::text FROM public.auth_directory_inventory i ORDER BY source_id",
                    String::class.java,
                ).map {
                    checkNotNull(it) { "the query selects only non-null values" }
                }

        override fun close() = replica.close()
    }

    /** Makes [change] on an installation of its own and reconciles twice: still `READY`, every staged row as it was. */
    private fun onReady(
        name: String,
        repairedLink: Boolean = false,
        change: Ready.() -> Unit,
    ) {
        val ref = SharedE2e.scratchDatabase("permitted_$name")
        MetadataLogins.provision(ref.jdbcUrl, ref.username, ref.password)
        val db = UpgradedInstallation(ref).also { it.migratePublic("77") }
        db.oidcProviderBeforeV78(CORP, issuer)
        db.jdbc.update(
            "INSERT INTO public.auth_provider_versions (provider_id, revision, metadata_digest, metadata_json) " +
                "VALUES (?, 1, repeat('d', 64), jsonb_build_object('issuer', ?::text))",
            db.provider(CORP),
            issuer,
        )
        db.migrateBusiness("1")
        Ready(db, ref, repairedLink).use { ready ->
            val staged = ready.stagedRows()
            staged shouldHaveSize if (repairedLink) STAGED_ROWS + REPAIR_ROWS else STAGED_ROWS
            ready.change()
            repeat(2) { pass ->
                db.reconcile()
                withClue("reconciliation ${pass + 1} after the change") {
                    db.readiness() shouldBe "READY:-"
                    ready.stagedRows() shouldBe staged
                }
            }
        }
    }

    private companion object {
        const val CORP = "corp"
        const val PERSON_SUBJECT = "person-subject"
        const val LINK_SUBJECT = "link-subject"
        const val WAITING_SUBJECT = "waiting-subject"
        const val ENROLLED = "enrollment@example.test"

        /** Two people and two links. */
        const val STAGED_ROWS = 4

        /** The repaired link, and the revoked and the live link of the principal it is compared with. */
        const val REPAIR_ROWS = 3
        const val REPAIRED = "repaired"
        const val COMPARED = "compared"
    }
}
