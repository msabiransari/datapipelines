package co.datapipelines.pages

import co.datapipelines.typesystem.DatapipelinesException
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/**
 * Pure JDBC repository over P4's fixed content-store schema (B 354–360, P5 Security & A1–A3).
 *
 * Qualifies every relation with [ContentStoreContract.qualified] against the verified binding schema.
 * Writer operations touch only P4's six base tables; restricted public reads touch only
 * `published_content_view` and `workspace_marker_view`.
 */
class EditorialRecordRepository(
    private val db: Connection,
    private val schema: String,
) {
    private val recordsTable = ContentStoreContract.qualified(schema, "content_records")
    private val revisionsTable = ContentStoreContract.qualified(schema, "content_record_revisions")
    private val publishedTable = ContentStoreContract.qualified(schema, "published_content_records")
    private val operationsTable = ContentStoreContract.qualified(schema, "content_operations")
    private val stateTable = ContentStoreContract.qualified(schema, "content_store_state")

    /** Locked header row of one record scoped to `(siteId, recordType)`. */
    data class LockedRecord(
        val id: UUID,
        val siteId: UUID,
        val recordType: String,
        val editRevision: Long,
        val workingRevision: Long,
        val publishedRevision: Long?,
        val publishedSlug: String?,
        val archived: Boolean,
        val createdAt: Instant,
        val createdBy: String,
        val updatedAt: Instant,
        val updatedBy: String,
    )

    /** Stored immutable revision row. */
    data class StoredRevision(
        val recordId: UUID,
        val revision: Long,
        val shapeId: UUID,
        val shapeVersion: Int,
        val workingSlug: String,
        val payloadJson: String,
        val author: String,
        val createdAt: Instant,
    )

    /** Stored materialized public row. */
    data class StoredPublished(
        val recordId: UUID,
        val publishedSlug: String,
        val shapeId: UUID,
        val shapeVersion: Int,
        val publishedRevision: Long,
        val publicPayloadJson: String,
    )

    /** Site-wide count across all types on [siteId], including archived records (B §5 quotas). */
    fun countSiteRecords(siteId: UUID): Long {
        val sql = "SELECT count(*) FROM $recordsTable WHERE site_id = ?"
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, siteId)
            st.executeQuery().use { rs ->
                check(rs.next())
                rs.getLong(1)
            }
        }
    }

    /** Site-wide immutable revision count across all types on [siteId], including withdrawn/archived history. */
    fun countSiteRevisions(siteId: UUID): Long {
        val sql =
            "SELECT count(*) FROM $revisionsTable rev " +
                "JOIN $recordsTable rec ON rec.id = rev.record_id " +
                "WHERE rec.site_id = ?"
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, siteId)
            st.executeQuery().use { rs ->
                check(rs.next())
                rs.getLong(1)
            }
        }
    }

    /** Checks whether [recordId] exists in `(siteId, recordType)` on a read-only snapshot (visibility before mapping). */
    fun recordExists(
        siteId: UUID,
        recordType: String,
        recordId: UUID,
    ): Boolean {
        val sql = "SELECT 1 FROM $recordsTable WHERE id = ? AND site_id = ? AND record_type = ? LIMIT 1"
        return db.prepareStatement(sql).use { st ->
            var i = 1
            st.setObject(i++, recordId)
            st.setObject(i++, siteId)
            st.setString(i, recordType)
            st.executeQuery().use { it.next() }
        }
    }

    /** Read all mutable pointers in a single snapshot to prove the original command result. */
    fun readRevisionPointers(recordId: UUID): RevisionPointers? {
        val sql = "SELECT edit_revision, working_revision, published_revision FROM $recordsTable WHERE id = ?"
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, recordId)
            st.executeQuery().use { rs ->
                if (!rs.next()) {
                    null
                } else {
                    RevisionPointers(
                        rs.getLong(1),
                        rs.getLong(2),
                        rs.getObject("published_revision", Long::class.javaObjectType),
                    )
                }
            }
        }
    }

    data class RevisionPointers(
        val edit: Long,
        val working: Long,
        val published: Long?,
    )

    /** Locks a single record row FOR UPDATE scoped to `(siteId, recordType)`. */
    fun lockRecord(
        siteId: UUID,
        recordType: String,
        recordId: UUID,
    ): LockedRecord? {
        check(!db.autoCommit)
        val sql =
            "SELECT id, site_id, record_type, edit_revision, working_revision, published_revision, " +
                "published_slug, archived, created_at, created_by, updated_at, updated_by " +
                "FROM $recordsTable WHERE id = ? AND site_id = ? AND record_type = ? FOR UPDATE"
        return db.prepareStatement(sql).use { st ->
            var i = 1
            st.setObject(i++, recordId)
            st.setObject(i++, siteId)
            st.setString(i, recordType)
            st.executeQuery().use { rs -> if (rs.next()) rs.toLockedRecord() else null }
        }
    }

    /** Reads one immutable revision row for [recordId] and [revision]. */
    fun readRevision(
        recordId: UUID,
        revision: Long,
    ): StoredRevision? {
        val sql =
            "SELECT record_id, revision, shape_id, shape_version, working_slug, payload_json::text, author, created_at " +
                "FROM $revisionsTable WHERE record_id = ? AND revision = ?"
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, recordId)
            st.setLong(2, revision)
            st.executeQuery().use { rs -> if (rs.next()) rs.toStoredRevision() else null }
        }
    }

    /** Returns the highest immutable revision number allocated for [recordId]. */
    fun maxRevision(recordId: UUID): Long {
        val sql = "SELECT COALESCE(max(revision), 0) FROM $revisionsTable WHERE record_id = ?"
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, recordId)
            st.executeQuery().use { rs ->
                check(rs.next())
                rs.getLong(1)
            }
        }
    }

    /** Inserts record, immutable revision 1 and six-part create receipt using one DB instant (B §5). */
    @Suppress("LongParameterList")
    fun insertCreatedRecord(
        bindingId: UUID,
        siteId: UUID,
        recordType: String,
        recordId: UUID,
        slug: String,
        shapePin: RecordShapePin,
        canonicalPayloadJson: String,
        stableActor: String,
        channelActorRevision: String,
        idempotencyKey: String,
        commandDigest: String,
    ) {
        check(!db.autoCommit)
        val now = currentDbInstant()
        val recSql =
            """
            INSERT INTO $recordsTable (
                id, site_id, record_type, edit_revision, working_revision, published_revision,
                published_slug, archived, created_at, created_by, updated_at, updated_by
            ) VALUES (?, ?, ?, 1, 1, NULL, NULL, FALSE, ?, ?, ?, ?)
            """.trimIndent()
        db.prepareStatement(recSql).use { st ->
            var i = 1
            st.setObject(i++, recordId)
            st.setObject(i++, siteId)
            st.setString(i++, recordType)
            st.setTimestamp(i++, java.sql.Timestamp.from(now))
            st.setString(i++, stableActor)
            st.setTimestamp(i++, java.sql.Timestamp.from(now))
            st.setString(i, stableActor)
            check(st.executeUpdate() == 1)
        }
        insertRevision(recordId, 1L, shapePin, slug, canonicalPayloadJson, stableActor, now)
        ContentStoreJournal(db, schema).insertCreateReceipt(
            ContentCreateReceipt(
                bindingId = bindingId,
                siteId = siteId,
                recordType = recordType,
                stableActor = stableActor,
                channelActorRevision = channelActorRevision,
                idempotencyKey = idempotencyKey,
                commandDigest = commandDigest,
                recordId = recordId,
                originalRevision = 1L,
            ),
        )
    }

    /** Inserts a new immutable revision and advances working_revision and edit_revision. */
    @Suppress("LongParameterList")
    fun replaceWorking(
        record: LockedRecord,
        nextWorkingRevision: Long,
        slug: String,
        shapePin: RecordShapePin,
        canonicalPayloadJson: String,
        stableActor: String,
    ): Long {
        check(!db.autoCommit)
        val now = currentDbInstant()
        insertRevision(record.id, nextWorkingRevision, shapePin, slug, canonicalPayloadJson, stableActor, now)
        val nextEdit = record.editRevision + 1L
        val sql =
            "UPDATE $recordsTable SET working_revision = ?, edit_revision = ?, updated_at = ?, updated_by = ? " +
                "WHERE id = ? AND edit_revision = ?"
        db.prepareStatement(sql).use { st ->
            var i = 1
            st.setLong(i++, nextWorkingRevision)
            st.setLong(i++, nextEdit)
            st.setTimestamp(i++, java.sql.Timestamp.from(now))
            st.setString(i++, stableActor)
            st.setObject(i++, record.id)
            st.setLong(i, record.editRevision)
            check(st.executeUpdate() == 1)
        }
        return nextEdit
    }

    /** Returns true if another published record in `(siteId, recordType)` already occupies [slug]. */
    fun hasCompetingPublishedSlug(
        siteId: UUID,
        recordType: String,
        slug: String,
        excludeRecordId: UUID,
    ): Boolean {
        val sql =
            "SELECT 1 FROM $recordsTable " +
                "WHERE site_id = ? AND record_type = ? AND published_slug = ? AND id <> ? LIMIT 1"
        return db.prepareStatement(sql).use { st ->
            var i = 1
            st.setObject(i++, siteId)
            st.setString(i++, recordType)
            st.setString(i++, slug)
            st.setObject(i, excludeRecordId)
            st.executeQuery().use { it.next() }
        }
    }

    /** Materializes approved public fields and atomically updates the published pointer (zero new revisions). */
    @Suppress("LongParameterList")
    fun publishWorking(
        record: LockedRecord,
        working: StoredRevision,
        publicPayloadJson: String,
        stableActor: String,
    ): Long {
        check(!db.autoCommit)
        val upsertSql =
            """
            INSERT INTO $publishedTable (
                record_id, site_id, record_type, published_slug, shape_id, shape_version,
                published_revision, public_payload_json
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb)
            ON CONFLICT (record_id) DO UPDATE SET
                published_slug = EXCLUDED.published_slug,
                shape_id = EXCLUDED.shape_id,
                shape_version = EXCLUDED.shape_version,
                published_revision = EXCLUDED.published_revision,
                public_payload_json = EXCLUDED.public_payload_json
            """.trimIndent()
        db.prepareStatement(upsertSql).use { st ->
            var i = 1
            st.setObject(i++, record.id)
            st.setObject(i++, record.siteId)
            st.setString(i++, record.recordType)
            st.setString(i++, working.workingSlug)
            st.setObject(i++, working.shapeId)
            st.setInt(i++, working.shapeVersion)
            st.setLong(i++, working.revision)
            st.setString(i, publicPayloadJson)
            check(st.executeUpdate() == 1)
        }
        val nextEdit = record.editRevision + 1L
        val now = currentDbInstant()
        val recSql =
            "UPDATE $recordsTable SET published_revision = ?, published_slug = ?, edit_revision = ?, " +
                "updated_at = ?, updated_by = ? WHERE id = ? AND edit_revision = ?"
        db.prepareStatement(recSql).use { st ->
            var i = 1
            st.setLong(i++, working.revision)
            st.setString(i++, working.workingSlug)
            st.setLong(i++, nextEdit)
            st.setTimestamp(i++, java.sql.Timestamp.from(now))
            st.setString(i++, stableActor)
            st.setObject(i++, record.id)
            st.setLong(i, record.editRevision)
            check(st.executeUpdate() == 1)
        }
        return nextEdit
    }

    /** Clears published projection and pointers (zero new revisions). */
    fun withdraw(
        record: LockedRecord,
        stableActor: String,
    ): Long {
        check(!db.autoCommit)
        deletePublishedRow(record.id)
        val nextEdit = record.editRevision + 1L
        val now = currentDbInstant()
        val sql =
            "UPDATE $recordsTable SET published_revision = NULL, published_slug = NULL, edit_revision = ?, " +
                "updated_at = ?, updated_by = ? WHERE id = ? AND edit_revision = ?"
        db.prepareStatement(sql).use { st ->
            var i = 1
            st.setLong(i++, nextEdit)
            st.setTimestamp(i++, java.sql.Timestamp.from(now))
            st.setString(i++, stableActor)
            st.setObject(i++, record.id)
            st.setLong(i, record.editRevision)
            check(st.executeUpdate() == 1)
        }
        return nextEdit
    }

    /** Withdraws publication and marks the record terminal (zero new revisions). */
    fun archive(
        record: LockedRecord,
        stableActor: String,
    ): Long {
        check(!db.autoCommit)
        deletePublishedRow(record.id)
        val nextEdit = record.editRevision + 1L
        val now = currentDbInstant()
        val sql =
            "UPDATE $recordsTable SET published_revision = NULL, published_slug = NULL, archived = TRUE, " +
                "edit_revision = ?, updated_at = ?, updated_by = ? WHERE id = ? AND edit_revision = ?"
        db.prepareStatement(sql).use { st ->
            var i = 1
            st.setLong(i++, nextEdit)
            st.setTimestamp(i++, java.sql.Timestamp.from(now))
            st.setString(i++, stableActor)
            st.setObject(i++, record.id)
            st.setLong(i, record.editRevision)
            check(st.executeUpdate() == 1)
        }
        return nextEdit
    }

    /** True if any retained revision in this content store pins `(shapeId, shapeVersion)`, including withdrawn/archived. */
    fun hasRetainedShapePin(
        shapeId: UUID,
        shapeVersion: Int,
    ): Boolean {
        val sql = "SELECT 1 FROM $revisionsTable WHERE shape_id = ? AND shape_version = ? LIMIT 1"
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, shapeId)
            st.setInt(2, shapeVersion)
            st.executeQuery().use { it.next() }
        }
    }

    /** Lists all live working and published revisions for `(siteId, recordType)` (non-archived records). */
    fun listLiveRevisionsForType(
        siteId: UUID,
        recordType: String,
    ): List<LiveRecordRevision> {
        val sql =
            """
            SELECT r.id, rev.revision, (r.published_revision = rev.revision) AS is_pub,
                   rev.shape_id, rev.shape_version, rev.working_slug, rev.payload_json::text
              FROM $recordsTable r
              JOIN $revisionsTable rev
                ON rev.record_id = r.id
               AND (rev.revision = r.working_revision OR rev.revision = r.published_revision)
             WHERE r.site_id = ? AND r.record_type = ? AND NOT r.archived
             ORDER BY r.id, rev.revision
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, siteId)
            st.setString(2, recordType)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            LiveRecordRevision(
                                recordId = rs.getObject("id", UUID::class.java),
                                revision = rs.getLong("revision"),
                                isPublished = rs.getBoolean("is_pub"),
                                shapeId = rs.getObject("shape_id", UUID::class.java),
                                shapeVersion = rs.getInt("shape_version"),
                                slug = rs.getString("working_slug"),
                                payloadJson = rs.getString("payload_json"),
                            ),
                        )
                    }
                }
            }
        }
    }

    /** Checks if content_store_state or content_operations hold work beyond [expectedSequence]. */
    fun hasUnsettledOperations(expectedSequence: Long): Boolean {
        val stateAhead =
            db.prepareStatement("SELECT committed_sequence FROM $stateTable WHERE singleton").use { st ->
                st.executeQuery().use { rs -> !rs.next() || rs.getLong(1) != expectedSequence }
            }
        if (stateAhead) return true
        val sql = "SELECT 1 FROM $operationsTable WHERE reserved_sequence > ? LIMIT 1"
        return db.prepareStatement(sql).use { st ->
            st.setLong(1, expectedSequence)
            st.executeQuery().use { it.next() }
        }
    }

    /** UUID-ordered operator summary list in the caller's read-only writer-pool snapshot. */
    fun listOperatorSummaries(
        siteId: UUID,
        recordType: String,
        filter: RecordListFilter,
        limit: Int,
        afterId: UUID?,
    ): Pair<List<RecordSummary>, Boolean> {
        val filterClause =
            when (filter) {
                RecordListFilter.ALL -> ""
                RecordListFilter.WORKING -> " AND NOT archived"
                RecordListFilter.PUBLISHED -> " AND published_revision IS NOT NULL"
                RecordListFilter.ARCHIVED -> " AND archived"
            }
        val cursorClause = if (afterId == null) "" else " AND id > ?"
        val sql =
            "SELECT id, archived, edit_revision, working_revision, published_revision " +
                "FROM $recordsTable WHERE site_id = ? AND record_type = ?$filterClause$cursorClause " +
                "ORDER BY id ASC LIMIT ?"
        val rows =
            db.prepareStatement(sql).use { st ->
                var i = 1
                st.setObject(i++, siteId)
                st.setString(i++, recordType)
                if (afterId != null) st.setObject(i++, afterId)
                st.setInt(i, limit + 1)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                RecordSummary(
                                    id = rs.getObject("id", UUID::class.java),
                                    archived = rs.getBoolean("archived"),
                                    editRevision = rs.getLong("edit_revision"),
                                    workingRevision = rs.getLong("working_revision"),
                                    publishedRevision = rs.getObject("published_revision", Long::class.javaObjectType),
                                ),
                            )
                        }
                    }
                }
            }
        val hasNext = rows.size > limit
        return (if (hasNext) rows.take(limit) else rows) to hasNext
    }

    /** Reads record header, working revision and nullable published projection in one snapshot. */
    fun readOperatorDetail(
        siteId: UUID,
        recordType: String,
        recordId: UUID,
    ): Triple<LockedRecord, StoredRevision, StoredPublished?>? {
        val headerSql =
            "SELECT id, site_id, record_type, edit_revision, working_revision, published_revision, " +
                "published_slug, archived, created_at, created_by, updated_at, updated_by " +
                "FROM $recordsTable WHERE id = ? AND site_id = ? AND record_type = ?"
        val header =
            db.prepareStatement(headerSql).use { st ->
                var i = 1
                st.setObject(i++, recordId)
                st.setObject(i++, siteId)
                st.setString(i, recordType)
                st.executeQuery().use { rs -> if (rs.next()) rs.toLockedRecord() else null }
            } ?: return null
        val working = checkNotNull(readRevision(header.id, header.workingRevision))
        val published =
            if (header.publishedRevision == null) {
                null
            } else {
                readPublishedRow(header.id)
            }
        return Triple(header, working, published)
    }

    private fun insertRevision(
        recordId: UUID,
        revision: Long,
        shapePin: RecordShapePin,
        slug: String,
        canonicalPayloadJson: String,
        author: String,
        createdAt: Instant,
    ) {
        val sql =
            """
            INSERT INTO $revisionsTable (
                record_id, revision, shape_id, shape_version, working_slug, payload_json, author, created_at
            ) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?)
            """.trimIndent()
        db.prepareStatement(sql).use { st ->
            var i = 1
            st.setObject(i++, recordId)
            st.setLong(i++, revision)
            st.setObject(i++, shapePin.shapeId)
            st.setInt(i++, shapePin.shapeVersion)
            st.setString(i++, slug)
            st.setString(i++, canonicalPayloadJson)
            st.setString(i++, author)
            st.setTimestamp(i, java.sql.Timestamp.from(createdAt))
            check(st.executeUpdate() == 1)
        }
    }

    private fun deletePublishedRow(recordId: UUID) {
        db.prepareStatement("DELETE FROM $publishedTable WHERE record_id = ?").use { st ->
            st.setObject(1, recordId)
            st.executeUpdate()
        }
    }

    private fun readPublishedRow(recordId: UUID): StoredPublished? {
        val sql =
            "SELECT record_id, published_slug, shape_id, shape_version, published_revision, public_payload_json::text " +
                "FROM $publishedTable WHERE record_id = ?"
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, recordId)
            st.executeQuery().use { rs ->
                if (!rs.next()) return null
                StoredPublished(
                    recordId = rs.getObject("record_id", UUID::class.java),
                    publishedSlug = rs.getString("published_slug"),
                    shapeId = rs.getObject("shape_id", UUID::class.java),
                    shapeVersion = rs.getInt("shape_version"),
                    publishedRevision = rs.getLong("published_revision"),
                    publicPayloadJson = rs.getString("public_payload_json"),
                )
            }
        }
    }

    private fun currentDbInstant(): Instant =
        db.prepareStatement("SELECT clock_timestamp()").use { st ->
            st.executeQuery().use { rs ->
                check(rs.next())
                rs.getTimestamp(1).toInstant()
            }
        }

    private fun ResultSet.toLockedRecord(): LockedRecord =
        LockedRecord(
            id = getObject("id", UUID::class.java),
            siteId = getObject("site_id", UUID::class.java),
            recordType = getString("record_type"),
            editRevision = getLong("edit_revision"),
            workingRevision = getLong("working_revision"),
            publishedRevision = getObject("published_revision", Long::class.javaObjectType),
            publishedSlug = getString("published_slug"),
            archived = getBoolean("archived"),
            createdAt = getTimestamp("created_at").toInstant(),
            createdBy = getString("created_by"),
            updatedAt = getTimestamp("updated_at").toInstant(),
            updatedBy = getString("updated_by"),
        )

    private fun ResultSet.toStoredRevision(): StoredRevision =
        StoredRevision(
            recordId = getObject("record_id", UUID::class.java),
            revision = getLong("revision"),
            shapeId = getObject("shape_id", UUID::class.java),
            shapeVersion = getInt("shape_version"),
            workingSlug = getString("working_slug"),
            payloadJson = getString("payload_json"),
            author = getString("author"),
            createdAt = getTimestamp("created_at").toInstant(),
        )
}
