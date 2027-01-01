package co.datapipelines.application.pages

import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.ContentStoreBinding
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

/** Metadata JDBC queries and mutations for [SiteContentStoreService]. */
internal class SiteContentStoreRepository(
    private val jdbc: JdbcOperations,
) {
    fun loadWorkspaceBinding(workspaceId: UUID): ContentStoreBinding? =
        jdbc
            .query(
                "SELECT workspace_id, binding_id, database_identity, schema_name, schema_level, " +
                    "reader_envelope, writer_envelope, credential_generation, epoch, retired_at " +
                    "FROM site_content_stores WHERE workspace_id = ?",
                { rs, _ -> rs.toBinding() },
                workspaceId,
            ).singleOrNull()

    fun loadActiveBindings(): List<ContentStoreBinding> =
        jdbc.query(
            "SELECT workspace_id, binding_id, database_identity, schema_name, schema_level, " +
                "reader_envelope, writer_envelope, credential_generation, epoch, retired_at " +
                "FROM site_content_stores WHERE retired_at IS NULL ORDER BY workspace_id",
        ) { rs, _ -> rs.toBinding() }

    fun countOtherBoundSites(
        workspaceId: UUID,
        siteId: UUID,
        bindingId: UUID,
    ): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM sites WHERE workspace_id = ? AND binding_id = ? AND id <> ?",
                Int::class.java,
                workspaceId,
                bindingId,
                siteId,
            ),
        )

    @Suppress("LongParameterList")
    fun applyRotation(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        bindingId: UUID,
        nextGen: Long,
        schemaLevel: Int,
        readerEnv: ByteArray,
        writerEnv: ByteArray,
    ): Long {
        val currentRev = lockSiteRevision(db, workspaceId, siteId)
        requireConflict(currentRev == expectedRevision, "Stale site revision")
        val sql =
            """
            UPDATE site_content_stores
               SET reader_envelope = ?, writer_envelope = ?, credential_generation = ?, schema_level = ?
             WHERE workspace_id = ? AND binding_id = ? AND retired_at IS NULL
            """.trimIndent()
        db.prepareStatement(sql).use { st ->
            var idx = 1
            st.setBytes(idx++, readerEnv)
            st.setBytes(idx++, writerEnv)
            st.setLong(idx++, nextGen)
            st.setInt(idx++, schemaLevel)
            st.setObject(idx++, workspaceId)
            st.setObject(idx, bindingId)
            check(st.executeUpdate() == 1)
        }
        val nextRev = expectedRevision + 1L
        db.prepareStatement("UPDATE sites SET revision = ? WHERE workspace_id = ? AND id = ?").use { st ->
            var idx = 1
            st.setLong(idx++, nextRev)
            st.setObject(idx++, workspaceId)
            st.setObject(idx, siteId)
            check(st.executeUpdate() == 1)
        }
        return nextRev
    }

    fun verifySiteDetachEligible(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        bindingId: UUID,
    ) {
        val sql = "SELECT enabled, revision, binding_id FROM sites WHERE workspace_id = ? AND id = ? FOR UPDATE"
        db.prepareStatement(sql).use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs ->
                if (!rs.next()) throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
                requireConflict(rs.getLong("revision") == expectedRevision, "Stale site revision")
                requireConflict(!rs.getBoolean("enabled"), "Disable site before detaching store")
                requireConflict(rs.getObject("binding_id", UUID::class.java) == bindingId, "Site is not bound to this store")
            }
        }
        val hasMappings =
            db.prepareStatement("SELECT 1 FROM site_editor_shapes WHERE workspace_id = ? AND site_id = ? LIMIT 1").use { st ->
                st.setObject(1, workspaceId)
                st.setObject(2, siteId)
                st.executeQuery().use { it.next() }
            }
        requireConflict(!hasMappings, "Site retains editor mappings")
        requireConflict(!hasUnsettledEditorialWork(db, workspaceId, siteId, bindingId), "Site retains unsettled editorial work")
    }

    /**
     * True if `public.write_admissions` or `public.write_recovery_work` retains unsettled editorial work for
     * `(workspaceId, siteId, bindingId)` even when `content_records` is empty (B 267, P5 P-10c).
     */
    fun hasUnsettledEditorialWork(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        bindingId: UUID,
    ): Boolean {
        val sql =
            """
            SELECT 1
              FROM public.write_admissions a
             WHERE a.resource_workspace_id = ?
               AND a.datasource_id = ?
               AND (a.resource_id = ? OR a.resource_id LIKE ?)
               AND (a.settled_at IS NULL OR EXISTS (
                    SELECT 1 FROM public.write_recovery_work w WHERE w.decision_id = a.decision_id
               ))
             LIMIT 1
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            var i = 1
            st.setString(i++, workspaceId.toString())
            st.setString(i++, bindingId.toString())
            st.setString(i++, siteId.toString())
            st.setString(i, "$siteId/%")
            st.executeQuery().use { it.next() }
        }
    }

    fun clearSiteBinding(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        lastDetach: Boolean,
    ): Long {
        val deleteGrantsSql =
            "DELETE FROM site_exposure_grants WHERE workspace_id = ? AND site_id = ? AND binding_id IS NOT NULL"
        db.prepareStatement(deleteGrantsSql).use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeUpdate()
        }
        db.prepareStatement("DELETE FROM site_routes WHERE workspace_id = ? AND site_id = ?").use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeUpdate()
        }
        val nextRev = expectedRevision + 1L
        db.prepareStatement("UPDATE sites SET binding_id = NULL, revision = ? WHERE workspace_id = ? AND id = ?").use { st ->
            var idx = 1
            st.setLong(idx++, nextRev)
            st.setObject(idx++, workspaceId)
            st.setObject(idx, siteId)
            check(st.executeUpdate() == 1)
        }
        if (lastDetach) {
            db.prepareStatement("UPDATE site_content_stores SET retired_at = now() WHERE workspace_id = ?").use { st ->
                st.setObject(1, workspaceId)
                check(st.executeUpdate() == 1)
            }
        }
        return nextRev
    }

    @Suppress("LongParameterList")
    fun upsertContentStoreRow(
        db: Connection,
        request: ContentStoreAttachRequest,
        tuple: BindingTuple,
        schemaLevel: Int,
        readerEnv: ByteArray,
        writerEnv: ByteArray,
    ) {
        val sql =
            """
            INSERT INTO site_content_stores (
                workspace_id, binding_id, database_identity, schema_name, schema_level,
                reader_envelope, writer_envelope, credential_generation, epoch, retired_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, 1, 1, NULL)
            ON CONFLICT (workspace_id) DO UPDATE SET
                binding_id = EXCLUDED.binding_id,
                database_identity = EXCLUDED.database_identity,
                schema_name = EXCLUDED.schema_name,
                schema_level = EXCLUDED.schema_level,
                reader_envelope = EXCLUDED.reader_envelope,
                writer_envelope = EXCLUDED.writer_envelope,
                credential_generation = 1,
                epoch = 1,
                retired_at = NULL
            WHERE site_content_stores.retired_at IS NOT NULL
            """.trimIndent()
        db.prepareStatement(sql).use { st ->
            var idx = 1
            st.setObject(idx++, request.workspaceId)
            st.setObject(idx++, request.bindingId)
            st.setString(idx++, tuple.target.systemIdentifier)
            st.setString(idx++, request.schema)
            st.setInt(idx++, schemaLevel)
            st.setBytes(idx++, readerEnv)
            st.setBytes(idx, writerEnv)
            check(st.executeUpdate() == 1)
        }
    }

    fun bindSiteRow(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        bindingId: UUID,
    ): Long {
        val current = lockSiteRevision(db, workspaceId, siteId)
        requireConflict(current == expectedRevision, "Stale site revision")
        val nextRev = expectedRevision + 1L
        db.prepareStatement("UPDATE sites SET binding_id = ?, revision = ? WHERE workspace_id = ? AND id = ?").use { st ->
            var idx = 1
            st.setObject(idx++, bindingId)
            st.setLong(idx++, nextRev)
            st.setObject(idx++, workspaceId)
            st.setObject(idx, siteId)
            check(st.executeUpdate() == 1)
        }
        return nextRev
    }

    fun lockSiteRevision(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
    ): Long =
        db.prepareStatement("SELECT revision FROM sites WHERE workspace_id = ? AND id = ? FOR UPDATE").use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs ->
                if (!rs.next()) throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
                rs.getLong("revision")
            }
        }

    private fun requireConflict(
        condition: Boolean,
        message: String,
    ) {
        if (!condition) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, message)
    }

    private fun ResultSet.toBinding(): ContentStoreBinding =
        ContentStoreBinding(
            workspaceId = getObject("workspace_id", UUID::class.java),
            bindingId = getObject("binding_id", UUID::class.java),
            databaseIdentity = getString("database_identity"),
            schemaName = getString("schema_name"),
            schemaLevel = getInt("schema_level"),
            readerEnvelope = getBytes("reader_envelope"),
            writerEnvelope = getBytes("writer_envelope"),
            credentialGeneration = getLong("credential_generation"),
            epoch = getLong("epoch"),
            retiredAt = getTimestamp("retired_at")?.toInstant(),
        )
}
