package co.datapipelines.application.oauth

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.business.OauthWriteAssembly
import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.authorization.BusinessBearerMode
import co.datapipelines.authorization.BusinessGrantVerdict
import co.datapipelines.authorization.BusinessOperationUse
import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.ResourceGrantOutcome
import co.datapipelines.authorization.VerifiedBusinessGrant
import co.datapipelines.authorization.VerifiedBusinessSession
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.contextFor
import co.datapipelines.authorization.fencesFor
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Instant
import java.util.UUID

/**
 * The shipped write admission over the grants of one [BusinessDelegationWorld] (#1239 §A.4): the real store, routing and
 * recovery, with the Business OAuth authority and its provenance hook installed as #1327 will install them.
 */
internal class BusinessWriteRig(
    val world: BusinessDelegationWorld,
    val assembly: OauthWriteAssembly,
) {
    private val people = world.people
    val authority get() = assembly.adapters.liveAuthority
    val digests get() = assembly.factory.digests

    fun operation(resourceId: String = "card-1") =
        BusinessOperationUse("cards.void", 3, "cards.void", resourceId, 1, WriteChannel.REST, WORKSPACE, DATASOURCE, "policy-1", 1)

    fun bearer(session: VerifiedBusinessSession = world.session): String =
        people.replicaA.issuer.resourceGrants
            .issue(session)
            .shouldBeInstanceOf<ResourceGrantOutcome.Active>()
            .grant.accessToken

    fun verified(bearer: String = bearer()): VerifiedBusinessGrant =
        world.verify(bearer, EntryWorld.AUDIENCE, BusinessBearerMode.ORDINARY).shouldBeInstanceOf<BusinessGrantVerdict.Active>().grant

    fun delegated(): VerifiedBusinessGrant =
        world.verify(world.exchanged(world.subject().subjectToken)).shouldBeInstanceOf<BusinessGrantVerdict.Active>().grant

    /** The command a resource route builds from a verified grant. */
    fun command(
        grant: VerifiedBusinessGrant,
        retryKey: String,
    ): WriteAdmissionCommand {
        val context = requireNotNull(grant.contextFor(operation()))
        return WriteAdmissionCommand(
            authority = context,
            retryKey = retryKey,
            method = "POST",
            concreteTarget = "/api/business/v1/cards/card-1/void",
            payload = CanonicalValue.Obj(mapOf("reason" to CanonicalValue.Text("synthetic"))),
            deadline = Instant.now().plusSeconds(DEADLINE_SECONDS),
            fenceTargets = grant.fencesFor(context),
        )
    }

    fun admit(command: WriteAdmissionCommand): WriteAdmissionOutcome {
        provision(command)
        return assembly.store.admit(command)
    }

    private fun provision(command: WriteAdmissionCommand) =
        assembly.store.provisionFences(command.fenceTargets.map(digests::fenceKey))

    /** The write of [bearer]'s holder with [retryKey], sent through [writes] as a resource route sends it. */
    fun write(
        writes: RecordedWrites,
        bearer: String,
        retryKey: String,
    ): SettledWriteExecutionOutcome.Committed = writes.committed(command(verified(bearer), retryKey).also(::provision))

    fun writes() = RecordedWrites(assembly.store, authority, DATASOURCE, WORKSPACE)

    fun admitted(command: WriteAdmissionCommand) = admit(command).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

    fun disclosure(
        command: WriteAdmissionCommand,
        decisionId: UUID,
    ): LiveAuthorityVerdict = authority.requireDisclosureAllowed(command.authority, decisionId)

    fun provenance(where: String = "TRUE"): Long = people.count("oauth_write_provenance", where)

    fun admissions(): Long = people.rig.count("public.write_admissions")

    /** Lets the recovery worker settle the waiting writes and finish the transitions behind them. */
    fun settleWrites() {
        people.rig.bed.migrator
            .update("UPDATE public.write_recovery_work SET next_attempt_at = clock_timestamp() - INTERVAL '1 second'")
        people.rig.bed.recovery.runtime
            .tick()
    }

    companion object {
        private const val DATASOURCE = "ds-1"
        private val WORKSPACE = UUID(0, 7)
        private const val DEADLINE_SECONDS = 30L

        fun use(
            world: BusinessDelegationWorld,
            block: (BusinessWriteRig) -> Unit,
        ) = world.rig.bed.withOauthWrites(BusinessOauthFacade::provenanceHook) { assembly ->
            assembly.adapters.bindBusinessWrites {
                BusinessOauthFacade.writeAuthority(world.people.replicaA.spec, assembly.factory, it)
            }
            block(BusinessWriteRig(world, assembly))
        }
    }
}
