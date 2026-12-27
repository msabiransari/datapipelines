package co.datapipelines.application.registry

import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.LoginBindingPin
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.UserService
import co.datapipelines.auth.VerifiedCredentialInput
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.spyk
import io.mockk.verify
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * #1338 r6 S1 (C2S-1): the System registry judges a provider session's credential pin wherever it judges the caller. A
 * super admin signed in through a provider keeps no registry authority once an identity reset revoked the directory
 * binding the session was signed in with: not before the lock (the preflight and every read), and not under it, where a
 * reset in flight is waited for and then seen. Each refusal is the answer a session that is no longer live gets.
 *
 * The session is a real one: a federated claim through [UserService] against the seeded provider, its binding pin, and the
 * reset through the same service, all on PostgreSQL.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SystemRegistryBindingPinIntegrationTest {
    private val rig = RegistryRig()
    private val named = NamedParameterJdbcTemplate(rig.bed.dataSource)
    private val properties = AuthProperties(bootstrapAdminEmail = "bootstrap@example.test")
    private val users =
        UserService(
            userRepository = UserRepository(named),
            authCache = AuthCache(properties),
            authProperties = properties,
            auditLogger = AuditLogger(named, jacksonObjectMapper()),
            sharedLoginDirectory = rig.bed.sharedDirectory,
            mfaRepository = MfaRepository(named),
        )

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `after a committed reset the provider session's entry approval and provider update are refused and change nothing`() {
        val world = world()
        users.resetIdentity(world.admin.userId, world.operator.userId) shouldBe true
        val before = state()

        notLive(rig.system.approveEntry(world.admin, world.provider.id, approveCommand(world)))
        notLive(rig.system.updateProvider(world.admin, world.provider.id, renameCommand(world)))

        state() shouldBe before
        refusalAudits(world.admin) shouldBe 0L
    }

    @Test
    fun `after a reset the exact replay of an applied command is refused and returns no stored result`() {
        val world = world()
        val command = approveCommand(world)
        rig.system
            .approveEntry(world.admin, world.provider.id, command)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()
        users.resetIdentity(world.admin.userId, world.operator.userId) shouldBe true
        val before = state()

        notLive(rig.system.approveEntry(world.admin, world.provider.id, command))

        state() shouldBe before
    }

    @Test
    fun `a reset that holds its locks first is waited for and then refuses the command under the registry lock`() {
        val world = world()
        val before = state()

        val outcome = underHeldReset(world) { rig.system.approveEntry(world.admin, world.provider.id, approveCommand(world)) }

        notLive(outcome)
        state() shouldBe before
        refusalAudits(world.admin) shouldBe 1L
    }

    @Test
    fun `a reset that holds its locks first also refuses the exact replay under the registry lock`() {
        val world = world()
        val command = approveCommand(world)
        rig.system
            .approveEntry(world.admin, world.provider.id, command)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()
        val before = state()

        notLive(underHeldReset(world) { rig.system.approveEntry(world.admin, world.provider.id, command) })

        state() shouldBe before
        refusalAudits(world.admin) shouldBe 1L
    }

    @Test
    fun `a command that holds its locks first commits and the reset waits for it, then both stand`() {
        val world = world()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val repository = spyk(rig.providerRepo)
        every { repository.bumpRegistryRevision() } answers {
            held.countDown()
            check(release.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the command was never released" }
            callOriginal()
        }
        val service = rig.systemOver(rig.bed.authority, repository = repository)
        val command = CompletableFuture.supplyAsync { service.approveEntry(world.admin, world.provider.id, approveCommand(world)) }
        check(held.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the command never reached its write under the lock" }

        val reset = CompletableFuture.supplyAsync { users.resetIdentity(world.admin.userId, world.operator.userId) }
        rig.bed.awaitLockWaiters(1)
        release.countDown()

        command.get(WAIT_SECONDS, TimeUnit.SECONDS).shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()
        reset.get(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
        rig.count("public.auth_entry_approvals", "state = 'ACTIVE'") shouldBe 1L
        bindingState(world.admin.bindingPin) shouldBe "REVOKED"
        notLive(rig.system.updateProvider(world.admin, world.provider.id, renameCommand(world)))
    }

    @Test
    fun `a binding whose revision moved on a newer provider revision refuses the older session's command`() {
        val world = world()
        rig.bed.migrator.update("UPDATE public.auth_providers SET revision = 2 WHERE id = ?", RegistryRig.SEEDED_PROVIDER)
        rig.bed.migrator.update(
            "INSERT INTO public.auth_provider_namespaces " +
                "(provider_id, provider_revision, namespace_kind, namespace_value, subject_rule_id, evidence_revision, state) " +
                "SELECT provider_id, 2, namespace_kind, namespace_value, subject_rule_id, evidence_revision, state " +
                "FROM public.auth_provider_namespaces WHERE provider_id = ? AND provider_revision = 1",
            RegistryRig.SEEDED_PROVIDER,
        )
        val returned = users.refreshReturningFederated(world.credential.copy(providerRevision = 2L), "Provider Admin", null)
        val newer = checkNotNull(returned.bindingPin)
        newer.id shouldBe world.admin.bindingPin?.id
        newer.revision shouldNotBe world.admin.bindingPin?.revision
        val before = state()

        notLive(rig.system.updateProvider(world.admin, world.provider.id, renameCommand(world)))
        state() shouldBe before

        rig.system
            .updateProvider(world.admin.copy(bindingPin = newer), world.provider.id, renameCommand(world))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
    }

    @Test
    fun `a registry read by the provider session is refused after the reset`() {
        val world = world()
        rig.system.listProviders(world.admin).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderListView>>()
        rig.system
            .getProvider(world.admin, world.provider.id)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderDetailView>>()

        users.resetIdentity(world.admin.userId, world.operator.userId) shouldBe true

        notLive(rig.system.listProviders(world.admin))
        notLive(rig.system.getProvider(world.admin, world.provider.id))
    }

    @Test
    fun `a provider session with its live binding is applied and a password session is applied without a directory read`() {
        val world = world()
        rig.system
            .approveEntry(world.admin, world.provider.id, approveCommand(world))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()

        val directory = spyk(rig.bed.sharedDirectory)
        val counted = rig.systemOver(rig.bed.authority, directory = directory)
        val password = world.operator.copy(loginMethod = LoginMethod.PWD)
        counted
            .updateProvider(password, world.provider.id, renameCommand(world))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        verify(exactly = 0) { directory.findBindingForSide(any(), any()) }
    }

    private class World(
        val admin: AuthenticatedPrincipal,
        val credential: VerifiedCredentialInput,
        val operator: AuthenticatedPrincipal,
        val provider: ProviderView,
    )

    /** A password super admin who made a provider, and a provider-signed-in super admin with a real binding pin. */
    private fun world(): World {
        val operator = rig.superAdmin()
        val provider = rig.createProvider(operator)
        val subject = "sub-${UUID.randomUUID()}"
        val email = "$subject@example.test"
        val credential = VerifiedCredentialInput(RegistryRig.SEEDED_PROVIDER, 1L, NamespaceKind.OIDC_ISSUER, ISSUER, subject)
        val claimed = users.claimFederatedLogin(email, "Provider Admin", null, "idp-example", subject, credential)
        val id = claimed.user.id
        rig.bed.migrator.update("UPDATE public.users SET is_admin = TRUE WHERE id = ?", id)
        rig.bed.migrator.update(
            "INSERT INTO public.member_authenticators " +
                "(member_id, status, epoch, secret_sealed, encryption_key_version, last_accepted_step, enrolled_at) " +
                "VALUES (?, 'ACTIVE', 1, decode('01', 'hex'), 1, 0, NOW())",
            id,
        )
        val admin =
            AuthenticatedPrincipal(
                userId = id,
                email = email,
                displayName = "Provider Admin",
                authMethod = AuthMethod.OIDC,
                loginMethod = LoginMethod.OIDC,
                superAdmin = true,
                mfaEpoch = 1,
                ceremonyId =
                    co.datapipelines.application.SharedPostgres
                        .openSignIn(rig.bed.migrator, id),
                bindingPin = checkNotNull(claimed.bindingPin) { "a federated claim returns its binding pin" },
            )
        bindingState(admin.bindingPin) shouldBe "ACTIVE"
        return World(admin, credential, operator, provider)
    }

    /**
     * Runs [command] while an identity reset of the world's admin holds its locks uncommitted on another connection: the
     * command passes the unlocked preflight (the reset is not committed), takes the registry lock and waits at the caller
     * check; the reset then commits.
     */
    private fun <T> underHeldReset(
        world: World,
        command: () -> RegistryCommandOutcome<T>,
    ): RegistryCommandOutcome<T> {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reset =
            CompletableFuture.supplyAsync {
                TransactionTemplate(rig.bed.transactionManager).execute {
                    users.resetIdentity(world.admin.userId, world.operator.userId).also {
                        held.countDown()
                        check(release.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the reset was never released" }
                    }
                }
            }
        check(held.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the reset never took its locks" }
        val outcome = CompletableFuture.supplyAsync(command)
        rig.bed.awaitLockWaiters(1)
        release.countDown()
        reset.get(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
        return outcome.get(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    private fun approveCommand(world: World) =
        EntryApproveCommand(
            rig.entries.providerRevision(world.operator, world.provider.id),
            "business",
            "browser",
            ORIGIN,
            "$ORIGIN/cb",
            IDEMPOTENCY_KEY,
        )

    private fun renameCommand(world: World) =
        ProviderUpdateCommand(
            expectedRevision = rig.entries.providerRevision(world.operator, world.provider.id),
            displayName = "Renamed ${UUID.randomUUID()}",
        )

    private fun notLive(outcome: RegistryCommandOutcome<*>) {
        val refused = outcome.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        Triple(refused.status, refused.code, refused.reason) shouldBe Triple(UNAUTHORIZED, "auth.mfa_required", "mfa_assurance_required")
    }

    /** Approvals, providers, receipts and the registry revision, whole. */
    private fun state(): List<String> =
        listOf("public.auth_entry_approvals", "public.auth_providers", "public.auth_registry_commands").flatMap { table ->
            rig.bed.migrator.queryForList("SELECT t::text FROM $table t ORDER BY 1", String::class.java).map {
                checkNotNull(it) { "the query selects only non-null values" }
            }
        } + "registry_revision=${rig.registryRevision()}"

    private fun refusalAudits(actor: AuthenticatedPrincipal): Long =
        rig.count("public.auth_registry_audit", "actor_user_id = ? AND reason_code = 'mfa_assurance_required'", actor.userId)

    private fun bindingState(pin: LoginBindingPin?): String? =
        rig.text("SELECT state FROM public.auth_identity_bindings WHERE id = ?", checkNotNull(pin).id)

    private companion object {
        const val ISSUER = "https://idp.example"
        const val ORIGIN = "https://app.example.test"
        const val IDEMPOTENCY_KEY = "binding-pin-approval"
        const val UNAUTHORIZED = 401
        const val WAIT_SECONDS = 30L
    }
}
