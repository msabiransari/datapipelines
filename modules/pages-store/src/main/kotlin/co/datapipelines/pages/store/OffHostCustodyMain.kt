package co.datapipelines.pages.store

import co.datapipelines.pages.witness.DirectoryCustodyClosure
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessUnavailableException
import java.nio.file.Path
import java.util.UUID
import kotlin.system.exitProcess

/**
 * Custodian entrypoint for off-host directory witness captures and `admission/<installation>/<witness>/`
 * interval history (`A3` & Section E `E-12`), usable from separate processes in P4 tests and P9/P11 runbooks.
 */
object OffHostCustodyMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val status = execute(args, System.out::println, System.err::println)
        if (status != 0) exitProcess(status)
    }

    internal fun execute(
        args: Array<String>,
        out: (String) -> Unit,
        err: (String) -> Unit,
    ): Int {
        if (args.isEmpty()) {
            err("""{"code":"page.unavailable"}""")
            return 2
        }
        return try {
            val cmd = args.first()
            val opts = parse(args.drop(1))
            val identity = WitnessIdentity(UUID.fromString(opts.req("--installation")), UUID.fromString(opts.req("--witness")))
            out(if (cmd == "record-cutover") recordCutover(identity, opts) else interval(cmd, identity, opts))
            0
        } catch (refusal: StoreRefusal) {
            err(refusal.envelope())
            1
        } catch (_: Exception) {
            err("""{"code":"page.recovery_hold"}""")
            1
        }
    }

    private fun interval(
        command: String,
        identity: WitnessIdentity,
        opts: Map<String, String>,
    ): String {
        val offHost = Path.of(opts.req("--off-host-root"))
        return when (command) {
            "open-interval" -> openInterval(offHost, identity, opts)
            "close-interval" -> closeInterval(offHost, identity, opts)
            "read-admission" -> readAdmission(offHost, identity)
            "reinstate-prefix" -> reinstatePrefix(offHost, identity, opts)
            else -> throw StoreRefusal(StoreFailure.UNAVAILABLE)
        }
    }

    /**
     * Upgrades a directory witness that was enrolled before recovery reports existed. Enrollment writes the same pin for
     * a new installation. A repeat answers the pin already recorded, even after the head moved on.
     */
    private fun recordCutover(
        identity: WitnessIdentity,
        opts: Map<String, String>,
    ): String {
        val root = Path.of(opts.req("--witness-root"))
        val extension = DirectoryCustodyExtension(root, identity)
        val held =
            try {
                extension.readCutover()
            } catch (_: WitnessUnavailableException) {
                null // The write below reads the file again and refuses one that is present but unreadable.
            }
        val pin = held ?: extension.writeCutoverOnce(DirectoryWitness(root, identity).read().head)
        return WitnessCoordinates
            .encode(mapOf("cutover_sequence" to pin.sequence, "cutover_digest" to pin.digest))
            .decodeToString()
    }

    private fun openInterval(
        offHost: Path,
        identity: WitnessIdentity,
        opts: Map<String, String>,
    ): String {
        val history = DirectoryCustodyClosure.readIntervalHistory(offHost, identity)
        val nextId = opts["--interval-id"]?.toLong() ?: ((history.lastOrNull()?.intervalId ?: 0L) + 1L)
        val rec = DirectoryCustodyClosure.appendIntervalEvent(offHost, identity, nextId, "open", history.lastOrNull()?.eventDigest)
        return WitnessCoordinates
            .encode(
                mapOf(
                    "interval_id" to rec.intervalId,
                    "event" to rec.event,
                    "event_digest" to rec.eventDigest,
                ),
            ).decodeToString()
    }

    private fun closeInterval(
        offHost: Path,
        identity: WitnessIdentity,
        opts: Map<String, String>,
    ): String {
        val history = DirectoryCustodyClosure.readIntervalHistory(offHost, identity)
        val last = history.lastOrNull() ?: throw StoreRefusal(StoreFailure.HOLD)
        val captureId = opts.req("--capture-id")
        val captureDir = offHost.resolve("captures").resolve(captureId)
        val closure =
            DirectoryCustodyClosure.capture(
                Path.of(opts.req("--witness-root")),
                identity,
                captureDir,
                opts.req("--exclusion-record"),
            )
        val rec =
            DirectoryCustodyClosure.appendIntervalEvent(
                offHost,
                identity,
                last.intervalId,
                "close",
                last.eventDigest,
                captureRef = captureId,
                headDigest = closure.head.digest,
                extensionSetSha256 = closure.extensionSetSha256,
            )
        return WitnessCoordinates
            .encode(
                mapOf(
                    "interval_id" to rec.intervalId,
                    "capture_id" to captureId,
                    "head_digest" to closure.head.digest,
                    "sequence" to closure.head.sequence,
                    "extension_set_sha256" to closure.extensionSetSha256,
                ),
            ).decodeToString()
    }

    private fun readAdmission(
        offHost: Path,
        identity: WitnessIdentity,
    ): String {
        val history = DirectoryCustodyClosure.readIntervalHistory(offHost, identity)
        val last = history.lastOrNull()
        return WitnessCoordinates
            .encode(
                mapOf(
                    "count" to history.size.toLong(),
                    "last_interval" to last?.intervalId,
                    "last_event" to last?.event,
                    "last_capture" to last?.captureRef,
                ),
            ).decodeToString()
    }

    private fun reinstatePrefix(
        offHost: Path,
        identity: WitnessIdentity,
        opts: Map<String, String>,
    ): String {
        val captureId = opts.req("--capture-id")
        val captureDir = offHost.resolve("captures").resolve(captureId)
        val closure = DirectoryCustodyClosure.verifyCapture(captureDir, identity)
        val isFinal = DirectoryCustodyClosure.provesLastIntervalClosed(offHost, identity, closure, captureId)
        val exclusionOk = opts["--exclusion-proof"] == "uninterrupted"
        val copied =
            DirectoryCustodyClosure.reinstateOrVerifyDescendant(
                Path.of(opts.req("--witness-root")),
                identity,
                captureDir,
                lastIntervalFinal = isFinal,
                uninterruptedExclusion = exclusionOk,
                nextEpoch = opts["--next-epoch"]?.toLong(),
            )
        return WitnessCoordinates
            .encode(
                mapOf(
                    "copied" to copied,
                    "sequence" to closure.head.sequence,
                    "fence" to closure.head.fence,
                    "digest" to closure.head.digest,
                ),
            ).decodeToString()
    }

    private fun parse(args: List<String>): Map<String, String> {
        require(args.size % 2 == 0)
        return args.chunked(2).associate { it[0] to it[1] }
    }

    private fun Map<String, String>.req(key: String): String =
        this[key]?.takeIf { it.isNotBlank() } ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
}
