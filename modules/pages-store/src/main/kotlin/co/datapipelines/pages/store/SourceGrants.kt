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
    private val socket: java.nio.file.Path,
    val operation: UUID = UUID.randomUUID(),
) : AutoCloseable {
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

    /** The physical identity this command was charged for. A target without a live charge is never contacted. */
    fun source(target: WitnessLocation.Postgres): String =
        sources[alias(target)]?.takeIf { it in charged } ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)

    fun admitCapture(
        bases: Collection<WitnessLocation.Postgres>,
        ordinary: Collection<WitnessLocation.Postgres>,
        bindings: Collection<BindingTuple>,
    ) = admit(bases + ordinary, bindings, PermitKind.CLI, bases)

    private fun admit(
        targets: Collection<WitnessLocation.Postgres>,
        bindings: Collection<BindingTuple>,
        kind: PermitKind,
        bases: Collection<WitnessLocation.Postgres> = emptyList(),
    ) {
        val remaining =
            targets.distinctBy(::alias).filter { target ->
                val existing = sources[alias(target)]
                if (existing != null) {
                    require(charged[existing] == kind || charged[existing] == PermitKind.STREAMED_BASE)
                    val expected = bindings.filter { alias(it.target.server) == alias(target) }
                    require(expected.all { it.target.systemIdentifier == existing })
                }
                existing == null
            }
        if (remaining.isEmpty()) return
        val requests =
            remaining.map { target ->
                val name = alias(target)
                val expected = bindings.filter { alias(it.target.server) == name }.map { it.target.systemIdentifier }.distinct()
                require(expected.size <= 1)
                val requested = if (bases.any { alias(it) == name }) PermitKind.STREAMED_BASE else kind
                mapOf("target" to name, "system_identifier" to expected.singleOrNull(), "kind" to requested.name)
            }
        val grants = CommandBroker.request(socket, operation, incarnation, kind, requests)
        requests.zip(grants).forEach { (request, grant) ->
            val source = grant.systemIdentifier
            require(grant.operationId == operation && grant.incarnationId == incarnation)
            require(grant.kind.name == request["kind"] || grant.kind == PermitKind.STREAMED_BASE)
            require(grant.systemIdentifier.isNotBlank() && grant.generation > 0L)
            require(request["system_identifier"] == null || request["system_identifier"] == source)
            charged[source] = grant.kind
            sources[requireNotNull(request["target"])] = source
        }
    }

    private fun alias(target: WitnessLocation.Postgres): String = SourceAlias.of(target.host, target.port)

    /** A charge that cannot be returned stays recorded. The operator then releases it with the permit helper. */
    override fun close() {
        charged.keys.forEach { source -> runCatching { CommandBroker.release(socket, source, operation, incarnation) } }
        charged.clear()
    }

    companion object {
        fun open(environment: Map<String, String>): SourceGrants =
            try {
                SourceGrants(
                    java.nio.file.Path
                        .of(environment.getValue("DP_PAGES_PERMIT_SOCKET").also { require(it.isNotBlank()) }),
                )
            } catch (_: Exception) {
                throw StoreRefusal(StoreFailure.UNAVAILABLE)
            }
    }
}
