package co.datapipelines.application.pages

import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignHead
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.PagesCursorCodec
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

internal data class PageSiteState(
    val siteId: UUID,
    val siteName: String,
    val revision: Long,
    val exposedVersion: Int?,
)

internal object PagesAuthoringQueries {
    private val JSON = ObjectMapper()

    @Suppress("LongParameterList")
    fun queryDesignPage(
        db: Connection,
        workspaceId: UUID,
        kind: DesignKind,
        actorId: UUID,
        lens: ReadLens,
        limit: Int,
        cursor: String?,
        authoringEnabled: Boolean,
    ): DesignListPage {
        val allowedNames = (lens as? ReadLens.Only)?.names
        val allVisible = collectVisibleDesigns(db, workspaceId, kind, allowedNames, authoringEnabled)
        val revFingerprint = allVisible.joinToString(",") { "${it.id}:${it.revision}" }
        val visFingerprint =
            if (allowedNames != null) {
                "lens:${allowedNames.sorted().joinToString(",")}"
            } else {
                "all:$authoringEnabled"
            }
        val binding =
            PagesCursorCodec.Binding(
                workspaceId = workspaceId,
                actorId = actorId,
                scope = "designs:${kind.name.lowercase()}",
                filterFingerprint = "limit=$limit",
                revisionFingerprint = revFingerprint,
                visibilityFingerprint = visFingerprint,
            )
        val afterId = cursor?.let { PagesCursorCodec.decode(it, binding) }
        val filtered = if (afterId == null) allVisible else allVisible.filter { it.id.toString() > afterId.toString() }
        val pageItems = filtered.take(limit)
        val next =
            if (filtered.size > limit && pageItems.isNotEmpty()) {
                PagesCursorCodec.encode(binding, pageItems.last().id)
            } else {
                null
            }
        return DesignListPage(pageItems, next)
    }

    private fun collectVisibleDesigns(
        db: Connection,
        workspaceId: UUID,
        kind: DesignKind,
        allowedNames: Set<String>?,
        authoringEnabled: Boolean,
    ): List<DesignSummaryItem> {
        val headTable = if (kind == DesignKind.PAGE) "pages" else "shapes"
        val verTable = if (kind == DesignKind.PAGE) "page_versions" else "shape_versions"
        val sql =
            """
            SELECT h.id, h.name, h.revision, h.current_version,
                   (SELECT v.version FROM $verTable v
                     WHERE v.workspace_id = h.workspace_id AND v.object_id = h.id AND v.status = 'DRAFT'
                     ORDER BY v.version DESC LIMIT 1) AS draft_version,
                   (SELECT v.status FROM $verTable v
                     WHERE v.workspace_id = h.workspace_id AND v.object_id = h.id AND v.version = h.current_version) AS cur_status
              FROM $headTable h
             WHERE h.workspace_id = ?
             ORDER BY h.id
            """.trimIndent()
        val result = mutableListOf<DesignSummaryItem>()
        db.prepareStatement(sql).use { st ->
            st.setObject(1, workspaceId)
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    toVisibleSummary(rs, allowedNames, authoringEnabled)?.let(result::add)
                }
            }
        }
        return result
    }

    private fun toVisibleSummary(
        rs: ResultSet,
        allowedNames: Set<String>?,
        authoringEnabled: Boolean,
    ): DesignSummaryItem? {
        val name = rs.getString("name")
        val curVer = (rs.getObject("current_version") as? Number)?.toInt()
        val draftVer = (rs.getObject("draft_version") as? Number)?.toInt()
        val curStatus = rs.getString("cur_status")
        val id = rs.getObject("id", UUID::class.java)
        val rev = rs.getLong("revision")
        return if (allowedNames != null) {
            if (name in allowedNames && curVer != null && curStatus == DesignStatus.RELEASED.name) {
                DesignSummaryItem(id, name, rev, curVer, null)
            } else {
                null
            }
        } else {
            val shownDraft = if (authoringEnabled) draftVer else null
            if (curVer == null && shownDraft == null) {
                null
            } else {
                DesignSummaryItem(id, name, rev, curVer, shownDraft)
            }
        }
    }

    @Suppress("LongParameterList")
    fun loadDesignDetail(
        db: Connection,
        workspaceId: UUID,
        kind: DesignKind,
        id: UUID,
        requestedVersion: Int?,
        lens: ReadLens,
        compilation: DesignCompilation,
        compatibility: DesignCompatibility,
        presentation: PagesPresentation,
        authoringEnabled: Boolean,
    ): DesignDetailView {
        val address = DesignAddress(workspaceId, kind, id)
        val repo = PostgresDesignRepository(db, compatibility, authoringEnabled)
        val versions = loadVisibleVersions(db, workspaceId, kind, id, lens, authoringEnabled)
        val chosenSummary = selectVersionSummary(versions, requestedVersion) ?: throw designNotFound(kind)
        val versionRow = repo.find(address, chosenSummary.version) ?: throw designNotFound(kind)
        val rawBody = String(versionRow.canonical, Charsets.UTF_8)
        val bodyNode = JSON.readTree(rawBody)
        val unmet =
            if (kind == DesignKind.PAGE) {
                val compiled = compilation.compile(db, address, DesignOperation.VALIDATE, BodyOrigin.STORED, versionRow.canonical)
                (compiled as? CompileResult.Compiled)
                    ?.plan
                    ?.let(presentation::unmetRequirements)
                    .orEmpty()
                    .map { it.setting }
                    .distinct()
            } else {
                emptyList()
            }
        val siteState = if (kind == DesignKind.PAGE) readPageSiteStateInTx(db, workspaceId, id) else null
        return DesignDetailView(
            id = id,
            name = versionRow.head.name,
            version = versionRow.version,
            status = versionRow.status,
            revision = versionRow.head.revision,
            hash = versionRow.digest,
            body = bodyNode,
            rawBody = rawBody,
            versions = versions,
            unmetRequirements = unmet,
            siteId = siteState?.siteId,
            siteName = siteState?.siteName,
            siteRevision = siteState?.revision,
            exposedVersion = siteState?.exposedVersion,
        )
    }

    private fun selectVersionSummary(
        versions: List<DesignVersionSummary>,
        requestedVersion: Int?,
    ): DesignVersionSummary? {
        if (versions.isEmpty()) return null
        return if (requestedVersion != null) {
            versions.firstOrNull { it.version == requestedVersion }
        } else {
            versions.firstOrNull { it.current }
                ?: versions.firstOrNull { it.status == DesignStatus.DRAFT }
                ?: versions.first()
        }
    }

    @Suppress("LongParameterList")
    private fun loadVisibleVersions(
        db: Connection,
        workspaceId: UUID,
        kind: DesignKind,
        id: UUID,
        lens: ReadLens,
        authoringEnabled: Boolean,
    ): List<DesignVersionSummary> {
        val headTable = if (kind == DesignKind.PAGE) "pages" else "shapes"
        val verTable = if (kind == DesignKind.PAGE) "page_versions" else "shape_versions"
        val allowedNames = (lens as? ReadLens.Only)?.names
        val sql =
            """
            SELECT h.name, h.current_version, v.version, v.status, v.body_hash
              FROM $headTable h
              JOIN $verTable v ON v.workspace_id = h.workspace_id AND v.object_id = h.id
             WHERE h.workspace_id = ? AND h.id = ?
             ORDER BY v.version DESC
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, id)
            st.executeQuery().use { rs -> readVisibleVersions(rs, allowedNames, authoringEnabled) }
        }
    }

    private fun readVisibleVersions(
        rs: ResultSet,
        allowedNames: Set<String>?,
        authoringEnabled: Boolean,
    ): List<DesignVersionSummary> {
        val result = mutableListOf<DesignVersionSummary>()
        while (rs.next()) {
            val name = rs.getString("name")
            if (allowedNames != null && name !in allowedNames) return emptyList()
            toVisibleVersion(rs, allowedNames != null, authoringEnabled)?.let(result::add)
        }
        return result
    }

    private fun toVisibleVersion(
        rs: ResultSet,
        isPromoterLens: Boolean,
        authoringEnabled: Boolean,
    ): DesignVersionSummary? {
        val status = DesignStatus.valueOf(rs.getString("status"))
        val hidden = status == DesignStatus.DISCARDED || (status == DesignStatus.DRAFT && (isPromoterLens || !authoringEnabled))
        if (hidden) return null
        val ver = rs.getInt("version")
        val cur = (rs.getObject("current_version") as? Number)?.toInt()
        return DesignVersionSummary(ver, status, rs.getString("body_hash"), ver == cur)
    }

    fun readPageSiteStateInTx(
        db: Connection,
        workspaceId: UUID,
        pageId: UUID,
    ): PageSiteState? {
        val sql =
            """
            SELECT s.id, s.name, s.revision, r.exposed_version
              FROM sites s
              LEFT JOIN site_routes r ON r.workspace_id = s.workspace_id AND r.site_id = s.id AND r.page_id = ?
             WHERE s.workspace_id = ?
               AND (r.page_id IS NOT NULL OR s.name = (
                   SELECT pv.body_json->>'site' FROM page_versions pv
                    WHERE pv.workspace_id = ? AND pv.object_id = ?
                    ORDER BY pv.version DESC LIMIT 1
               ))
             ORDER BY (r.page_id IS NOT NULL) DESC, s.id
             LIMIT 1
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            var idx = 1
            st.setObject(idx++, pageId)
            st.setObject(idx++, workspaceId)
            st.setObject(idx++, workspaceId)
            st.setObject(idx, pageId)
            st.executeQuery().use { rs ->
                if (!rs.next()) {
                    null
                } else {
                    PageSiteState(
                        siteId = rs.getObject("id", UUID::class.java),
                        siteName = rs.getString("name"),
                        revision = rs.getLong("revision"),
                        exposedVersion = (rs.getObject("exposed_version") as? Number)?.toInt(),
                    )
                }
            }
        }
    }

    fun buildSaveReceipt(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        kind: DesignKind,
        head: DesignHead,
    ): DesignMutationReceiptView {
        val family = if (kind == DesignKind.PAGE) "pages" else "shapes"
        val version =
            checkNotNull(
                jdbc.execute(
                    ConnectionCallback { db ->
                        val table = if (kind == DesignKind.PAGE) "page_versions" else "shape_versions"
                        val sql =
                            "SELECT version, body_hash, requirements_json::text AS reqs_text FROM $table " +
                                "WHERE workspace_id = ? AND object_id = ? AND status = 'DRAFT' ORDER BY version DESC LIMIT 1"
                        db.prepareStatement(sql).use { st ->
                            st.setObject(1, workspaceId)
                            st.setObject(2, head.address.id)
                            st.executeQuery().use { rs ->
                                check(rs.next()) { "Saved draft missing" }
                                Triple(
                                    rs.getInt("version"),
                                    rs.getString("body_hash"),
                                    parseStringArray(rs.getString("reqs_text")),
                                )
                            }
                        }
                    },
                ),
            )
        return DesignMutationReceiptView(
            id = head.address.id,
            version = version.first,
            revision = head.revision,
            hash = version.second,
            issues = emptyList(),
            requirements = version.third,
            reviewUrl = "/pages-admin/$workspaceId/$family/${head.address.id}?version=${version.first}",
        )
    }

    @Suppress("LongParameterList")
    fun computeUnmetRequirements(
        jdbc: JdbcOperations,
        compilation: DesignCompilation,
        compatibility: DesignCompatibility,
        presentation: PagesPresentation,
        authoringEnabled: Boolean,
        address: DesignAddress,
        version: Int?,
    ): List<String> {
        if (address.kind != DesignKind.PAGE || version == null) return emptyList()
        return jdbc
            .execute(
                ConnectionCallback { db ->
                    val saved =
                        PostgresDesignRepository(db, compatibility, authoringEnabled).find(address, version)
                            ?: return@ConnectionCallback emptyList()
                    val res = compilation.compile(db, address, DesignOperation.VALIDATE, BodyOrigin.STORED, saved.canonical)
                    (res as? CompileResult.Compiled)
                        ?.plan
                        ?.let(presentation::unmetRequirements)
                        .orEmpty()
                        .map { it.setting }
                        .distinct()
                },
            ).orEmpty()
    }

    /**
     * Resolves an addressed `DISCARDED` version solely for authorized `restore` confirmation forms (#1354-r2.6).
     * Never widens ordinary `getDesign`, list, sample, or Promoter reads.
     */
    fun loadRestoreTarget(
        db: Connection,
        workspaceId: UUID,
        kind: DesignKind,
        id: UUID,
        version: Int,
    ): RestoreTargetView {
        val headTable = if (kind == DesignKind.PAGE) "pages" else "shapes"
        val verTable = if (kind == DesignKind.PAGE) "page_versions" else "shape_versions"
        val sql =
            """
            SELECT h.name, h.revision, v.version, v.body_hash
              FROM $headTable h
              JOIN $verTable v ON v.workspace_id = h.workspace_id AND v.object_id = h.id
             WHERE h.workspace_id = ? AND h.id = ? AND v.version = ? AND v.status = 'DISCARDED'
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, id)
            st.setInt(PARAM_VERSION, version)
            st.executeQuery().use { rs ->
                if (!rs.next()) throw designNotFound(kind)
                val siteRev = if (kind == DesignKind.PAGE) readPageSiteStateInTx(db, workspaceId, id)?.revision else null
                RestoreTargetView(
                    id = id,
                    name = rs.getString("name"),
                    version = rs.getInt("version"),
                    hash = rs.getString("body_hash"),
                    revision = rs.getLong("revision"),
                    siteRevision = siteRev,
                )
            }
        }
    }

    /**
     * Shared visible-version selector for both `GET /pages-admin/{ws}/pages/{id}/preview` and
     * `LivePreviewCommand.mint` (#1354-r2.7): prefers accessible `DRAFT` when `canReadDrafts && authoringEnabled`,
     * otherwise `current_version`, when `requestedVersion` is omitted.
     */
    @Suppress("LongParameterList", "ReturnCount")
    fun selectVisiblePreviewVersion(
        db: Connection,
        repo: PostgresDesignRepository,
        address: DesignAddress,
        requestedVersion: Int?,
        canReadDrafts: Boolean,
        authoringEnabled: Boolean,
        visiblePageNames: Set<String>?,
    ): PreviewVersionSelection {
        val draftsPermitted = authoringEnabled && canReadDrafts
        val chosen =
            if (requestedVersion != null) {
                repo.find(address, requestedVersion)
            } else {
                findDefaultPreviewVersion(db, repo, address, draftsPermitted)
            } ?: return PreviewVersionSelection.NotFound
        if (chosen.status == DesignStatus.DISCARDED) return PreviewVersionSelection.NotFound
        if (visiblePageNames != null && chosen.head.name !in visiblePageNames) return PreviewVersionSelection.NotFound
        if (chosen.status == DesignStatus.DRAFT && !authoringEnabled) return PreviewVersionSelection.AuthoringDisabled
        if (chosen.status == DesignStatus.DRAFT && !canReadDrafts) return PreviewVersionSelection.NotFound
        return PreviewVersionSelection.Selected(chosen)
    }

    private fun findDefaultPreviewVersion(
        db: Connection,
        repo: PostgresDesignRepository,
        address: DesignAddress,
        draftsPermitted: Boolean,
    ): co.datapipelines.pages.DesignVersion? {
        val draftVer = if (draftsPermitted) findLatestDraftVersion(db, address) else null
        if (draftVer != null) return repo.find(address, draftVer)
        val currentVer = findCurrentPageVersion(db, address) ?: return null
        return repo.find(address, currentVer)
    }

    private fun findLatestDraftVersion(
        db: Connection,
        address: DesignAddress,
    ): Int? {
        val sql =
            "SELECT version FROM page_versions WHERE workspace_id = ? AND object_id = ? " +
                "AND status = 'DRAFT' ORDER BY version DESC LIMIT 1"
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, address.workspaceId)
            st.setObject(2, address.id)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else null }
        }
    }

    private fun findCurrentPageVersion(
        db: Connection,
        address: DesignAddress,
    ): Int? =
        db.prepareStatement("SELECT current_version FROM pages WHERE workspace_id = ? AND id = ?").use { st ->
            st.setObject(1, address.workspaceId)
            st.setObject(2, address.id)
            st.executeQuery().use { rs -> if (rs.next()) (rs.getObject(1) as? Number)?.toInt() else null }
        }

    /**
     * Resolves the logical site ID for an omitted `site_id` preview request (#1354-r2.2, #1354-r2.7).
     * When [requestedVersion] is omitted, resolves strictly from [selectVisiblePreviewVersion] (never
     * picking a `DISCARDED` or invisible `DRAFT` version). When [requestedVersion] is supplied, resolves
     * from that non-`DISCARDED` version so explicit `DRAFT` under `authoringEnabled = false` still reaches
     * `403 page.authoring_disabled`.
     */
    @Suppress("LongParameterList", "ReturnCount")
    fun resolvePreviewSiteId(
        db: Connection,
        repo: PostgresDesignRepository,
        address: DesignAddress,
        requestedVersion: Int?,
        canReadDrafts: Boolean,
        authoringEnabled: Boolean,
        visiblePageNames: Set<String>?,
    ): UUID {
        val versionNumber =
            if (requestedVersion != null) {
                requestedVersion
            } else {
                when (
                    val sel =
                        selectVisiblePreviewVersion(
                            db = db,
                            repo = repo,
                            address = address,
                            requestedVersion = null,
                            canReadDrafts = canReadDrafts,
                            authoringEnabled = authoringEnabled,
                            visiblePageNames = visiblePageNames,
                        )
                ) {
                    is PreviewVersionSelection.Selected -> sel.version.version
                    else -> return UUID(0L, 0L)
                }
            }
        val siteNameSql =
            "SELECT body_json->>'site' FROM page_versions " +
                "WHERE workspace_id = ? AND object_id = ? AND version = ? AND status <> 'DISCARDED'"
        val siteName =
            db.prepareStatement(siteNameSql).use { st ->
                st.setObject(1, address.workspaceId)
                st.setObject(2, address.id)
                st.setInt(PARAM_VERSION, versionNumber)
                st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            } ?: return UUID(0L, 0L)
        return db
            .prepareStatement("SELECT id FROM sites WHERE workspace_id = ? AND name = ?")
            .use { st ->
                st.setObject(1, address.workspaceId)
                st.setString(2, siteName)
                st.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else UUID(0L, 0L) }
            }
    }

    internal sealed interface PreviewVersionSelection {
        data class Selected(
            val version: co.datapipelines.pages.DesignVersion,
        ) : PreviewVersionSelection

        data object NotFound : PreviewVersionSelection

        data object AuthoringDisabled : PreviewVersionSelection
    }

    private fun designNotFound(kind: DesignKind): DatapipelinesException {
        val code = if (kind == DesignKind.PAGE) PagesErrorCodes.PAGE_NOT_FOUND else PagesErrorCodes.SHAPE_NOT_FOUND
        return DatapipelinesException(code, "Design not found")
    }

    private const val PARAM_VERSION = 3

    private fun parseStringArray(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val node = runCatching { JSON.readTree(raw) }.getOrNull() ?: return emptyList()
        return if (node.isArray) node.mapNotNull { if (it.isTextual) it.asText() else null } else emptyList()
    }
}
