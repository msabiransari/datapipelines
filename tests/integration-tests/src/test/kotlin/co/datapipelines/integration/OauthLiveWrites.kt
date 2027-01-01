package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.oauth.SystemOauthFacade
import co.datapipelines.authorization.BusinessBearerMode
import co.datapipelines.authorization.BusinessGrantVerdict
import co.datapipelines.authorization.BusinessOperationUse
import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.authorization.SystemOperation
import co.datapipelines.authorization.SystemUseTarget
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.contextFor
import co.datapipelines.authorization.fencesFor
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Instant
import java.util.UUID

/**
 * The writes of a running server (#1239 §A.4), as a resource route admits them: the bearer is verified by the shipped issuer
 * of its side, and the server's own admission store decides. Nothing settles an admitted write until a server's recovery runs.
 */
internal object OauthLiveWrites {
    /** What the holder of [bearer] would write through [at] in [workspace]. */
    fun system(
        at: LivePeer,
        bearer: String,
        workspace: UUID,
    ): WriteAdmissionCommand {
        val operation =
            SystemOperation(
                "dashboard.op",
                1,
                OauthLiveInstallation.WRITE,
                "dashboard-1",
                1,
                WriteChannel.REST,
                workspace,
                OauthLiveInstallation.DATASOURCE,
                POLICY,
                1,
            )
        val verdict =
            SystemOauthFacade
                .grantVerifier(at.issuers.system)
                .verify(bearer, OauthLiveClient.RESOURCE, operation.target, operation.action)
        val grant = verdict.shouldBeInstanceOf<SystemGrantVerdict.Active>().grant
        val context = requireNotNull(grant.contextFor(operation))
        return command(context, "PUT", "/dashboards/1", grant.fencesFor(context))
    }

    /** What the holder of [bearer] would write through [at] on the Business side. */
    fun business(
        at: LivePeer,
        bearer: String,
    ): WriteAdmissionCommand {
        val use = BusinessOperationUse("cards.void", 1, "cards.void", "card-1", 1, WriteChannel.REST, UUID(0, 7), "ds-1", POLICY, 1)
        val verdict =
            BusinessLiveSignIns.issuer(at).grantVerifier.verify(bearer, BusinessLiveClient.RESOURCE, BusinessBearerMode.ORDINARY)
        val grant = verdict.shouldBeInstanceOf<BusinessGrantVerdict.Active>().grant
        val context = requireNotNull(grant.contextFor(use))
        return command(context, "POST", "/api/business/v1/cards/card-1/void", grant.fencesFor(context))
    }

    /** What a protected System route of [at] would learn from [bearer] in [workspace]. */
    fun verify(
        at: LivePeer,
        bearer: String,
        workspace: UUID,
    ): SystemGrantVerdict =
        SystemOauthFacade
            .grantVerifier(at.issuers.system)
            .verify(
                bearer,
                OauthLiveClient.RESOURCE,
                SystemUseTarget(workspace, "dashboard-1", 1, WriteChannel.REST, "dashboard.op"),
                OauthLiveInstallation.READ,
            )

    fun admit(
        at: LivePeer,
        command: WriteAdmissionCommand,
    ): WriteAdmissionOutcome {
        val digests = at.context.getBean(WriteAdmissionDigests::class.java)
        at.runtime.store.provisionFences(command.fenceTargets.map(digests::fenceKey))
        return at.runtime.store.admit(command)
    }

    private fun command(
        context: WriteAuthorityContext,
        method: String,
        target: String,
        fences: Set<FenceTarget>,
    ) = WriteAdmissionCommand(
        authority = context,
        retryKey = "live-${UUID.randomUUID()}",
        method = method,
        concreteTarget = target,
        payload = CanonicalValue.Obj(mapOf("title" to CanonicalValue.Text("synthetic"))),
        deadline = Instant.now().plusSeconds(DEADLINE_SECONDS),
        fenceTargets = fences,
    )

    private const val POLICY = "policy-1"
    private const val DEADLINE_SECONDS = 30L
}
