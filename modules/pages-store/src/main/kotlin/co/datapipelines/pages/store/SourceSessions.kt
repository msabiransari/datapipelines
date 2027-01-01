package co.datapipelines.pages.store

import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.WitnessLocation
import org.postgresql.ds.PGSimpleDataSource
import java.sql.Connection
import java.time.Duration

/**
 * Every ordinary SQL session an operator command opens on a physical source, one at a time and always bounded. Each one
 * is covered by a live grant of that source and carries the command's tag from connection startup. The grants go back
 * when the command closes this, after its last physical session.
 */
internal class SourceSessions(
    private val environment: Map<String, String>,
) : AutoCloseable {
    private var held: SourceGrants? = null

    /** Charges every source the command will touch before it contacts the first of them. */
    fun admit(
        targets: Collection<WitnessLocation.Postgres>,
        bindings: Collection<BindingTuple>,
    ) = grants().admitOrdinary(targets, bindings)

    fun admitCapture(
        bases: Collection<WitnessLocation.Postgres>,
        ordinary: Collection<WitnessLocation.Postgres>,
        bindings: Collection<BindingTuple>,
    ) = grants().admitCapture(bases, ordinary, bindings)

    fun open(
        target: WitnessLocation.Postgres,
        login: DatabaseLogin,
        reply: Duration = Duration.ofSeconds(TIMEOUT_SECONDS.toLong()),
    ): Connection {
        val grants = grants()
        grants.source(target)
        return PGSimpleDataSource()
            .apply {
                serverNames = arrayOf(target.host)
                portNumbers = intArrayOf(target.port)
                databaseName = target.database
                user = login.username
                password = login.password
                targetServerType = "primary"
                applicationName = grants.application
                connectTimeout = TIMEOUT_SECONDS
                socketTimeout = reply.toSeconds().coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            }.connection
    }

    /** The grant was issued for a recorded identity. A target that answers with another one is not the charged source. */
    fun confirm(
        target: WitnessLocation.Postgres,
        live: String,
    ) {
        if (source(target) != live) throw StoreRefusal(StoreFailure.UNAVAILABLE)
    }

    /** The physical identity a target was charged under. */
    fun source(target: WitnessLocation.Postgres): String = grants().source(target)

    val application: String get() = grants().application

    private fun grants(): SourceGrants = held ?: SourceGrants.open(environment).also { held = it }

    override fun close() {
        held?.close()
        held = null
    }

    private companion object {
        const val TIMEOUT_SECONDS = 5
    }
}
