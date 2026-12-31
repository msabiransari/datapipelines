package co.datapipelines.application.pages

import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.LivePreviewAuthResult
import co.datapipelines.pages.LivePreviewAuthorizationPort
import co.datapipelines.pages.LivePreviewModeAuthorizationPort
import co.datapipelines.pages.LiveQueryValidationResult
import co.datapipelines.pages.LiveQueryValidator
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesSourceDescriptors
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.PreviewCompiledScope
import co.datapipelines.pages.PreviewHandoffPort
import co.datapipelines.pages.PreviewMintResult
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.RefusingLivePreviewAuthorizationPort
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceReadPin
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.util.UUID

/** Request to mint a single-use live preview handoff token (P7 A3, B §8). */
data class LivePreviewMintRequest
    @JvmOverloads
    constructor(
        val workspaceId: UUID,
        val siteId: UUID,
        val pageId: UUID,
        val requestedVersion: Int? = null,
        val expectedBodyHash: String? = null,
        val rawQuery: Map<String, List<String>> = emptyMap(),
        val detail: String? = null,
        val sessionId: String? = null,
        val actorId: UUID? = null,
        val channel: PagesChannel = PagesChannel.UI,
        val ttlSeconds: Long = DEFAULT_HANDOFF_TTL_SECONDS,
        val recordsMode: PreviewRecordsMode = PreviewRecordsMode.PUBLISHED,
        val beforeFinalAuthorityCheck: (() -> Unit)? = null,
    ) {
        companion object {
            const val DEFAULT_HANDOFF_TTL_SECONDS = 60L
        }
    }

/** Result of [LivePreviewCommand.mint]. */
sealed interface LivePreviewMintOutcome {
    data class Minted(
        val token: String,
        val expiresAtEpochSeconds: Long,
        val snapshot: PreviewSnapshot,
        val previewOrigin: NormalizedOrigin,
    ) : LivePreviewMintOutcome

    data class Refused(
        val status: Int,
        val code: String,
        val message: String,
        val setting: String? = null,
    ) : LivePreviewMintOutcome
}

/**
 * Coordinates interactive live preview handoff minting (P7 A3, B §§4, 8, 519):
 * pre-admission & pre-write authorization checks, P2 saved-version resolution, B 519 continuity hold,
 * P3 local-money eligibility, P6 canonical query validation, working editorial mapping visibility,
 * and closed B §8 snapshot persistence via [PreviewHandoffPort].
 */
@Suppress("LongParameterList", "TooManyFunctions")
class LivePreviewCommand(
    private val jdbc: JdbcOperations,
    private val compilation: DesignCompilation,
    private val compatibility: DesignCompatibility,
    private val presentation: PagesPresentation,
    private val authoringEnabled: Boolean,
    private val installationId: UUID?,
    private val previewOrigin: NormalizedOrigin?,
    private val handoffPort: PreviewHandoffPort?,
    private val authPort: LivePreviewAuthorizationPort = RefusingLivePreviewAuthorizationPort,
    private val continuityHeld: (UUID) -> Boolean = { false },
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_PER_SECOND },
    private val continuity: WorkspaceContinuity? = null,
) {
    @Suppress("ReturnCount")
    fun mint(request: LivePreviewMintRequest): LivePreviewMintOutcome {
        val caller =
            when (val admitted = authorizeCaller(request)) {
                null -> return unavailable()
                is AuthCheck.Denied -> return admitted.refusal
                is AuthCheck.Allowed -> admitted.admitted
            }
        val origin = previewOrigin
        val instId = installationId
        val store = handoffPort
        if (origin == null || instId == null) {
            return refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_REQUIREMENT_MISSING, "Mixed preview origin is not configured")
        }
        val pin =
            when (val pinOutcome = pinContinuity(request.workspaceId)) {
                is PinOutcome.Refused -> return pinOutcome.refusal
                is PinOutcome.Ready -> pinOutcome.pin
            }
        val generation = store?.currentGeneration() ?: return unavailable()
        val validated =
            when (val loaded = loadAndValidateDesign(request, caller)) {
                is LoadedDesign.Failed -> return loaded.refusal
                is LoadedDesign.Ready -> loaded
            }
        request.beforeFinalAuthorityCheck?.invoke()
        val refreshedCaller =
            when (val preWrite = recheckBeforeWrite(request, validated, pin)) {
                is RecheckOutcome.Refused -> return preWrite.refusal
                is RecheckOutcome.Allowed -> preWrite.admitted
            }
        return persistSnapshot(request, refreshedCaller, validated, instId, origin, store, generation)
    }

    private sealed interface RecheckOutcome {
        data class Allowed(
            val admitted: LivePreviewAuthResult.Admitted,
        ) : RecheckOutcome

        data class Refused(
            val refusal: LivePreviewMintOutcome.Refused,
        ) : RecheckOutcome
    }

    @Suppress("ReturnCount")
    private fun recheckBeforeWrite(
        request: LivePreviewMintRequest,
        validated: LoadedDesign.Ready,
        pin: WorkspaceReadPin?,
    ): RecheckOutcome {
        // Pre-write authorization, saved-version/hash/draft-visibility, and continuity recheck before Redis write.
        val recheck = authorizeCaller(request, validated.version, validated.compiledScope) ?: return RecheckOutcome.Refused(unavailable())
        if (recheck is AuthCheck.Denied) return RecheckOutcome.Refused(recheck.refusal)
        val refreshed = (recheck as AuthCheck.Allowed).admitted
        val visibilityRefusal = verifyVersionEligibility(validated.version, refreshed)
        if (visibilityRefusal != null) return RecheckOutcome.Refused(visibilityRefusal)
        val persistedRefusal = verifyPersistedVersionUnchanged(request, validated)
        if (persistedRefusal != null) return RecheckOutcome.Refused(persistedRefusal)
        val pinRefusal = revalidateContinuity(pin)
        if (pinRefusal != null) return RecheckOutcome.Refused(pinRefusal)
        return RecheckOutcome.Allowed(refreshed)
    }

    @Suppress("ReturnCount")
    private fun verifyVersionEligibility(
        saved: DesignVersion,
        caller: LivePreviewAuthResult.Admitted,
    ): LivePreviewMintOutcome.Refused? {
        if (saved.status == DesignStatus.DISCARDED) return notFound()
        val visible = caller.visiblePageNames
        if (visible != null && saved.head.name !in visible) return notFound()
        if (saved.status == DesignStatus.DRAFT && !authoringEnabled) {
            return refused(HTTP_FORBIDDEN, PagesErrorCodes.PAGE_AUTHORING_DISABLED, "Authoring disabled")
        }
        if (saved.status == DesignStatus.DRAFT && !caller.canReadDrafts) return notFound()
        return null
    }

    private fun verifyPersistedVersionUnchanged(
        request: LivePreviewMintRequest,
        validated: LoadedDesign.Ready,
    ): LivePreviewMintOutcome.Refused? =
        jdbc.execute(
            ConnectionCallback { db ->
                if (!siteMatchesLogicalSite(db, request.workspaceId, request.siteId, validated.compiledScope.logicalSiteName)) {
                    return@ConnectionCallback notFound()
                }
                val address = DesignAddress(request.workspaceId, DesignKind.PAGE, request.pageId)
                val current = PostgresDesignRepository(db, compatibility, false).find(address, validated.version.version)
                when {
                    current == null || current.status == DesignStatus.DISCARDED -> {
                        notFound()
                    }

                    current.digest != validated.version.digest || current.status != validated.version.status -> {
                        refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_CONFLICT, "Page version changed before preview mint")
                    }

                    else -> {
                        null
                    }
                }
            },
        )

    @Suppress("LongParameterList", "ReturnCount")
    private fun persistSnapshot(
        request: LivePreviewMintRequest,
        caller: LivePreviewAuthResult.Admitted,
        validated: LoadedDesign.Ready,
        instId: UUID,
        origin: NormalizedOrigin,
        store: PreviewHandoffPort,
        generation: Long,
    ): LivePreviewMintOutcome {
        val now = nowEpochSeconds()
        val requestedTtl = request.ttlSeconds.coerceIn(1L, MAX_HANDOFF_TTL_SECONDS)
        val sessionRemaining = caller.sessionExpiresAtEpochSeconds?.let { it - now }
        if (sessionRemaining != null && sessionRemaining <= 0L) {
            return refused(HTTP_UNAUTHORIZED, "auth.session.invalid", "Sign in")
        }
        val ttl = if (sessionRemaining != null) minOf(requestedTtl, sessionRemaining) else requestedTtl
        val snapshot =
            PreviewSnapshot(
                handoffId = UUID.randomUUID(),
                installationId = instId,
                workspaceId = request.workspaceId,
                siteId = request.siteId,
                pageId = request.pageId,
                pageVersion = validated.version.version,
                bodyHash = validated.version.digest,
                actorId = caller.actorId,
                sessionId = caller.sessionId,
                channel = caller.channel,
                query = validated.canonicalQuery,
                positions = validated.pages,
                detail = request.detail,
                createdAtEpochSeconds = now,
                expiresAtEpochSeconds = now + ttl,
                recoveryGeneration = generation,
                recordsMode = request.recordsMode,
            )
        return when (val minted = store.mint(snapshot, ttl)) {
            is PreviewMintResult.Minted -> {
                LivePreviewMintOutcome.Minted(minted.token, minted.expiresAtEpochSeconds, snapshot, origin)
            }

            PreviewMintResult.Busy -> {
                refused(HTTP_TOO_MANY_REQUESTS, PagesErrorCodes.PAGE_BUSY, "Preview store busy")
            }

            PreviewMintResult.Unavailable -> {
                unavailable()
            }
        }
    }

    private sealed interface PinOutcome {
        data class Ready(
            val pin: WorkspaceReadPin?,
        ) : PinOutcome

        data class Refused(
            val refusal: LivePreviewMintOutcome.Refused,
        ) : PinOutcome
    }

    private fun pinContinuity(workspaceId: UUID): PinOutcome {
        if (continuityHeld(workspaceId)) {
            return PinOutcome.Refused(
                refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_RECOVERY_HOLD, "Workspace is under continuity recovery hold"),
            )
        }
        val c = continuity ?: return PinOutcome.Ready(null)
        return try {
            PinOutcome.Ready(c.pin(workspaceId))
        } catch (ex: DatapipelinesException) {
            PinOutcome.Refused(refused(PagesErrorCodes.status(ex.code), ex.code, ex.message ?: ex.code))
        }
    }

    private fun revalidateContinuity(pin: WorkspaceReadPin?): LivePreviewMintOutcome.Refused? {
        if (pin == null) return null
        val c = continuity ?: return null
        return try {
            c.revalidate(pin)
            null
        } catch (ex: DatapipelinesException) {
            refused(PagesErrorCodes.status(ex.code), ex.code, ex.message ?: ex.code)
        }
    }

    private sealed interface AuthCheck {
        data class Allowed(
            val admitted: LivePreviewAuthResult.Admitted,
        ) : AuthCheck

        data class Denied(
            val refusal: LivePreviewMintOutcome.Refused,
        ) : AuthCheck
    }

    @Suppress("ReturnCount")
    private fun authorizeCaller(
        request: LivePreviewMintRequest,
        version: DesignVersion? = null,
        compiledScope: PreviewCompiledScope? = null,
    ): AuthCheck? {
        val auth =
            when {
                authPort is LivePreviewModeAuthorizationPort && version != null && compiledScope != null -> {
                    authPort.authorizeForCompiledScope(
                        workspaceId = request.workspaceId,
                        siteId = request.siteId,
                        pageId = request.pageId,
                        pageVersion = version.version,
                        bodyHash = version.digest,
                        sessionId = request.sessionId,
                        actorId = request.actorId,
                        recordsMode = request.recordsMode,
                        scope = compiledScope,
                    )
                }

                authPort is LivePreviewModeAuthorizationPort -> {
                    authPort.authorizeForMode(
                        workspaceId = request.workspaceId,
                        siteId = request.siteId,
                        pageId = request.pageId,
                        sessionId = request.sessionId,
                        actorId = request.actorId,
                        recordsMode = request.recordsMode,
                    )
                }

                else -> {
                    authPort.authorize(
                        request.workspaceId,
                        request.siteId,
                        request.pageId,
                        request.sessionId,
                        request.actorId,
                    )
                }
            }
        return when (auth) {
            is LivePreviewAuthResult.Admitted -> AuthCheck.Allowed(auth)
            LivePreviewAuthResult.Unauthenticated -> AuthCheck.Denied(refused(HTTP_UNAUTHORIZED, "auth.session.invalid", "Sign in"))
            LivePreviewAuthResult.RoleDenied -> AuthCheck.Denied(refused(HTTP_FORBIDDEN, "auth.role_required", "Role required"))
            is LivePreviewAuthResult.DelegatedDenied -> AuthCheck.Denied(refused(auth.status, auth.code, auth.message))
            LivePreviewAuthResult.NotVisible -> AuthCheck.Denied(notFound())
            LivePreviewAuthResult.Unavailable -> null
        }
    }

    private sealed interface LoadedDesign {
        data class Ready(
            val version: DesignVersion,
            val canonicalQuery: Map<String, String>,
            val pages: Map<String, Int>,
            val compiledScope: PreviewCompiledScope,
        ) : LoadedDesign

        data class Failed(
            val refusal: LivePreviewMintOutcome.Refused,
        ) : LoadedDesign
    }

    @Suppress("ReturnCount")
    private fun loadAndValidateDesign(
        request: LivePreviewMintRequest,
        caller: LivePreviewAuthResult.Admitted,
    ): LoadedDesign =
        checkNotNull(
            jdbc.execute(
                ConnectionCallback { db ->
                    if (!siteAndWorkspaceActive(db, request.workspaceId, request.siteId)) {
                        return@ConnectionCallback LoadedDesign.Failed(notFound())
                    }
                    val resolved = resolveSavedVersion(db, request, caller)
                    if (resolved is VersionLookup.Failed) return@ConnectionCallback LoadedDesign.Failed(resolved.refusal)
                    val saved = (resolved as VersionLookup.Found).version
                    if (request.expectedBodyHash != null && request.expectedBodyHash != saved.digest) {
                        return@ConnectionCallback LoadedDesign.Failed(
                            refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_CONFLICT, "Page version digest has changed"),
                        )
                    }
                    compileAndCheckInputs(db, request, saved)
                },
            ),
        )

    @Suppress("ReturnCount")
    private fun compileAndCheckInputs(
        db: Connection,
        request: LivePreviewMintRequest,
        saved: DesignVersion,
    ): LoadedDesign {
        val result =
            compilation.compile(db, saved.head.address, DesignOperation.VALIDATE, BodyOrigin.STORED, saved.canonical)
        if (result is CompileResult.LimitRefused) {
            return LoadedDesign.Failed(
                refused(HTTP_CONTENT_TOO_LARGE, PagesErrorCodes.PAGE_LIMIT_EXCEEDED, "Limit exceeded", result.setting.key),
            )
        }
        if (result !is CompileResult.Compiled || result.pins != saved.pins) {
            return LoadedDesign.Failed(refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_CONFLICT, "Page pins changed"))
        }
        val plan = requireNotNull(result.plan)
        if (presentation.unmetRequirements(plan).isNotEmpty()) {
            return LoadedDesign.Failed(
                refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_REQUIREMENT_MISSING, "Deployment currency is not configured"),
            )
        }
        val queryCheck = LiveQueryValidator.validate(result, request.rawQuery)
        if (queryCheck is LiveQueryValidationResult.Invalid) {
            return LoadedDesign.Failed(refused(HTTP_BAD_REQUEST, PagesErrorCodes.PAGE_INVALID_REQUEST, queryCheck.reason))
        }
        val validQuery = queryCheck as LiveQueryValidationResult.Valid
        val pageSummary = requireNotNull(result.design.pageSummary)
        if (!siteMatchesLogicalSite(db, request.workspaceId, request.siteId, pageSummary.site)) {
            return LoadedDesign.Failed(notFound())
        }
        val detailError = checkDetailSlug(request.detail, pageSummary.route)
        if (detailError != null) return LoadedDesign.Failed(detailError)
        val catalog = PagesSourceDescriptors.from(result)
        val compiledScope =
            PreviewCompiledScope(
                logicalSiteName = pageSummary.site,
                pipelineBindings = catalog?.pipelineBindings.orEmpty(),
                recordBindings = catalog?.recordBindings.orEmpty(),
            )
        val recordTypes = compiledScope.recordBindings.mapTo(linkedSetOf()) { it.recordType }
        if (authPort !is LivePreviewModeAuthorizationPort &&
            request.recordsMode == PreviewRecordsMode.WORKING &&
            !editorialMappingsVisible(db, request.workspaceId, request.siteId, recordTypes)
        ) {
            return LoadedDesign.Failed(notFound())
        }
        val flatQuery = request.rawQuery.entries.associate { (k, v) -> k to v.firstOrNull().orEmpty() }
        return LoadedDesign.Ready(saved, flatQuery, validQuery.pages, compiledScope)
    }

    private fun checkDetailSlug(
        detail: String?,
        route: String,
    ): LivePreviewMintOutcome.Refused? {
        val hasPlaceholder = route.contains('{')
        if (!hasPlaceholder && detail != null) {
            return refused(HTTP_BAD_REQUEST, PagesErrorCodes.PAGE_INVALID_REQUEST, "Route does not accept detail slug")
        }
        if (detail != null && !SLUG_PATTERN.matches(detail)) {
            return refused(HTTP_BAD_REQUEST, PagesErrorCodes.PAGE_INVALID_REQUEST, "Invalid detail slug")
        }
        return null
    }

    private fun editorialMappingsVisible(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        types: Set<String>,
    ): Boolean {
        if (types.isEmpty()) return true
        val sql = "SELECT COUNT(*) FROM site_editor_shapes WHERE workspace_id = ? AND site_id = ? AND editor_type = ?"
        return types.all { editorType ->
            db.prepareStatement(sql).use { st ->
                var idx = 1
                st.setObject(idx++, workspaceId)
                st.setObject(idx++, siteId)
                st.setString(idx, editorType)
                st.executeQuery().use { rs -> rs.next() && rs.getInt(1) == 1 }
            }
        }
    }

    private sealed interface VersionLookup {
        data class Found(
            val version: DesignVersion,
        ) : VersionLookup

        data class Failed(
            val refusal: LivePreviewMintOutcome.Refused,
        ) : VersionLookup
    }

    @Suppress("ReturnCount")
    private fun resolveSavedVersion(
        db: Connection,
        request: LivePreviewMintRequest,
        caller: LivePreviewAuthResult.Admitted,
    ): VersionLookup {
        val address = DesignAddress(request.workspaceId, DesignKind.PAGE, request.pageId)
        val repo = PostgresDesignRepository(db, compatibility, false)
        val draftsPermitted = authoringEnabled && caller.canReadDrafts
        val chosen =
            if (request.requestedVersion != null) {
                repo.find(address, request.requestedVersion)
            } else {
                findDefaultVersion(db, repo, address, draftsPermitted)
            } ?: return VersionLookup.Failed(notFound())

        if (chosen.status == DesignStatus.DISCARDED) return VersionLookup.Failed(notFound())
        val visible = caller.visiblePageNames
        if (visible != null && chosen.head.name !in visible) {
            return VersionLookup.Failed(notFound())
        }
        if (chosen.status == DesignStatus.DRAFT && !authoringEnabled) {
            return VersionLookup.Failed(refused(HTTP_FORBIDDEN, PagesErrorCodes.PAGE_AUTHORING_DISABLED, "Authoring disabled"))
        }
        if (chosen.status == DesignStatus.DRAFT && !caller.canReadDrafts) {
            return VersionLookup.Failed(notFound())
        }
        return VersionLookup.Found(chosen)
    }

    private fun findDefaultVersion(
        db: Connection,
        repo: PostgresDesignRepository,
        address: DesignAddress,
        draftsPermitted: Boolean,
    ): DesignVersion? {
        val sql =
            """
            SELECT h.current_version,
                   (SELECT v.version FROM page_versions v
                     WHERE v.workspace_id = h.workspace_id AND v.object_id = h.id AND v.status = 'DRAFT'
                     ORDER BY v.version DESC LIMIT 1) AS draft_version
              FROM pages h
             WHERE h.workspace_id = ? AND h.id = ?
            """.trimIndent()
        val targetVersion =
            db.prepareStatement(sql).use { st ->
                st.setObject(1, address.workspaceId)
                st.setObject(2, address.id)
                st.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    val draft = rs.getObject("draft_version") as? Number
                    val current = rs.getObject("current_version") as? Number
                    if (draftsPermitted && draft != null) draft.toInt() else current?.toInt()
                }
            } ?: return null
        return repo.find(address, targetVersion)
    }

    private fun siteMatchesLogicalSite(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        logicalSiteName: String,
    ): Boolean =
        db
            .prepareStatement(
                """
                SELECT 1 FROM sites s
                  JOIN workspaces w ON w.id = s.workspace_id
                 WHERE s.workspace_id = ? AND s.id = ? AND s.name = ?
                   AND NOT w.is_deleted AND w.deactivated_at IS NULL
                """.trimIndent(),
            ).use { st ->
                var idx = 1
                st.setObject(idx++, workspaceId)
                st.setObject(idx++, siteId)
                st.setString(idx, logicalSiteName)
                st.executeQuery().use { it.next() }
            }

    private fun siteAndWorkspaceActive(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
    ): Boolean =
        db
            .prepareStatement(
                """
                SELECT 1 FROM sites s
                  JOIN workspaces w ON w.id = s.workspace_id
                 WHERE s.workspace_id = ? AND s.id = ? AND NOT w.is_deleted AND w.deactivated_at IS NULL
                """.trimIndent(),
            ).use { st ->
                st.setObject(1, workspaceId)
                st.setObject(2, siteId)
                st.executeQuery().use { it.next() }
            }

    private fun notFound() = refused(HTTP_NOT_FOUND, PagesErrorCodes.PAGE_NOT_FOUND, "Page not found")

    private fun unavailable() = refused(HTTP_SERVICE_UNAVAILABLE, PagesErrorCodes.PAGE_UNAVAILABLE, "Live preview unavailable")

    private fun refused(
        status: Int,
        code: String,
        message: String,
        setting: String? = null,
    ) = LivePreviewMintOutcome.Refused(status, code, message, setting)

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
        const val MAX_HANDOFF_TTL_SECONDS = 300L
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
        const val HTTP_CONFLICT = 409
        const val HTTP_CONTENT_TOO_LARGE = 413
        const val HTTP_TOO_MANY_REQUESTS = 429
        const val HTTP_SERVICE_UNAVAILABLE = 503
        val SLUG_PATTERN = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    }
}
