package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionFixtureFactory
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.admission.WriterSettlementVerifier
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.ResolvedEntry
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import org.springframework.aop.framework.ProxyFactory
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.TransactionManager
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import java.time.Instant
import java.util.UUID

/** A registry integration test's verified System subject, tied to one resolved entry and a persisted grant and session. */
internal class SystemEntryAdmissionFixture(
    private val harness: BusinessMetadataContractHarness,
    private val subject: UUID,
    private val entry: ResolvedEntry,
) {
    private val sid = UUID.randomUUID()
    private val grantId = UUID.randomUUID()
    private val client = entry.pins.clientId

    init {
        harness.migrator.execute(
            """
            CREATE TABLE IF NOT EXISTS public.test_system_entry_grants (
                id UUID PRIMARY KEY,
                subject UUID NOT NULL,
                client UUID NOT NULL,
                audience TEXT NOT NULL,
                sid UUID NOT NULL,
                grant_revision BIGINT NOT NULL,
                session_revision BIGINT NOT NULL,
                context_revision BIGINT NOT NULL
            )
            """.trimIndent(),
        )
        harness.migrator.execute("GRANT SELECT ON public.test_system_entry_grants TO " + MetadataLogins.RUNTIME)
        harness.migrator.update(
            "INSERT INTO public.test_system_entry_grants VALUES (?, ?, ?, ?, ?, 1, 1, 1)",
            grantId,
            subject,
            client,
            entry.audience,
            sid,
        )
    }

    fun store(replica: RegistryContractReplica): WriteAdmissionStore {
        val jdbc = NamedParameterJdbcTemplate(replica.baseReplica.dataSource)
        val factory = WriteAdmissionRuntimeFactory(jdbc, harness.digests, WriteAdmissionRepository(jdbc), WriterSettlementVerifier())
        val authority = SystemEntryAuthority(jdbc, grantId, entry.fenceTargets)
        val target = WriteAdmissionFixtureFactory.createStore(factory, authority)
        val manager: TransactionManager = replica.txManager
        return ProxyFactory(target)
            .apply {
                isProxyTargetClass = true
                addAdvice(TransactionInterceptor(manager, AnnotationTransactionAttributeSource()))
            }.proxy as WriteAdmissionStore
    }

    fun command() =
        WriteAdmissionCommand(
            authority =
                WriteAuthorityContext(
                    callerKind = WriteCallerKind.HUMAN,
                    callerId = subject.toString(),
                    clientId = client.toString(),
                    subjectId = subject.toString(),
                    subjectKind = WriteSubjectKind.HUMAN,
                    acting = false,
                    actorId = null,
                    channel = WriteChannel.REST,
                    audience = entry.audience,
                    scope = WriteScopeKind.SYSTEM,
                    tenantId = null,
                    workspaceId = null,
                    resourceWorkspaceId = "system-entry-fixture",
                    datasourceId = "system-entry-test",
                    operationId = "entry-system-write",
                    version = 1,
                    resourceId = "system-entry-test",
                    resourceVersion = 1,
                    policyId = "system-entry-test",
                    policyVersion = 1,
                    roleId = grantId.toString(),
                    action = "write",
                    grantRevision = 1,
                    sid = sid,
                    sessionRevision = 1,
                    contextRevision = 1,
                ),
            retryKey = UUID.randomUUID().toString(),
            method = "POST",
            concreteTarget = "/system-entry-fixture",
            deadline = Instant.now().plusSeconds(30),
            fenceTargets = entry.fenceTargets,
        )
}

private class SystemEntryAuthority(
    private val jdbc: NamedParameterJdbcTemplate,
    private val grantId: UUID,
    private val targets: Set<FenceTarget>,
) : LiveWriteAuthority {
    override fun requireCurrent(
        command: WriteAdmissionCommand,
        lockedEpochs: Map<Digest32, Long>,
    ): LiveAuthorityVerdict = verify(command.authority)

    override fun requireDisclosureAllowed(
        authority: WriteAuthorityContext,
        decisionId: UUID,
    ): LiveAuthorityVerdict = verify(authority)

    private fun verify(authority: WriteAuthorityContext): LiveAuthorityVerdict {
        val human =
            authority.callerKind == WriteCallerKind.HUMAN && authority.subjectKind == WriteSubjectKind.HUMAN &&
                authority.callerId == authority.subjectId && !authority.acting && authority.actorId == null
        val system = authority.scope == WriteScopeKind.SYSTEM && authority.tenantId == null && authority.workspaceId == null
        if (!human || !system || authority.roleId != grantId.toString()) return LiveAuthorityVerdict.Denied("system_grant_mismatch")
        val current =
            jdbc.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1 FROM public.test_system_entry_grants
                     WHERE id = :grant AND subject::text = :subject AND client::text = :client
                       AND audience = :audience AND sid = :sid AND grant_revision = :grantRevision
                       AND session_revision = :sessionRevision AND context_revision = :contextRevision
                )
                """.trimIndent(),
                mapOf(
                    "grant" to grantId,
                    "subject" to authority.subjectId,
                    "client" to authority.clientId,
                    "audience" to authority.audience,
                    "sid" to authority.sid,
                    "grantRevision" to authority.grantRevision,
                    "sessionRevision" to authority.sessionRevision,
                    "contextRevision" to authority.contextRevision,
                ),
                Boolean::class.java,
            ) == true
        return if (current) LiveAuthorityVerdict.Current(targets) else LiveAuthorityVerdict.Denied("system_grant_mismatch")
    }
}
