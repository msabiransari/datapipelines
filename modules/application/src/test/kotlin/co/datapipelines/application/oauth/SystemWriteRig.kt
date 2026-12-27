package co.datapipelines.application.oauth

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.WriteAdmissionFixtureFactory
import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.transition.TransitionFixture
import co.datapipelines.auth.ManagementMfaMode
import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.authorization.SystemOperation
import co.datapipelines.authorization.SystemWriteTarget
import co.datapipelines.authorization.SystemWriteTargetResolver
import co.datapipelines.authorization.VerifiedSystemGrant
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteChannel
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.transaction.PlatformTransactionManager
import java.time.Instant
import java.util.UUID
import java.util.function.Supplier

/**
 * The shipped write admission over [world]'s grants (#1239 §A.4): the real store and transaction manager, the System
 * adapter and its provenance hook, on the one metadata connection. Only the serving registry is scripted, in [target].
 */
internal class SystemWriteRig(
    val world: SystemOauthWorld,
    /** Whether the application that verifies and admits here requires an authenticator (#1417); the shipped default does. */
    mode: ManagementMfaMode = ManagementMfaMode.REQUIRED,
) : AutoCloseable {
    private val factory = world.fixture.runtimeFactory
    private val spec = world.specOver(world.fixture.jdbc, world.fixture.txManager, mode = mode)

    /** What the serving registry says the operation writes to. */
    @Volatile var target: SystemWriteTarget? = SystemWriteTarget(world.workspace, DATASOURCE)

    /** Runs last inside the admission's transaction. */
    @Volatile var onAdmitted: WriteAdmissionHook = WriteAdmissionHook.NOOP
    val verifier = SystemOauthFacade.grantVerifier(spec)
    val authority: LiveWriteAuthority = SystemOauthFacade.writeAuthority(spec, factory, SystemWriteTargetResolver { _, _, _, _ -> target })
    private val context =
        AnnotationConfigApplicationContext().apply {
            register(TransitionFixture.TxConfig::class.java)
            registerBean("metadataTransactionManager", PlatformTransactionManager::class.java, Supplier { world.fixture.txManager })
            registerBean(
                WriteAdmissionStore::class.java,
                Supplier {
                    val hook =
                        world.fixture.hook
                            .then(SystemOauthFacade.provenanceHook(factory))
                            .then { onAdmitted.onAdmitted(it) }
                    WriteAdmissionFixtureFactory.createStore(factory, authority, hook)
                },
            )
            refresh()
        }
    val store: WriteAdmissionStore = context.getBean(WriteAdmissionStore::class.java)

    fun operation(resourceWorkspaceId: UUID = world.workspace) =
        SystemOperation("dashboard.op", 1, ACTION, "dashboard-1", 1, WriteChannel.REST, resourceWorkspaceId, DATASOURCE, "policy", 1)

    fun verified(
        bearer: String,
        operation: SystemOperation = operation(),
    ): VerifiedSystemGrant {
        val verdict = verifier.verify(bearer, SystemOauthWorld.RESOURCE, operation.target, operation.action)
        check(verdict is SystemGrantVerdict.Active) { "expected a live grant, got $verdict" }
        return verdict.grant
    }

    /** The command a resource route builds from a verified grant. */
    fun command(
        grant: VerifiedSystemGrant,
        retryKey: String,
        operation: SystemOperation = operation(),
    ): WriteAdmissionCommand {
        val context = requireNotNull(grant.contextFor(operation))
        return WriteAdmissionCommand(
            authority = context,
            retryKey = retryKey,
            method = "PUT",
            concreteTarget = "/dashboards/1",
            payload = CanonicalValue.Obj(mapOf("title" to CanonicalValue.Text("synthetic"))),
            deadline = Instant.now().plusSeconds(DEADLINE_SECONDS),
            fenceTargets = grant.fencesFor(context),
        )
    }

    fun admit(command: WriteAdmissionCommand): WriteAdmissionOutcome {
        provision(command)
        return store.admit(command)
    }

    private fun provision(command: WriteAdmissionCommand) = store.provisionFences(command.fenceTargets.map(factory.digests::fenceKey))

    /** The write of [bearer]'s holder with [retryKey], sent through [writes] as a resource route sends it. */
    fun write(
        writes: RecordedWrites,
        bearer: String,
        retryKey: String,
    ): SettledWriteExecutionOutcome.Committed = writes.committed(command(verified(bearer), retryKey).also(::provision))

    fun writes() = RecordedWrites(store, authority, DATASOURCE, world.workspace)

    override fun close() = context.close()

    companion object {
        const val ACTION = SystemOauthWorld.WRITE
        const val DATASOURCE = "warehouse"
        private const val DEADLINE_SECONDS = 30L

        fun use(block: (SystemWriteRig) -> Unit) = SystemOauthWorld().use { world -> SystemWriteRig(world).use(block) }
    }
}
