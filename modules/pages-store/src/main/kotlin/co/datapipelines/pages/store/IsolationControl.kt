package co.datapipelines.pages.store

import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryReader
import java.time.Instant
import java.util.UUID

/**
 * Consume the trusted deployment controller's protected readback, not an argv assertion.
 * The controller owns host isolation. A missing participant, stale peer or failed check retains RETIRING.
 */
internal class IsolationControl(
    private val authority: EnrollmentAuthority,
    private val operator: String,
    private val mounts: MountedCredentials,
) {
    fun verify(record: EnrollmentRecord): IsolationVerification {
        val generation = RegistryReader.pin(record)
        val fields = mounts.operator("${operator}_retirement")
        require(fields.keys == KEYS && fields["format"] == 1L)
        check(fields["installation_id"] == record.installation.toString() && fields["operator"] == operator)
        check(fields["generation"] == generation.generation && fields["digest"] == generation.digest)
        check(fields["epoch"] == authority.epoch && fields["admission"] == authority.admission)
        check(fields["blocked_ingress"] == true && fields["quarantined"] == true && fields["writer_access_revoked"] == true)
        val peers = checkNotNull(fields["isolated_peers"] as? List<*>)
        check(peers.distinct().size == peers.size && peers.toSet() == authority.peers.map { it.toString() }.toSet())
        val targets = checkNotNull(fields["isolated_bindings"] as? List<*>).map { id(it) }
        check(targets.distinct().size == targets.size)
        return IsolationVerification(
            record.installation,
            operator,
            checkNotNull(fields["reason"] as? String),
            checkNotNull(fields["evidence_ref"] as? String),
            Instant.parse(checkNotNull(fields["verified_at"] as? String)),
            id(fields["receipt_id"]),
            generation,
            targets.toSet(),
        )
    }

    private fun id(raw: Any?): UUID = UUID.fromString(checkNotNull(raw as? String)).also { check(it.toString() == raw) }

    private companion object {
        val KEYS =
            setOf(
                "format",
                "installation_id",
                "operator",
                "generation",
                "digest",
                "epoch",
                "admission",
                "blocked_ingress",
                "quarantined",
                "writer_access_revoked",
                "isolated_peers",
                "isolated_bindings",
                "reason",
                "verified_at",
                "evidence_ref",
                "receipt_id",
            )
    }
}
