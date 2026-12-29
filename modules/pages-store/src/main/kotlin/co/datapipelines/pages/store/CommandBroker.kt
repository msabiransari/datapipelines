package co.datapipelines.pages.store

import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/** The helper resolves the entire request before any caller can touch a source. */
internal class CommandBroker(
    private val coordinator: PermitCoordinator,
    private val probe: DrainProbe,
) {
    fun handle(message: Map<String, Any?>): Map<String, Any?> {
        val operation = UUID.fromString(message["operation_id"] as String)
        val incarnation = (message["incarnation_id"] as String).also { require(it.isNotBlank()) }
        val grants =
            try {
                dispatch(message, operation, incarnation)
            } catch (_: ObserverBusy) {
                return mapOf("status" to "busy")
            }
        return mapOf("status" to "ok", "grants" to grants.map { it.toMap() })
    }

    private fun dispatch(
        message: Map<String, Any?>,
        operation: UUID,
        incarnation: String,
    ): List<PermitGrant> =
        when (message["action"]) {
            "acquire-command" -> {
                acquire(message, operation, incarnation)
            }

            "release-operation" -> {
                releaseIfIdle(message["system_identifier"] as String, operation, incarnation)
                emptyList()
            }

            else -> {
                throw StoreRefusal(StoreFailure.UNAVAILABLE)
            }
        }

    private class ObserverBusy : IllegalStateException()

    @Suppress("TooGenericExceptionCaught") // Any failed transaction must undo earlier charges before propagating the failure.
    private fun acquire(
        message: Map<String, Any?>,
        operation: UUID,
        incarnation: String,
    ): List<PermitGrant> {
        val kind = PermitKind.valueOf(message["kind"] as String)
        require(kind == PermitKind.CLI || kind == PermitKind.STREAMED_BASE)
        val targets = message["targets"] as List<*>
        val sources =
            targets.map {
                val target = it as Map<*, *>
                val source = coordinator.sourceOf(target["target"] as String)
                require(target["system_identifier"] == null || target["system_identifier"] == source)
                source
            }
        val bases =
            sources
                .filterIndexed { index, _ ->
                    kind == PermitKind.STREAMED_BASE || (targets[index] as Map<*, *>)["kind"] == PermitKind.STREAMED_BASE.name
                }.toSet()
        if (incarnation.startsWith(OBSERVER)) {
            require(bases.isEmpty() && sources.size == 1)
            val state = coordinator.read(sources.single())
            val used = state.activeGrants.sumOf { it.cliConnections }
            if (used >= requireNotNull(state.reservation).cliAllowance && state.activeGrants.none { it.operationId == operation }) {
                return emptyList()
            }
        }
        val existing =
            sources
                .distinct()
                .filter { source ->
                    coordinator.read(source).activeGrants.any { it.operationId == operation && it.incarnationId == incarnation }
                }.toSet()
        val acquired = mutableMapOf<String, PermitGrant>()
        try {
            sources.distinct().sorted().forEach { source ->
                val charge = if (source in bases) PermitKind.STREAMED_BASE else PermitKind.CLI
                val grant = grant(source, charge, operation, incarnation)
                acquired[source] = grant
            }
        } catch (failure: Exception) {
            (acquired.keys - existing).forEach { releaseIfIdle(it, operation, incarnation) }
            throw failure
        }
        return sources.map(acquired::getValue)
    }

    private fun grant(
        source: String,
        kind: PermitKind,
        operation: UUID,
        incarnation: String,
    ): PermitGrant {
        val state = coordinator.read(source)
        val reservation = requireNotNull(state.reservation)
        val prior = state.activeGrants.singleOrNull { it.operationId == operation && it.incarnationId == incarnation }
        if (prior != null) {
            require(prior.kind == kind)
            return prior
        }
        val busy = state.activeGrants.sumOf { it.cliConnections } >= reservation.cliAllowance
        if (busy && !incarnation.startsWith(OBSERVER) && state.activeGrants.any { it.incarnationId.startsWith(OBSERVER) }) {
            throw ObserverBusy()
        }
        return if (kind == PermitKind.CLI) {
            coordinator.acquireCli(source, operation, incarnation)
        } else {
            coordinator.acquireStreamedBase(source, operation, incarnation)
        }
    }

    private fun releaseIfIdle(
        source: String,
        operation: UUID,
        incarnation: String,
    ) {
        val grant =
            coordinator.read(source).activeGrants.singleOrNull {
                it.operationId == operation && it.incarnationId == incarnation && it.kind in setOf(PermitKind.CLI, PermitKind.STREAMED_BASE)
            } ?: return
        if (probe.configured(source)) verifyDrain(source, operation, grant)
        coordinator.releaseOperation(source, operation, incarnation)
    }

    private fun verifyDrain(
        source: String,
        operation: UUID,
        grant: PermitGrant,
    ) {
        val drain = reserveProbe(source, operation)
        try {
            val until = System.nanoTime() + Duration.ofSeconds(2).toNanos()
            while (!probe.drained(grant, "dp-pages-cli-", drain.operationId)) {
                if (System.nanoTime() >= until) throw StoreRefusal(StoreFailure.UNAVAILABLE)
                Thread.sleep(POLL_MS)
            }
        } finally {
            coordinator.release(source, drain.grantId)
        }
    }

    private fun reserveProbe(
        source: String,
        operation: UUID,
    ): PermitGrant {
        val until = System.nanoTime() + Duration.ofSeconds(2).toNanos()
        while (true) {
            try {
                return coordinator.acquireDrainProbe(source, UUID.randomUUID(), "cli-drain-$operation")
            } catch (failure: StoreRefusal) {
                val occupied = coordinator.read(source).activeGrants.any { it.kind == PermitKind.DRAIN_PROBE }
                if (!occupied || System.nanoTime() >= until) throw failure
                Thread.sleep(POLL_MS)
            }
        }
    }

    companion object {
        private const val POLL_MS = 50L
        private val EXCHANGE_TIMEOUT = Duration.ofSeconds(10)
        const val OBSERVER = "wal-observe-"

        fun observer(
            socket: Path,
            source: PhysicalSource,
            operation: UUID,
            incarnation: String,
        ): Boolean {
            val target = SourceAlias.of(source.endpoint.host, source.endpoint.port)
            val targets = listOf(mapOf("target" to target, "system_identifier" to source.systemIdentifier))
            return request(socket, operation, incarnation, PermitKind.CLI, targets).isNotEmpty()
        }

        fun request(
            socket: Path,
            operation: UUID,
            incarnation: String,
            kind: PermitKind,
            targets: List<Map<String, String?>>,
        ): List<PermitGrant> {
            val message =
                mapOf(
                    "action" to "acquire-command",
                    "operation_id" to operation.toString(),
                    "incarnation_id" to incarnation,
                    "kind" to kind.name,
                    "targets" to targets,
                )
            val reply = retry(socket, message, incarnation)
            val grants = reply["grants"] as List<*>
            require(grants.size == targets.size || (incarnation.startsWith(OBSERVER) && grants.isEmpty()))
            return grants.map { PermitGrant.fromMap(it as Map<*, *>) }
        }

        fun release(
            socket: Path,
            source: String,
            operation: UUID,
            incarnation: String,
        ) {
            val message =
                mapOf(
                    "action" to "release-operation",
                    "operation_id" to operation.toString(),
                    "incarnation_id" to incarnation,
                    "system_identifier" to source,
                )
            try {
                exchange(socket, message)
            } catch (_: java.io.IOException) {
                exchange(socket, message)
            }
        }

        private fun retry(
            socket: Path,
            message: Map<String, Any?>,
            incarnation: String,
        ): Map<String, Any?> {
            val until = System.nanoTime() + Duration.ofSeconds(2).toNanos()
            while (true) {
                val reply =
                    try {
                        PermitSocketServer.requestGrant(socket, message, EXCHANGE_TIMEOUT)
                    } catch (_: java.io.IOException) {
                        return exchange(socket, message)
                    }
                if (reply["status"] == "ok") return reply
                if (reply["status"] != "busy" || incarnation.startsWith(OBSERVER) || System.nanoTime() >= until) {
                    throw StoreRefusal(StoreFailure.UNAVAILABLE)
                }
                Thread.sleep(POLL_MS)
            }
        }

        private fun exchange(
            socket: Path,
            message: Map<String, Any?>,
        ): Map<String, Any?> {
            val reply = PermitSocketServer.requestGrant(socket, message, EXCHANGE_TIMEOUT)
            if (reply["status"] != "ok") throw StoreRefusal(StoreFailure.UNAVAILABLE)
            return reply
        }
    }
}
