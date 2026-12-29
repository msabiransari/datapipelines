package co.datapipelines.pages.store

import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.WorkspaceAuthority
import java.sql.Connection
import java.sql.Statement
import java.util.UUID

/** The writes a serving deployment makes to one workspace: reserved in the witness, committed in each store, then settled. */
internal class WitnessedWorkspace(
    private val rig: PagesStoreRig,
) {
    val scope = ContinuityScope(rig.fx.installation, rig.workspace)
    val record: UUID = UUID.randomUUID()
    val design = SiteDesign(rig.workspace)
    private val participant = StoreParticipant(rig.binding, 1L)
    private val authority: WorkspaceAuthority by lazy { rig.fx.runtimeAuthority() }
    private var revision = 0L

    /** The first use of the workspace. It exposes one page whose shape pins a second shape. */
    fun open() {
        authority.join(authority.observe(scope))
        settle({ it.advance(store = null) }) { db ->
            WorkspaceJournal(db).initialize(scope)
            design.insert(db)
            1L
        }
    }

    fun attach() =
        settle({ it.advance(participant) }) { db ->
            db
                .prepareStatement(
                    "INSERT INTO public.site_content_stores (workspace_id, binding_id, database_identity, schema_name, schema_level, " +
                        "reader_envelope, writer_envelope, credential_generation, epoch) VALUES (?, ?, ?, ?, 1, '\\x00', '\\x00', 1, 0)",
                ).use { insert ->
                    listOf(rig.workspace, rig.binding, rig.contentSource, rig.schema)
                        .forEachIndexed { index, value -> insert.setObject(index + 1, value) }
                    insert.executeUpdate()
                }
            changeBinding(db, "'${rig.binding}'")
        }

    fun detach() = settle({ it.advance(store = null) }) { changeBinding(it, "NULL") }

    private fun changeBinding(
        db: Connection,
        binding: String,
    ): Long =
        db.createStatement().use { statement ->
            val change = "UPDATE public.sites SET binding_id = $binding, revision = revision + 1"
            statement.executeQuery("$change WHERE id = '${design.site}' RETURNING revision").use { row ->
                check(row.next())
                row.getLong(1)
            }
        }

    /** One published content change. Each one adds a revision and moves the record's pins to it. */
    fun publish() = settle({ it.advance(participant) }) { null }

    private fun settle(
        next: (ParticipantMarkers) -> ParticipantMarkers,
        metadata: (Connection) -> Long?,
    ) {
        val before = authority.observe(scope)
        val reservation = authority.reserve(before, UUID.randomUUID(), next(checkNotNull(before.markers)))
        val receipt =
            MatrixMetadataDb.runtimeConnection().use { db ->
                db.autoCommit = false
                val siteRevision = metadata(db)
                WorkspaceJournal(db).write(reservation) { siteRevision }.also { db.commit() }
            }
        reservation.target.content?.let { content(reservation, it) }
        authority.settle(authority.observe(scope), receipt, reservation.target)
    }

    private fun content(
        reservation: WorkspaceReservation,
        target: ContentMarker,
    ) = rig.contentConnection(rig.writer).use { db ->
        db.autoCommit = false
        val journal = ContentStoreJournal(db, rig.schema)
        if (reservation.predecessor.markers.content == null) {
            journal.advanceFirstAttach(scope, target.store, target.committedSequence, target.epoch, reservation.operationId)
        } else {
            journal.write(reservation, auditActor = "editor") { record to ContentRows(it, rig.schema, design).publish(record, ++revision) }
        }
        db.commit()
    }

    private fun ParticipantMarkers.advance(store: StoreParticipant?): ParticipantMarkers {
        val sequence = metadata.committedSequence + 1
        val moved = metadata.copy(committedSequence = sequence, epoch = metadata.epoch + 1, store = store)
        return ParticipantMarkers(moved, store?.let { ContentMarker(scope, it, sequence, (content?.epoch ?: 0L) + 1) })
    }
}

/** The one record these tests publish, written with the statements the content contract allows a writer. */
private class ContentRows(
    private val db: Connection,
    schema: String,
    private val design: SiteDesign,
) {
    private val schema = "\"$schema\""

    fun publish(
        record: UUID,
        revision: Long,
    ): Long {
        if (revision == 1L) {
            run("SET CONSTRAINTS ALL DEFERRED")
            run(
                "INSERT INTO $schema.content_records VALUES " +
                    "('$record', '${design.site}', 'article', 1, 1, NULL, NULL, false, now(), 'editor', now(), 'editor')",
            )
        }
        run(
            "INSERT INTO $schema.content_record_revisions VALUES " +
                "('$record', $revision, '${design.shape}', 1, 'story-$revision', '{\"title\": \"r$revision\"}', 'editor', now())",
        )
        run(
            "UPDATE $schema.content_records SET edit_revision = $revision, working_revision = $revision, " +
                "published_revision = $revision, published_slug = 'story-$revision' WHERE id = '$record'",
        )
        run("DELETE FROM $schema.published_content_records WHERE record_id = '$record'")
        run(
            "INSERT INTO $schema.published_content_records VALUES " +
                "('$record', '${design.site}', 'article', 'story-$revision', '${design.shape}', 1, $revision, " +
                "'{\"title\": \"r$revision\"}')",
        )
        return revision
    }

    private fun run(sql: String) = db.createStatement().use { it.execute(sql) }
}

/** One exposed page, the shape it pins, and the shape which that one pins. */
internal class SiteDesign(
    private val workspace: UUID,
) {
    val site: UUID = UUID.randomUUID()
    val page: UUID = UUID.randomUUID()
    val shape: UUID = UUID.randomUUID()
    val nested: UUID = UUID.randomUUID()

    fun insert(db: Connection) =
        db.createStatement().use { run ->
            version(run, "shape", nested, "nested", "[]")
            version(run, "shape", shape, "outer", pin("nested"))
            version(run, "page", page, "home", pin("outer"))
            run.execute(
                "INSERT INTO public.sites (id, workspace_id, name, revision, policies_json, branding_json) " +
                    "VALUES ('$site', '$workspace', 'main', 1, '{}', '{}')",
            )
            run.execute("INSERT INTO public.site_routes VALUES ('$workspace', '$site', '$page', 1, '/', '/', true)")
        }

    private fun pin(name: String) = """[{"family": "shape", "name": "$name", "version": 1, "released": true, "digest": "$DIGEST"}]"""

    private fun version(
        run: Statement,
        family: String,
        id: UUID,
        name: String,
        pins: String,
    ) {
        run.execute("INSERT INTO public.${family}s (id, workspace_id, name) VALUES ('$id', '$workspace', '$name')")
        run.execute(
            "INSERT INTO public.${family}_versions (workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                "pins_json, requirements_json, created_by, released_at, released_by) VALUES ('$workspace', '$id', 1, 'RELEASED', 1, " +
                "'{\"name\": \"$name\"}', '$DIGEST', '$pins', '[]', '$id', now(), '$id')",
        )
    }

    private companion object {
        val DIGEST = "0".repeat(64)
    }
}
