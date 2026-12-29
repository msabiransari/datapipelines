package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.ParticipantMarkers
import org.postgresql.ds.PGSimpleDataSource
import java.sql.Connection
import java.time.Duration

/**
 * Compares the databases that now answer at the profile's endpoints with the witnessed state and with the signed chain.
 * Equal markers alone prove nothing about the rows beside them, so every receipt and every served row is compared too.
 */
internal class RestoredParticipants(
    private val scope: ContinuityScope,
    private val directory: ParticipantDirectory,
    private val deadline: OperationDeadline,
) {
    /** A detached store may be gone for good. Its signed receipts are its proof, and nothing connects to it. */
    fun verify(
        chain: ManifestChain,
        held: ParticipantMarkers,
    ) {
        val active = held.metadata.store?.bindingId
        requireHistory(active == null || active in chain.bindings)
        val attached = chain.terminal.spans.filter { it.binding == null || it.binding == active }
        requireHistory(attached.size == if (active == null) 1 else 2)
        attached.forEach { span -> compare(chain, span, held) }
    }

    private fun compare(
        chain: ManifestChain,
        span: ParticipantSpan,
        held: ParticipantMarkers,
    ) {
        val signed = checkNotNull(chain.terminal.participant(span))
        val address = directory.of(span)
        connect(address).use { db ->
            ParticipantReader.read(db, scope, span.store, address.endpoint.schema) { reader ->
                requireHistory(reader.systemIdentifier() == signed.systemIdentifier)
                val expected = ParticipantSpan(span.store, held, span.settled)
                requireHistory(ParticipantProof.stands(reader, expected))
                val first = chain.links.first { it.participant(span) != null }
                chain.links.forEach { link -> receipts(reader, link, span, last = link === chain.terminal, first = link === first) }
                val state = signed.objects.single { it.key.endsWith(span.stateObject) }
                requireHistory(SignedManifest.sha256Hex(reader.state()) == state.sha256)
            }
        }
    }

    private fun receipts(
        reader: ParticipantReader,
        link: ManifestLink,
        span: ParticipantSpan,
        last: Boolean,
        first: Boolean,
    ) {
        val covered = link.spans.singleOrNull { it.role == span.role && it.binding == span.binding } ?: return
        val actual = reader.receipts(covered.settled, if (first) 0L else link.after, if (last) null else link.through)
        requireHistory(actual == checkNotNull(link.participant(covered)).receipts)
    }

    private fun connect(address: ParticipantAddress): Connection =
        PGSimpleDataSource()
            .apply {
                serverNames = arrayOf(address.endpoint.host)
                portNumbers = intArrayOf(address.endpoint.port)
                databaseName = address.endpoint.database
                user = address.reader.username
                password = address.reader.password
                targetServerType = "primary"
                applicationName = "dp-pages-recovery-evidence"
                connectTimeout = TIMEOUT_SECONDS
                socketTimeout =
                    deadline
                        .clip(Duration.ofSeconds(Int.MAX_VALUE.toLong()))
                        .toSeconds()
                        .toInt()
                        .coerceAtLeast(1)
            }.connection

    private companion object {
        const val TIMEOUT_SECONDS = 5
    }
}
