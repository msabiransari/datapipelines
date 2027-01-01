package co.datapipelines.web.ui.pages

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.SampleResult
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.web.config.PagesProperties
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit

data class SampleSelection(
    val version: Int,
    val hash: String,
) {
    companion object {
        private val digest = Regex("[0-9a-f]{64}")

        private fun invalidSelection(): Nothing = throw SampleRefusal(HttpServletResponse.SC_BAD_REQUEST)

        fun parse(request: HttpServletRequest): SampleSelection {
            val args = request.parameterMap
            if (args.keys != setOf("version", "hash")) invalidSelection()
            val number = args.getValue("version").singleOrNull()
            val version = number?.toIntOrNull()?.takeIf { it > 0 && it.toString() == number } ?: invalidSelection()
            val hash = args.getValue("hash").singleOrNull()?.takeIf(digest::matches) ?: invalidSelection()
            return SampleSelection(version, hash)
        }
    }
}

class SampleRefusal(
    val status: Int,
    val setting: String? = null,
) : RuntimeException()

data class SavedChoice(
    val id: UUID,
    val name: String,
    val version: Int,
    val status: DesignStatus,
    val digest: String,
    val current: Boolean,
)

/** Only unrestricted readers on authoring deployments may see drafts. Discarded versions are always hidden. */
@Transactional("metadataTransactionManager", readOnly = true, isolation = Isolation.REPEATABLE_READ)
class SavedPages(
    private val jdbc: NamedParameterJdbcTemplate,
    private val access: PrivatePageAccess,
    private val properties: PagesProperties,
    private val compilation: DesignCompilation,
    private val compatibility: DesignCompatibility,
    private val documents: SampleDocuments,
    private val authoring: Boolean,
) {
    /** Establish addressed visibility without fetching private bodies or reporting admission of a hidden object. */
    fun audience(
        workspace: UUID,
        id: UUID?,
        version: Int?,
    ): ReadLens {
        if (id == null) return authorized(workspace, listing = true)
        val permitted = choices(workspace, id)
        if (permitted.none { version == null || it.version == version }) throw SampleRefusal(HttpServletResponse.SC_NOT_FOUND)
        return ReadLens.Only(permitted.mapTo(mutableSetOf()) { it.name })
    }

    fun choices(
        workspace: UUID,
        id: UUID?,
    ): List<SavedChoice> {
        val admitted = authorized(workspace, listing = id == null)
        val args = mutableMapOf<String, Any>("workspace" to workspace)
        val identity = if (id == null) "" else "AND h.id = :id".also { args["id"] = id }
        val names =
            if (admitted is ReadLens.Only) {
                if (admitted.names.isEmpty()) return emptyList()
                args["names"] = admitted.names
                "AND h.name IN (:names)"
            } else {
                ""
            }
        val states = if (draftsAllowed(admitted)) "v.status <> 'DISCARDED'" else "v.status = 'RELEASED'"
        val sql =
            """
            SELECT h.id, h.name, h.current_version, v.version, v.status, v.body_hash
              FROM pages h JOIN page_versions v ON v.workspace_id = h.workspace_id AND v.object_id = h.id
             WHERE h.workspace_id = :workspace $identity $names AND $states
             ORDER BY h.name COLLATE "C", v.version DESC
            """.trimIndent()
        return jdbc.query(sql, args) { row, _ ->
            val version = row.getInt("version")
            SavedChoice(
                row.getObject("id", UUID::class.java),
                row.getString("name"),
                version,
                DesignStatus.valueOf(row.getString("status")),
                row.getString("body_hash"),
                row.getInt("current_version") == version,
            )
        }
    }

    fun sample(
        address: DesignAddress,
        selection: SampleSelection,
        start: Long,
    ): SampleResult {
        val admitted = authorized(address.workspaceId)
        return checkNotNull(
            jdbc.jdbcOperations.execute(
                ConnectionCallback { db ->
                    val saved = checkedVersion(db, address, selection, admitted)
                    checkTime(start)
                    val candidate = compile(db, saved)
                    checkTime(start)
                    val result =
                        Pages.sampleRenderer().render(
                            candidate.design,
                            documents.presentation,
                            null,
                            saved.version,
                            properties.maxResponseBytes,
                        )
                    checkTime(start)
                    result
                },
            ),
        )
    }

    /** The caller has returned from the render transaction. Read new grants, pins and bytes in a fresh snapshot. */
    fun verifyDisclosure(
        address: DesignAddress,
        selection: SampleSelection,
        start: Long,
    ) {
        val admitted = authorized(address.workspaceId)
        jdbc.jdbcOperations.execute(
            ConnectionCallback { db ->
                compile(db, checkedVersion(db, address, selection, admitted))
            },
        )
        checkTime(start)
    }

    private fun checkedVersion(
        db: Connection,
        address: DesignAddress,
        selection: SampleSelection,
        admitted: ReadLens,
    ): DesignVersion {
        val saved = visible(db, address, selection.version, admitted)
        if (selection.hash != saved.digest) throw SampleRefusal(HttpServletResponse.SC_CONFLICT)
        return saved
    }

    private fun authorized(
        workspace: UUID,
        listing: Boolean = false,
    ): ReadLens {
        val view = access.view(workspace) ?: throw SampleRefusal(HttpServletResponse.SC_NOT_FOUND)
        val admitted = view.pages
        if (!view.pagesAvailable) {
            // Announce an unavailable collection without confirming any particular identity.
            throw SampleRefusal(if (listing) HttpServletResponse.SC_SERVICE_UNAVAILABLE else HttpServletResponse.SC_NOT_FOUND)
        }
        return admitted
    }

    private fun draftsAllowed(admitted: ReadLens): Boolean = authoring && admitted.isEverything

    private fun visible(
        db: Connection,
        address: DesignAddress,
        number: Int,
        admitted: ReadLens,
    ): DesignVersion {
        val row =
            PostgresDesignRepository(db, compatibility, false).find(address, number)
                ?: throw SampleRefusal(HttpServletResponse.SC_NOT_FOUND)
        val readable = draftsAllowed(admitted) || row.status == DesignStatus.RELEASED
        if (!readable || row.status == DesignStatus.DISCARDED ||
            !admitted.admits(row.head.name)
        ) {
            throw SampleRefusal(HttpServletResponse.SC_NOT_FOUND)
        }
        return row
    }

    private fun compile(
        db: Connection,
        saved: DesignVersion,
    ): CompileResult.Compiled {
        val result = compilation.compile(db, saved.head.address, DesignOperation.VALIDATE, BodyOrigin.STORED, saved.canonical)
        if (result is CompileResult.LimitRefused) throw SampleRefusal(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, result.setting.key)
        if (result !is CompileResult.Compiled || result.pins != saved.pins) throw SampleRefusal(HttpServletResponse.SC_CONFLICT)
        return result
    }

    fun checkTime(start: Long) {
        if (System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(properties.deadlineMs)) {
            throw SampleRefusal(HttpServletResponse.SC_SERVICE_UNAVAILABLE)
        }
    }
}
