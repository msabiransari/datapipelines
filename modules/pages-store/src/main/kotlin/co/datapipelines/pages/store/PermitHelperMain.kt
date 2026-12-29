package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
import java.nio.file.Path
import java.util.UUID
import kotlin.system.exitProcess

/**
 * Separate deployment executable (`bin/dp-pages-permit-helper`) outside the public `dp-pages-store` CLI grammar (`A2`).
 * Owns capacity reservation provisioning, CLI/streamed-base/drain-probe grants, and persistent receiver socket serving
 * with own-Pod Kubernetes API inspection (Helm) or Docker inspection (Compose) + WAL-sender drain verification.
 */
object PermitHelperMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val status = execute(args, System.getenv(), System.out::println, System.err::println)
        if (status != 0) exitProcess(status)
    }

    internal fun execute(
        args: Array<String>,
        env: Map<String, String>,
        out: (String) -> Unit,
        err: (String) -> Unit,
    ): Int {
        if (args.isEmpty()) {
            err("""{"code":"page.unavailable"}""")
            return 2
        }
        return try {
            PermitControl.open(env).use { s ->
                val coord = PermitCoordinator(s)
                val reply = dispatch(args.first(), parseOptions(args.drop(1)), env, coord)
                out(reply)
                0
            }
        } catch (refusal: StoreRefusal) {
            err(refusal.envelope())
            1
        } catch (_: Exception) {
            err("""{"code":"page.unavailable"}""")
            1
        }
    }

    private fun dispatch(
        cmd: String,
        opts: Map<String, String>,
        env: Map<String, String>,
        coord: PermitCoordinator,
    ): String =
        when (cmd) {
            "provision-reservation" -> {
                val res =
                    SourceReservation(
                        systemIdentifier = opts.req("--system-identifier"),
                        generation = opts.req("--generation").toLong(),
                        usableConnections = opts.req("--usable-connections").toInt(),
                        usableWalSenders = opts.req("--usable-wal-senders").toInt(),
                        runtimeAllowance = opts.req("--runtime-allowance").toInt(),
                        cliAllowance = opts.req("--cli-allowance").toInt(),
                        allowedAliases = opts["--allowed-aliases"]?.split(',').orEmpty(),
                    )
                WitnessCoordinates.encode(coord.provision(res).toMap()).decodeToString()
            }

            "read-reservation" -> {
                val state = coord.read(opts.req("--system-identifier"))
                WitnessCoordinates.encode(state.toMap()).decodeToString()
            }

            "acquire-cli" -> {
                val grant =
                    coord.acquireCli(
                        systemIdentifier = opts.req("--system-identifier"),
                        operationId = UUID.fromString(opts.req("--operation-id")),
                        incarnationId = opts.req("--incarnation-id"),
                        connections = opts["--connections"]?.toInt() ?: 1,
                    )
                WitnessCoordinates.encode(grant.toMap()).decodeToString()
            }

            "acquire-streamed-base" -> {
                val grant =
                    coord.acquireStreamedBase(
                        systemIdentifier = opts.req("--system-identifier"),
                        operationId = UUID.fromString(opts.req("--operation-id")),
                        incarnationId = opts.req("--incarnation-id"),
                        cliConnections = opts["--cli-connections"]?.toInt() ?: 1,
                    )
                WitnessCoordinates.encode(grant.toMap()).decodeToString()
            }

            "acquire-drain-probe" -> {
                val grant =
                    coord.acquireDrainProbe(
                        systemIdentifier = opts.req("--system-identifier"),
                        operationId = UUID.fromString(opts.req("--operation-id")),
                        incarnationId = opts.req("--incarnation-id"),
                    )
                WitnessCoordinates.encode(grant.toMap()).decodeToString()
            }

            "release" -> {
                val released = coord.release(opts.req("--system-identifier"), UUID.fromString(opts.req("--grant-id")))
                WitnessCoordinates.encode(mapOf("released" to released)).decodeToString()
            }

            "serve-receiver" -> {
                serveReceiver(opts, env, coord)
                WitnessCoordinates.encode(mapOf("stopped" to true)).decodeToString()
            }

            else -> {
                throw StoreRefusal(StoreFailure.UNAVAILABLE)
            }
        }

    private fun serveReceiver(
        opts: Map<String, String>,
        env: Map<String, String>,
        coord: PermitCoordinator,
    ) {
        val maxRequests = opts["--max-requests"]?.toIntOrNull()
        val probe = DrainProbe(env)
        val commands = CommandBroker(coord, probe)
        val receivers by lazy { ReceiverGrants(coord, ReceiverRuntime.from(env), probe) }
        var served = 0
        PermitSocketServer(Path.of(opts.req("--socket")), opts.req("--allowed-user"), opts["--socket-group"]) { req ->
            if ("action" in req) commands.handle(req) else mapOf("status" to "ok", "grant" to receivers.grant(req).toMap())
        }.use { server ->
            while (!Thread.currentThread().isInterrupted) {
                server.serveOne()
                served++
                if (maxRequests != null && served >= maxRequests) break
            }
        }
    }

    private fun parseOptions(args: List<String>): Map<String, String> {
        require(args.size % 2 == 0)
        return args.chunked(2).associate { it[0] to it[1] }
    }

    private fun Map<String, String>.req(key: String): String =
        this[key]?.takeIf { it.isNotBlank() } ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
}
