package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.WitnessLocation
import java.sql.Connection
import java.util.UUID

/** Where one participant lives and the ordinary login that may read its rows. */
internal class ParticipantAddress(
    val endpoint: WitnessLocation.Postgres,
    val reader: DatabaseLogin,
    /** The `SuccessorDispatch` name of the replication login for this endpoint. */
    val replication: String,
)

/** The recorded tuple of a binding, never a caller's argument, chooses the endpoint its content is read from. */
internal class ParticipantDirectory(
    private val profile: StoreProfile,
    private val mounts: MountedCredentials,
    private val bindings: Collection<BindingTuple>,
) {
    fun of(span: ParticipantSpan): ParticipantAddress = span.binding?.let(::content) ?: metadata()

    private fun metadata(): ParticipantAddress {
        val login = mounts.login(CredentialPurpose.METADATA, profile.metadata.operator, ::DatabaseLogin)
        return ParticipantAddress(profile.metadata.database, login, "metadata")
    }

    private fun content(binding: UUID): ParticipantAddress {
        val tuple = bindings.singleOrNull { it.bindingId == binding && it.installationId == profile.installation }
        requireHistory(tuple != null)
        val (name, target) =
            profile.targets.entries.singleOrNull { it.value.database == tuple?.target?.server }
                ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val reference = target.writerRef ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        return ParticipantAddress(target.database, mounts.login(CredentialPurpose.WRITER, reference, ::DatabaseLogin), "content/$name")
    }
}

/** What one participant itself said about its span, after it agreed with the witness about every operation in it. */
internal class ParticipantProof(
    val span: ParticipantSpan,
    val systemIdentifier: String,
    val receipts: ManifestReceiptsSummary?,
    val state: ByteArray,
) {
    companion object {
        /** The participant has to stand exactly at its span's marker, so a later or a lost operation is never signed over. */
        fun read(
            db: Connection,
            scope: ContinuityScope,
            span: ParticipantSpan,
            schema: String,
            after: Long,
        ): ParticipantProof =
            ParticipantReader.read(db, scope, span.store, schema) { reader ->
                requireHistory(stands(reader, span))
                ParticipantProof(span, reader.systemIdentifier(), reader.receipts(span.settled, after, through = null), reader.state())
            }

        /** A first-use intent is written before the witness hears of it, so it is no part of the witnessed marker. */
        fun stands(
            reader: ParticipantReader,
            span: ParticipantSpan,
        ): Boolean =
            if (span.store == null) {
                reader.metadataMarker()?.copy(firstUse = null) == span.markers.metadata.copy(firstUse = null)
            } else {
                reader.contentMarker() == span.markers.content
            }
    }
}
