package co.datapipelines.pages.store

import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.WitnessEntry
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind

/** Custodian operations on a proved virgin backend. A failed read is always propagated. */
internal class EnrollmentSeed private constructor(
    private val read: () -> WitnessEntry?,
    private val append: (Long, ByteArray) -> WitnessHead,
) {
    constructor(directory: DirectoryWitness) : this(directory::enrollmentHead, directory::provision)
    constructor(database: PostgresWitness) : this(database::enrollmentHead, database::provision)

    /** Caller owns the deployment lock and keeps joins fenced until verified peer distribution. */
    fun commit(
        identity: WitnessIdentity,
        epoch: Long,
        attempt: EnrollmentAttempt,
        fleet: () -> PagesCapabilities,
        derive: (ByteArray) -> java.io.InputStream,
    ): WitnessEntry {
        val observed = read()
        val id = if (observed == null) attempt.begin() else attempt.resume()
        val intended =
            if (observed == null) {
                val approved = fleet()
                val exchange = EnrollmentExchange(identity.installation, id, null)
                val requirements = derive(exchange.request()).use { exchange.verify(it, approved) }
                val bytes = attempt.prepare(id, requirements)
                append(epoch, bytes)
                bytes
            } else {
                attempt.intent(id) ?: throw StoreRefusal(StoreFailure.HOLD)
            }
        val committed = read() ?: throw StoreRefusal(StoreFailure.HOLD)
        requireHistory(committed.kind == WitnessKind.ENROLL && committed.predecessor == null && committed.head.sequence == 0L)
        requireHistory(committed.head.identity == identity && committed.head.fence == epoch)
        requireHistory(committed.payload.contentEquals(intended))
        return committed
    }
}
