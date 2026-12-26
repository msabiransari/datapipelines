package co.datapipelines.integration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import co.datapipelines.application.business.BusinessWriteAssignments
import co.datapipelines.application.registry.AdmissionCreateCmd
import co.datapipelines.application.registry.ClientCreateCmd
import co.datapipelines.application.registry.ClientProfileView
import co.datapipelines.application.registry.ProviderBindingCreateCmd
import co.datapipelines.application.registry.ProviderCreateCommand
import co.datapipelines.application.registry.ProviderView
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.ServiceCreateCmd
import co.datapipelines.application.registry.ServiceKeyPinCmd
import co.datapipelines.application.registry.ServiceProfileView
import co.datapipelines.application.registry.TenantBindingCreateCmd
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessAdmissionScopeRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.VerifiedEntryRequest
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import co.datapipelines.logcapture.SnapshotListAppender
import io.kotest.assertions.fail
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** One fence row as stored in `public.write_fences`. */
internal data class ContractFenceRead(
    val epoch: Long?,
    val closed: Boolean,
)

/** A refusal pinned by its exact status and reason, never by its type alone (#1293 r5 F2 b). */
internal fun RegistryCommandOutcome<*>.shouldBeRefused(
    status: Int,
    reason: String,
) {
    val refused = shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
    (refused.status to refused.reason) shouldBe (status to reason)
}

/** A write identity (human or service) ready to be admitted on either replica with registry fences attached. */
internal data class RegistryDependant(
    val principalId: UUID,
    val clientId: UUID,
    val audience: String,
    val roleId: UUID,
    val assignmentId: UUID,
    val sid: UUID?,
    val scope: BusinessScope,
    val service: Boolean = false,
    val extraFences: Set<FenceTarget> = emptySet(),
)

/**
 * Shared two-replica harness for #1293 round-4 contract and race tests, built on
 * [BusinessMetadataContractHarness.onTwoReplicas] and [BusinessMetadataContractHarness.race] (R4-D5).
 */
internal class RegistryDeployment(
    val harness: BusinessMetadataContractHarness,
    val r1: RegistryContractReplica,
    val r2: RegistryContractReplica,
    val idp: MultiIssuerStubIdp,
    existingAdmin: UUID? = null,
) {
    val biz = BusinessContractScenario(harness, r1.baseReplica)
    val admin: UUID = existingAdmin ?: biz.administrator()
    val caller: BusinessBrowserPrincipal = RegistryContractFixtures.businessAdminCaller(biz, admin)
    val superAdmin: AuthenticatedPrincipal = RegistryContractFixtures.seedSuperAdmin(harness)
    private val entries by lazy { RegistryContractEntries(harness, r1, superAdmin) }

    /** #1338: the approved, bound entry an interactive client resolves through, as its verified callback request. */
    fun enter(
        clientId: UUID,
        providerId: UUID,
        audience: String,
        exactReturn: String? = null,
        tenant: UUID? = null,
    ): VerifiedEntryRequest = entries.enter(caller, clientId, providerId, audience, tenant, exactReturn)

    /** Runs a forced race over [BusinessMetadataContractHarness.race] and asserts the observer printed `wait_event_type=Lock`. */
    fun <A, B> race(
        holdSql: String,
        first: () -> A,
        second: () -> B,
        whileWaiting: () -> Unit = {},
    ): Pair<A, B> =
        synchronized(OUT_LOCK) {
            val captured = ByteArrayOutputStream()
            val original = System.out
            val tee = PrintStream(TeeOutputStream(original, captured), true, StandardCharsets.UTF_8)
            System.setOut(tee)
            try {
                harness.race(holdSql, first, second, whileWaiting)
            } finally {
                tee.flush()
                System.setOut(original)
                captured.toString(StandardCharsets.UTF_8) shouldContain "wait_event_type=Lock"
            }
        }

    /** Creates a provider that the caller needs in place; a refusal or a failure names the outcome and what the stub saw. */
    fun createProvider(
        slug: String,
        on: RegistryContractReplica = r1,
    ): ProviderView {
        val outcome =
            on.systemService.createProvider(
                superAdmin,
                ProviderCreateCommand(
                    registrationId = slug,
                    protocol = AuthProviderRow.PROTOCOL_OIDC,
                    displayName = "Provider $slug",
                    issuerUri = idp.issuer(slug),
                    approvedOrigins = listOf(idp.baseUrl),
                    clientId = "client-$slug",
                    clientSecret = "secret-$slug",
                ),
            )
        if (outcome !is RegistryCommandOutcome.Applied) {
            fail("createProvider($slug) did not apply, outcome was $outcome; ${idp.describe()}")
        }
        return outcome.value
    }

    fun createBrowserClient(
        code: String,
        redirects: List<String> = listOf("https://$code.example/cb"),
        audiences: List<String> = listOf("aud-$code"),
        on: RegistryContractReplica = r1,
    ): ClientProfileView =
        on.businessService
            .createClient(
                caller,
                ClientCreateCmd(
                    code = code,
                    displayName = "Client $code",
                    kind = "browser",
                    browserOrigin = "https://$code.example",
                    redirects = redirects,
                    audiences = audiences,
                ),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
            .value

    fun createConfidentialClient(
        code: String,
        audiences: List<String> = listOf("aud-$code"),
        on: RegistryContractReplica = r1,
    ): ClientProfileView =
        on.businessService
            .createClient(caller, ClientCreateCmd(code, "Svc $code", "confidential", audiences = audiences))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
            .value

    fun createBinding(
        providerId: UUID,
        clientId: UUID,
        audience: String,
        label: String = "SSO",
        on: RegistryContractReplica = r1,
    ): BusinessProviderBindingRow =
        on.businessService
            .createProviderBinding(caller, ProviderBindingCreateCmd(providerId, clientId, audience, label))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
            .value

    fun createService(
        clientId: UUID,
        kid: String,
        on: RegistryContractReplica = r1,
    ): Pair<UUID, ServiceProfileView> {
        val svcPrincipal = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(svcPrincipal, BusinessPrincipalKind.SERVICE, admin), admin)
        val view =
            on.businessService
                .createService(caller, ServiceCreateCmd(clientId, svcPrincipal, initialKey = keyPin(kid)))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
                .value
        return svcPrincipal to view
    }

    fun keyPin(kid: String) =
        ServiceKeyPinCmd(
            kid = kid,
            keySource = "public_jwk",
            publicKeyJwkJson = TestJwks.rsa(kid),
            ownerPrincipalId = admin,
            validFrom = Instant.now().minusSeconds(60),
            validUntil = Instant.now().plusSeconds(3600),
        )

    fun createAdmission(
        clientId: UUID,
        principalId: UUID,
        audience: String,
        on: RegistryContractReplica = r1,
    ): BusinessClientAdmissionRow =
        on.businessService
            .createAdmission(caller, AdmissionCreateCmd(clientId, principalId, audience))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
            .value

    fun createScope(
        admissionId: UUID,
        scope: BusinessScope = BusinessScope.BUSINESS,
        on: RegistryContractReplica = r1,
    ): BusinessAdmissionScopeRow =
        on.businessService
            .createTenantBinding(caller, TenantBindingCreateCmd(admissionId, scope.kind.wire, scope.tenantId))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessAdmissionScopeRow>>()
            .value

    fun humanDependant(
        clientId: UUID,
        audience: String,
        scope: BusinessScope = BusinessScope.BUSINESS,
        extraFences: Set<FenceTarget> = emptySet(),
    ): Pair<BusinessClientAdmissionRow, RegistryDependant> {
        val person = biz.human(admin)
        scope.tenantId?.let { biz.applied(biz.membership(it, person), admin) }
        val role = biz.ordinaryRole(admin)
        val grant = biz.grant(person, role, scope).also { biz.applied(it, admin) }
        val admission = createAdmission(clientId, person, audience)
        createScope(admission.id, scope)
        val sid = biz.session(admin, clientId, person, grant.assignmentId)
        val fences =
            extraFences +
                setOf(
                    WriteFenceTargets.clientAudience(NS, clientId, audience),
                    WriteFenceTargets.admissionScope(NS, admission.id, scope),
                )
        return admission to RegistryDependant(person, clientId, audience, role, grant.assignmentId, sid, scope, false, fences)
    }

    /**
     * The same person as [dep], admitted to [clientId] under [audience] with a session there: the control R2-D4 names as
     * "another client of the same principal", "a second audience" or "another admission" of that principal (#1293 r5 F1).
     */
    fun samePrincipalElsewhere(
        dep: RegistryDependant,
        clientId: UUID,
        audience: String,
    ): RegistryDependant {
        val admission = createAdmission(clientId, dep.principalId, audience)
        createScope(admission.id, dep.scope)
        val sid = biz.session(admin, clientId, dep.principalId, dep.assignmentId)
        val fences =
            setOf(
                WriteFenceTargets.clientAudience(NS, clientId, audience),
                WriteFenceTargets.admissionScope(NS, admission.id, dep.scope),
            )
        return dep.copy(clientId = clientId, audience = audience, sid = sid, extraFences = fences)
    }

    fun serviceDependant(
        clientId: UUID,
        servicePrincipal: UUID,
        audience: String,
        kid: String,
    ): Pair<BusinessClientAdmissionRow, RegistryDependant> {
        val role = biz.ordinaryRole(admin)
        val grant = biz.grant(servicePrincipal, role, BusinessScope.BUSINESS).also { biz.applied(it, admin) }
        val admission = createAdmission(clientId, servicePrincipal, audience)
        createScope(admission.id, BusinessScope.BUSINESS)
        val fences =
            setOf(
                WriteFenceTargets.clientAudience(NS, clientId, audience),
                WriteFenceTargets.admissionScope(NS, admission.id, BusinessScope.BUSINESS),
                WriteFenceTargets.serviceKey(NS, clientId, kid),
            )
        return admission to
            RegistryDependant(
                servicePrincipal,
                clientId,
                audience,
                role,
                grant.assignmentId,
                null,
                BusinessScope.BUSINESS,
                true,
                fences,
            )
    }

    fun businessCallerHolding(
        vararg permissionIds: UUID,
        scope: BusinessScope = BusinessScope.BUSINESS,
    ): Pair<UUID, BusinessBrowserPrincipal> {
        val person = biz.human(admin)
        scope.tenantId?.let { biz.applied(biz.membership(it, person), admin) }
        val role = biz.standardRole(admin, permissionIds.first())
        val grant = biz.grant(person, role, scope)
        biz.approved(grant, admin)
        biz.admitted(admin, BusinessContractScenario.OPERATOR_CLIENT, person)
        val sid = UUID.randomUUID()
        biz.approved(
            BusinessAdminCommand.CreateSession(
                sid,
                BusinessContractScenario.OPERATOR_CLIENT,
                person,
                null,
                grant.assignmentId,
                biz.now().plus(Duration.ofHours(1)),
            ),
            admin,
        )
        val rev =
            requireNotNull(
                biz.text("SELECT context_revision || '/' || session_revision FROM business_auth.sessions WHERE sid = ?", sid),
            )
        val principal =
            BusinessBrowserPrincipal(
                subjectPrincipalId = person,
                clientId = BusinessContractScenario.OPERATOR_CLIENT,
                audience = BusinessContractScenario.AUDIENCE,
                sessionId = sid,
                scopeKind = scope.kind.wire,
                tenantId = scope.tenantId,
                contextRevision = rev.substringBefore('/').toLong(),
                sessionRevision = rev.substringAfter('/').toLong(),
                pageContextDigestHex = "b".repeat(64),
                correlationId = UUID.randomUUID(),
                grantedPermissions = emptySet(),
            )
        return grant.assignmentId to principal
    }

    fun writeCommand(
        dep: RegistryDependant,
        on: RegistryContractReplica = r1,
    ): WriteAdmissionCommand {
        val opId = "op.${UUID.randomUUID()}"
        on.baseReplica.selectedAssignments[opId] = BusinessWriteAssignments(dep.assignmentId, null)
        if (dep.extraFences.isNotEmpty()) on.baseReplica.extraWriteFences[opId] = dep.extraFences
        val authority =
            WriteAuthorityContext(
                callerKind = if (dep.service) WriteCallerKind.SERVICE else WriteCallerKind.HUMAN,
                callerId = dep.principalId.toString(),
                clientId = dep.clientId.toString(),
                subjectId = dep.principalId.toString(),
                subjectKind = if (dep.service) WriteSubjectKind.SERVICE else WriteSubjectKind.HUMAN,
                acting = false,
                actorId = null,
                channel = WriteChannel.REST,
                audience = dep.audience,
                scope = if (dep.scope.kind == BusinessScopeKind.TENANT) WriteScopeKind.TENANT else WriteScopeKind.BUSINESS,
                tenantId = dep.scope.tenantId?.toString(),
                workspaceId = null,
                resourceWorkspaceId = BusinessSeedPins.BUILT_IN_OWNER_WORKSPACE_ID.toString(),
                datasourceId = "ds-1",
                operationId = opId,
                version = 1,
                resourceId = "item-1",
                resourceVersion = 1,
                policyId = "policy-1",
                policyVersion = 1,
                roleId = dep.roleId.toString(),
                action = "write",
                grantRevision = 1L,
                sid = dep.sid,
                sessionRevision = if (dep.service) null else 1L,
                contextRevision = if (dep.service) null else 1L,
            )
        val targets =
            WriteFenceTargets.forBusinessAdmission(
                NS,
                authority,
                grantId = dep.assignmentId.toString(),
                extraTargets = dep.extraFences,
            )
        return WriteAdmissionCommand(
            authority = authority,
            retryKey = opId,
            method = "POST",
            concreteTarget = "/api/business/v1/items",
            deadline = biz.now().plusSeconds(30),
            fenceTargets = targets,
        )
    }

    fun admit(
        dep: RegistryDependant,
        on: RegistryContractReplica = r1,
    ): WriteAdmissionOutcome {
        val cmd = writeCommand(dep, on)
        on.baseReplica.admissionStore.provisionFences(cmd.fenceTargets.map(harness.digests::fenceKey))
        return on.baseReplica.admissionStore.admit(cmd)
    }

    fun fence(target: FenceTarget): ContractFenceRead {
        val rows =
            harness.migrator.queryForList(
                "SELECT epoch, closed FROM public.write_fences WHERE fence_key = ?",
                harness.digests.fenceKey(target).bytes(),
            )
        return rows.singleOrNull()?.let { ContractFenceRead((it["epoch"] as Number).toLong(), it["closed"] as Boolean) }
            ?: ContractFenceRead(null, false)
    }

    fun fenceLockSql(target: FenceTarget): String {
        val hex =
            harness.digests
                .fenceKey(target)
                .bytes()
                .joinToString("") { "%02x".format(it) }
        return "SELECT encode(fence_key, 'hex') FROM public.write_fences WHERE fence_key = decode('$hex', 'hex') FOR UPDATE"
    }

    fun count(
        table: String,
        where: String = "TRUE",
        vararg args: Any,
    ): Long = harness.migrator.queryForObject("SELECT count(*) FROM $table WHERE $where", Long::class.java, *args) ?: 0L

    companion object {
        const val NS = "business"
        const val LOCK_INSTALLATION = "SELECT singleton_key FROM business_auth.installation FOR UPDATE"
        const val LOCK_SYSTEM_STATE = "SELECT singleton_key FROM public.auth_registry_state FOR UPDATE"
        val SEEDED_PROVIDER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
        private val OUT_LOCK = Any()

        /**
         * Two replicas over the harness database. [reopen] is the deployment after a restore (#1293 r5 U7): the database
         * is not reset, the replicas seal with the restored deployment's [encKey], and [reopen] names its administrator.
         */
        fun withDeployment(
            harness: BusinessMetadataContractHarness,
            localEnabled: Boolean = true,
            encKey: String = RegistryContractReplica.newKeyBase64(),
            reopen: UUID? = null,
            block: RegistryDeployment.() -> Unit,
        ) {
            if (reopen == null) harness.reset()
            val props = AuthProperties(baseUrl = "http://localhost:8080", local = AuthProperties.Local(enabled = localEnabled))
            RegistryContractFixtures.startMultiIssuerIdp().use { idp ->
                harness.onTwoReplicas { b1, b2 ->
                    RegistryContractReplica(b1, harness.digests, encKey, props).use { r1 ->
                        RegistryContractReplica(b2, harness.digests, encKey, props).use { r2 ->
                            RegistryDeployment(harness, r1, r2, idp, reopen).block()
                        }
                    }
                }
            }
        }

        /** Captures root-logger lines emitted during [block] at DEBUG floor so log assertions have a non-empty floor. */
        fun <T> captureRootLogs(block: () -> T): Pair<T, List<String>> {
            val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
            val jdbcLog = LoggerFactory.getLogger("org.springframework.jdbc.core") as Logger
            val prevLevel = jdbcLog.level
            val appender = SnapshotListAppender().apply { start() }
            root.addAppender(appender)
            jdbcLog.level = Level.DEBUG
            return try {
                block() to appender.messages()
            } finally {
                jdbcLog.level = prevLevel
                root.detachAppender(appender)
                appender.stop()
            }
        }
    }

    private class TeeOutputStream(
        private val a: OutputStream,
        private val b: OutputStream,
    ) : OutputStream() {
        override fun write(value: Int) {
            a.write(value)
            b.write(value)
        }

        override fun write(
            buf: ByteArray,
            off: Int,
            len: Int,
        ) {
            a.write(buf, off, len)
            b.write(buf, off, len)
        }

        override fun flush() {
            a.flush()
            b.flush()
        }
    }
}
