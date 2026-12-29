package co.datapipelines.pages.store

import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.WitnessLocation
import java.util.UUID

/**
 * The live permits of one operator command. A source is resolved and charged from the deployment's own records before
 * any connection opens on it, and the charge is returned only after the command can open no further session. A process
 * that dies keeps its charge, because nothing has proved that its sessions are gone.
 */
internal class SourceGrants(
    private val store: PermitControlStore,
    val operation: UUID = UUID.randomUUID(),
) : AutoCloseable {
    private val coordinator = PermitCoordinator(store)
    private val incarnation = "cli-${ProcessHandle.current().pid()}-${UUID.randomUUID()}"
    private val charged = linkedMapOf<String, PermitKind>()
    private val sources = mutableMapOf<String, String>()

    /** Carried by every session of this command from connection startup, so a drain probe can identify them. */
    val application = "dp-pages-cli-$operation"

    /** Ordinary SQL only: one connection at a time on each source. */
    fun admitOrdinary(
        targets: Collection<WitnessLocation.Postgres>,
        bindings: Collection<BindingTuple>,
    ) = admit(targets, bindings, PermitKind.CLI)

    /** A base capture takes its ordinary session, both base connections and both senders in one decision per source. */
    fun admitStreamedBase(
        targets: Collection<WitnessLocation.Postgres>,
        bindings: Collection<BindingTuple>,
    ) = admit(targets, bindings, PermitKind.STREAMED_BASE)

    /** The physical identity this command was charged for. A target without a live charge is never contacted. */
    fun source(target: WitnessLocation.Postgres): String =
        sources[alias(target)]?.takeIf { it in charged } ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)

    private fun admit(
        targets: Collection<WitnessLocation.Postgres>,
        bindings: Collection<BindingTuple>,
        kind: PermitKind,
    ) {
        val provisioned = provisionedAliases()
        targets.forEach { sources[alias(it)] = resolve(it, bindings, provisioned) }
        // One order for every command, so two commands that touch the same sources cannot hold one each and stall.
        targets.map { sources.getValue(alias(it)) }.distinct().sorted().forEach { source ->
            if (source !in charged) charge(source, kind)
        }
    }

    private fun charge(
        source: String,
        kind: PermitKind,
    ) {
        charged[source] = kind
        try {
            acquire(source, kind)
        } catch (refusal: StoreRefusal) {
            throw refusal
        } catch (_: Exception) {
            // The reply was lost, not refused. The same identity reads its own committed grant back.
            acquire(source, kind)
        }
    }

    private fun acquire(
        source: String,
        kind: PermitKind,
    ) = when (kind) {
        PermitKind.STREAMED_BASE -> coordinator.acquireStreamedBase(source, operation, incarnation)
        else -> coordinator.acquireCli(source, operation, incarnation)
    }

    private fun provisionedAliases(): Map<String, Set<String>> =
        store
            .sources()
            .mapNotNull { store.readLatest(it).reservation }
            .flatMap { reservation -> reservation.allowedAliases.map { it to reservation.systemIdentifier } }
            .groupBy({ it.first }, { it.second })
            .mapValues { it.value.toSet() }

    private fun resolve(
        target: WitnessLocation.Postgres,
        bindings: Collection<BindingTuple>,
        provisioned: Map<String, Set<String>>,
    ): String {
        val alias = alias(target)
        val reserved = bindings.filter { alias(it.target.server) == alias }.map { it.target.systemIdentifier }
        return (reserved + provisioned[alias].orEmpty()).distinct().singleOrNull() ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
    }

    private fun alias(target: WitnessLocation.Postgres): String = SourceAlias.of(target.host, target.port)

    /** A charge that cannot be returned stays recorded. The operator then releases it with the permit helper. */
    override fun close() {
        charged.keys.forEach { source -> runCatching { coordinator.releaseOperation(source, operation, incarnation) } }
        charged.clear()
        store.close()
    }

    companion object {
        fun open(environment: Map<String, String>): SourceGrants =
            try {
                SourceGrants(PermitControl.open(environment))
            } catch (_: Exception) {
                throw StoreRefusal(StoreFailure.UNAVAILABLE)
            }
    }
}
