package co.datapipelines.pages.store

import org.postgresql.ds.PGSimpleDataSource
import java.sql.Connection
import java.time.Duration
import java.util.UUID

/** Turns one receiver request into the single grant its observed start is entitled to. */
internal class ReceiverGrants(
    private val coordinator: PermitCoordinator,
    private val runtime: ReceiverRuntime,
    private val probe: DrainProbe,
    private val settle: Duration = Duration.ofSeconds(SETTLE_SECONDS),
) {
    fun grant(request: Map<String, Any?>): PermitGrant {
        val source = source(request)
        val start = UUID.fromString(requireNotNull(request["start_uuid"] as? String))
        val current = observe(source, start)
        return coordinator.acquireReceiver(
            systemIdentifier = source,
            startUuid = start,
            hostOrPod = current.podOrHost,
            containerId = current.containerId,
            containerStartedAt = current.startedAt,
            predecessorTerminated = { runtime.ended(it, current) },
            verifySenderDrained = { prior -> probe.drained(prior, DrainProbe.RECEIVER_TAG, start) },
            verifyObserverDrained = { orphan -> probe.drained(orphan, "dp-pages-cli-", start) },
        )
    }

    /** A receiver knows only the network name it was given. The reservation says which physical source that is. */
    private fun source(request: Map<String, Any?>): String {
        (request["system_identifier"] as? String)?.let { return it }
        return coordinator.sourceOf(requireNotNull(request["target"] as? String))
    }

    /** The runtime reports a fresh start with a short lag. A start it still shows as the predecessor is not running yet. */
    private fun observe(
        source: String,
        start: UUID,
    ): ReceiverStart {
        val prior = coordinator.read(source).activeGrants.firstOrNull { it.kind == PermitKind.RECEIVER && it.operationId != start }
        val until = System.nanoTime() + settle.toNanos()
        while (true) {
            val seen = runCatching { runtime.current() }
            val current = seen.getOrNull()
            val fresh = current != null && (prior == null || !sameStart(prior, current))
            if (fresh || System.nanoTime() >= until) return seen.getOrThrow()
            Thread.sleep(POLL_MS)
        }
    }

    private fun sameStart(
        prior: PermitGrant,
        current: ReceiverStart,
    ) = prior.containerId == current.containerId && prior.containerStartedAt == current.startedAt

    private companion object {
        const val SETTLE_SECONDS = 5L
        const val POLL_MS = 250L
    }
}

/**
 * Proves on the source itself that a predecessor's tagged senders are gone. Anything short of that proof, including a
 * probe that is not configured, keeps the predecessor charged.
 */
internal class DrainProbe(
    private val env: Map<String, String>,
) {
    fun configured(source: String): Boolean {
        val scoped = "DP_PAGES_DRAIN_PROBE_${source}_"
        return env.keys.any { key -> key.startsWith(scoped) || DEFAULT_FIELDS.any { key == "DP_PAGES_DRAIN_PROBE_$it" } }
    }

    fun drained(
        prior: PermitGrant,
        tag: String,
        probeId: UUID = prior.operationId,
    ): Boolean =
        try {
            endpoint(prior.systemIdentifier, probeId)?.connection?.use { observe(it, prior, tag) } == true
        } catch (_: Exception) {
            false
        }

    /** One default endpoint, and a named one for each further physical source of the same receiver. */
    private fun endpoint(
        source: String,
        probeId: UUID,
    ): PGSimpleDataSource? {
        val scoped = "DP_PAGES_DRAIN_PROBE_${source}_"
        val prefix = if (env["${scoped}HOST"].isNullOrBlank()) "DP_PAGES_DRAIN_PROBE_" else scoped

        fun value(name: String) = env[prefix + name]?.takeIf { it.isNotBlank() }
        val host = value("HOST")
        val port = value("PORT")?.toIntOrNull()
        val database = value("DB")
        val login = value("USER")
        val secret = value("PASSWORD")
        if (listOf(host, port, database, login, secret).any { it == null }) return null
        return PGSimpleDataSource().apply {
            serverNames = arrayOf(host)
            portNumbers = intArrayOf(requireNotNull(port))
            databaseName = database
            user = login
            password = secret
            applicationName = "dp-pages-drain-$probeId"
            targetServerType = "primary"
            connectTimeout = TIMEOUT_SECONDS
            socketTimeout = TIMEOUT_SECONDS
        }
    }

    /** An unprivileged login sees sessions without their tag, so a count from one would prove nothing. */
    private fun observe(
        db: Connection,
        prior: PermitGrant,
        tag: String,
    ): Boolean =
        db.prepareStatement(STATE).use { query ->
            query.setString(1, "$tag${prior.operationId}")
            query.executeQuery().use { row ->
                row.next() && row.getString("source") == prior.systemIdentifier && row.getBoolean("sees_all") &&
                    row.getLong("sessions") == 0L
            }
        }

    companion object {
        /** Prefix of the tag every receiver session carries. The rest is the start that was granted. */
        const val RECEIVER_TAG = "dp-pages-wal-"
        private val DEFAULT_FIELDS = setOf("HOST", "PORT", "DB", "USER", "PASSWORD")
        private const val TIMEOUT_SECONDS = 5
        private const val STATE =
            "SELECT (SELECT system_identifier::text FROM pg_catalog.pg_control_system()) AS source, " +
                "pg_catalog.pg_has_role(current_user, 'pg_read_all_stats', 'USAGE') AS sees_all, " +
                "(SELECT count(*) FROM pg_catalog.pg_stat_activity WHERE application_name = ?) AS sessions"
    }
}
