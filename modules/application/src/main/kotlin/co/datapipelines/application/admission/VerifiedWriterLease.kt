package co.datapipelines.application.admission

import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DeleteResult
import co.datapipelines.datasources.TestResult
import co.datapipelines.datasources.ValidationResult
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.typesystem.Dialect
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One physical writer connection that already passed verification, with the registration snapshot and pin it
 * was verified under. Exactly one owner closes it: the transaction it is handed to, or [releaseUnused].
 */
internal class VerifiedWriterLease(
    val binding: RegisteredWriterBinding,
    val datasource: Datasource,
    val pin: VerifiedWriterPin,
    val connection: Connection,
    val pool: ConnectionPool,
) {
    private val handedOver = AtomicBoolean(false)

    fun handOver(): Connection {
        check(handedOver.compareAndSet(false, true)) { "verified writer connection was already handed over" }
        return connection
    }

    /** Closes the connection when no transaction ever enlisted it. Idempotent; never throws. */
    fun releaseUnused() {
        if (handedOver.compareAndSet(false, true)) runCatching { connection.close() }
    }
}

/**
 * The registry a settled `LocalWriteTransaction` enlists through: it knows one registration and one
 * connection, the verified one. Enlistment is refused, and nothing is leased, once [isCurrent] says the live
 * registration no longer matches the pin the connection was verified under.
 */
internal class SingleLeaseWriterRegistry(
    private val lease: VerifiedWriterLease,
    private val isCurrent: () -> Boolean,
) : DatasourceRegistry {
    override fun getVisible(
        name: String,
        workspaceId: UUID,
    ): Datasource? {
        val matches = name == lease.binding.registrationName && workspaceId == lease.binding.workspaceId
        return if (matches && isCurrent()) lease.datasource else null
    }

    override fun poolFor(datasource: Datasource): ConnectionPool {
        check(datasource === lease.datasource) { "only the verified writer registration can be leased" }
        return VerifiedConnectionPool()
    }

    override fun list(dialect: Dialect?): List<Datasource> = unsupported()

    override fun get(name: String): Datasource? = unsupported()

    override fun getLive(name: String): Datasource? = unsupported()

    override fun isReadonlyLive(name: String): Boolean? = unsupported()

    override fun exists(name: String): Boolean = unsupported()

    override fun save(
        datasource: Datasource,
        actor: UUID,
    ): Datasource = unsupported()

    override fun validate(datasource: Datasource): ValidationResult = unsupported()

    override fun delete(name: String): DeleteResult = unsupported()

    override fun testConnection(name: String): TestResult? = unsupported()

    private fun unsupported(): Nothing = error("a verified writer lease only serves its own registration")

    private inner class VerifiedConnectionPool : ConnectionPool {
        override val name: String = lease.binding.registrationName

        override fun leaseConnection(): Connection = lease.handOver()

        override fun discard(connection: Connection) = lease.pool.discard(connection)

        override fun close() = Unit
    }
}
