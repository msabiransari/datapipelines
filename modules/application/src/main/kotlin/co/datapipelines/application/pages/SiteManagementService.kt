package co.datapipelines.application.pages

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.pages.AuthorityOperation
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.PagesBrandingValidator
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.PolicyRequest
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.SelectionMode
import co.datapipelines.pages.SelectionRequest
import co.datapipelines.pages.SiteNames
import co.datapipelines.pages.VerifiedBranding
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.util.UUID

/** Input for `PUT /sites/{site}/grants/{grantId}` (pipeline or record grant). */
data class SiteGrantInput(
    val source: String,
    val datasources: List<String>? = null,
    val storeBindingId: UUID? = null,
    val shape: String,
    val fields: List<String>,
    val predicate: String,
    val audience: String,
    val enabled: Boolean,
)

/** Result of `POST /sites/{site}/pages/{id}/{activate,deactivate}`. */
data class SitePageSelectionReceipt(
    val siteId: UUID,
    val pageId: UUID,
    val exposedVersion: Int?,
    val siteRevision: Long,
)

/**
 * Shared Application orchestration for all site settings, keyed approvals, exposure activation/deactivation,
 * and reconciliation commands (#1354 A2, B 240-276, 530-532, 540-543).
 */
@Suppress("LongParameterList", "TooManyFunctions")
class SiteManagementService(
    private val jdbc: JdbcOperations,
    private val writer: DesignWriter,
    private val siteCommands: SiteCommands,
    private val compilation: DesignCompilation,
    private val compatibility: DesignCompatibility,
    private val graphAdmission: PagesGraphAdmission,
    private val datasourceRegistry: DatasourceRegistry,
    private val policyPort: PolicyPort,
    private val protectedSelection: ProtectedSelectionPort,
    private val presentation: PagesPresentation,
    private val statusReader: SiteStatusReader,
    private val editorShapeMapping: EditorShapeMappingService?,
    private val reconciliation: SiteReconciliation?,
) {
    /** Creates a disabled site (`POST /sites`). Enforces `409 page.enrollment_required` and `409 page.conflict`. */
    fun createSite(
        workspaceId: UUID,
        name: String,
        authorize: () -> Unit,
    ): SiteHead = siteCommands.createDisabled(workspaceId, name, authorize)

    /** Sets or removes (`origin == null` after disable+drain) the site's external origin (`PUT /sites/{site}/origin`). */
    fun setOrigin(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        rawOrigin: String?,
        authorize: () -> Unit,
    ): Long {
        authorize()
        val normalized = rawOrigin?.let(SiteManagementSupport::normalizeOriginAuthority)
        return writer.site(
            workspaceId,
            preview = { db ->
                authorize()
                val state = SiteManagementSupport.requireSiteForUpdate(db, workspaceId, siteId, expectedRevision)
                if (normalized == null && state.enabled) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Disable site before removing origin")
                }
                if (normalized != null) SiteManagementSupport.checkOriginNotOwnedElsewhere(db, siteId, normalized)
            },
        ) { db ->
            authorize()
            val state = SiteManagementSupport.requireSiteForUpdate(db, workspaceId, siteId, expectedRevision)
            val currentOrigin = SiteManagementSupport.readSiteOrigin(db, workspaceId, siteId)
            if (currentOrigin == normalized) return@site state.revision
            if (normalized == null) {
                if (state.enabled) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Disable site before removing origin")
                }
                clearOriginAndBindings(db, workspaceId, siteId)
            } else {
                replaceSiteOrigin(db, workspaceId, siteId, normalized)
            }
            SiteManagementSupport.bumpSiteRevision(db, workspaceId, siteId, expectedRevision)
        }
    }

    /** Enables or disables a site (`PUT /sites/{site}/enabled`). */
    fun setEnabled(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        enabled: Boolean,
        authorize: () -> Unit,
    ): Long =
        if (enabled) {
            siteCommands.enableSite(workspaceId, siteId, expectedRevision, authorize)
        } else {
            siteCommands.disableSite(workspaceId, siteId, expectedRevision, authorize)
        }

    /** Sets or removes (`alt == null && pngBase64 == null`) site logo branding (`PUT /sites/{site}/branding`). */
    @Suppress("LongParameterList")
    fun setBranding(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        alt: String?,
        pngBase64: String?,
        authorize: () -> Unit,
    ): Long {
        authorize()
        val verified = validateBrandingPair(alt, pngBase64)
        val newJson = serializeBrandingJson(verified)
        return writer.site(
            workspaceId,
            preview = { db ->
                authorize()
                SiteManagementSupport.requireSiteForUpdate(db, workspaceId, siteId, expectedRevision)
            },
        ) { db ->
            authorize()
            val state = SiteManagementSupport.requireSiteForUpdate(db, workspaceId, siteId, expectedRevision)
            if (SiteManagementSupport.jsonEquals(state.brandingJson, newJson)) {
                return@site state.revision
            }
            val nextRev = SiteManagementSupport.bumpSiteRevision(db, workspaceId, siteId, expectedRevision)
            if (verified != null) insertBrandingAsset(db, siteId, verified, nextRev)
            db.prepareStatement("UPDATE sites SET branding_json = ?::jsonb WHERE workspace_id = ? AND id = ?").use { st ->
                var i = 1
                st.setString(i++, newJson)
                st.setObject(i++, workspaceId)
                st.setObject(i, siteId)
                check(st.executeUpdate() == 1)
            }
            nextRev
        }
    }

    /** Attaches or detaches (`attachRequest == null`) the site's content store (`PUT /sites/{site}/store`). */
    fun setStore(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        attachRequest: ContentStoreAttachRequest?,
        authorize: () -> Unit,
    ): Long {
        authorize()
        val stores =
            compatibility.contentStores
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_ENROLLMENT_REQUIRED, "Content store requires enrollment")
        return if (attachRequest == null) {
            stores.detach(workspaceId, siteId, expectedRevision, authorize = authorize)
        } else {
            stores.attach(attachRequest, compatibility.fleet, authorize = authorize)
        }
    }

    /** Sets or removes (`mode == null`) a keyed site policy (`PUT /sites/{site}/policies/{name}`). */
    @Suppress("LongParameterList")
    fun setPolicy(
        workspaceId: UUID,
        siteId: UUID,
        name: String,
        expectedRevision: Long,
        mode: String?,
        authorize: () -> Unit,
    ): Long {
        authorize()
        if (!SiteNames.valid(name)) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Invalid policy name")
        }
        if (mode != null && mode != "public") {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Unsupported policy mode '$mode'")
        }
        return writer.site(
            workspaceId,
            preview = { db ->
                authorize()
                SiteManagementSupport.requireSiteForUpdate(db, workspaceId, siteId, expectedRevision)
            },
        ) { db ->
            authorize()
            val state = SiteManagementSupport.requireSiteForUpdate(db, workspaceId, siteId, expectedRevision)
            val current = SiteManagementSupport.parseMutableMap(state.policiesJson)
            val desired = LinkedHashMap(current)
            if (mode == null) desired.remove(name) else desired[name] = mapOf("mode" to mode)
            if (desired == current) return@site state.revision
            val nextRev = SiteManagementSupport.bumpSiteRevision(db, workspaceId, siteId, expectedRevision)
            db.prepareStatement("UPDATE sites SET policies_json = ?::jsonb WHERE workspace_id = ? AND id = ?").use { st ->
                var i = 1
                st.setString(i++, SiteManagementSupport.writeJson(desired))
                st.setObject(i++, workspaceId)
                st.setObject(i, siteId)
                check(st.executeUpdate() == 1)
            }
            nextRev
        }
    }

    /** Sets or removes (`input == null`) a keyed site exposure grant (`PUT /sites/{site}/grants/{grantId}`). */
    @Suppress("LongParameterList")
    fun setGrant(
        workspaceId: UUID,
        siteId: UUID,
        grantId: UUID,
        expectedRevision: Long,
        input: SiteGrantInput?,
        authorize: () -> Unit,
    ): Long {
        authorize()
        return writer.site(
            workspaceId,
            preview = { db ->
                authorize()
                SiteManagementSupport.requireSiteForUpdate(db, workspaceId, siteId, expectedRevision)
                if (input != null) SiteManagementSupport.validateGrantInput(db, graphAdmission, workspaceId, siteId, grantId, input)
            },
        ) { db ->
            authorize()
            val state = SiteManagementSupport.requireSiteForUpdate(db, workspaceId, siteId, expectedRevision)
            val existing = SiteManagementSupport.readExistingGrant(db, workspaceId, siteId, grantId)
            if (input == null) {
                if (existing == null) return@site state.revision
                deleteSiteGrant(db, workspaceId, siteId, grantId)
                return@site SiteManagementSupport.bumpSiteRevision(db, workspaceId, siteId, expectedRevision)
            }
            if (hasExpiredSources(workspaceId, existing)) {
                throw DatapipelinesException(
                    PagesErrorCodes.PAGE_CONFLICT,
                    "Existing grant has expired source identity; remove it before approving a replacement",
                )
            }
            val validated = SiteManagementSupport.validateGrantInput(db, graphAdmission, workspaceId, siteId, grantId, input)
            if (existing != null && existing.matches(validated)) return@site state.revision
            val nextRev = SiteManagementSupport.bumpSiteRevision(db, workspaceId, siteId, expectedRevision)
            SiteManagementSupport.upsertGrant(db, workspaceId, siteId, grantId, validated, nextRev)
            nextRev
        }
    }

    /** Sets or removes (`shapeRef == null`) a keyed editor-shape mapping (`PUT /sites/{site}/editor-shapes/{type}`). */
    @Suppress("LongParameterList")
    fun setEditorShape(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        expectedRevision: Long,
        shapeRef: String?,
        approvedAddedPublicFields: Set<String> = emptySet(),
    ): Long {
        val service =
            editorShapeMapping
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_ENROLLMENT_REQUIRED, "Editor shape mappings require enrollment")
        val pin = shapeRef?.let { SiteManagementSupport.resolveReleasedShapePin(jdbc, workspaceId, it) }
        val approval =
            if (pin != null && approvedAddedPublicFields.isNotEmpty()) {
                PublicWideningApproval(workspaceId, siteId, recordType, pin, approvedAddedPublicFields)
            } else {
                null
            }
        return service.setMapping(
            workspaceId = workspaceId,
            siteId = siteId,
            recordType = recordType,
            expectedSiteRevision = expectedRevision,
            shapePin = pin,
            principal = principal,
            approval = approval,
        )
    }

    /** Activates an explicit released page version on a site (`POST /sites/{site}/pages/{id}/activate`). */
    @Suppress("LongParameterList")
    fun activatePage(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        version: Int,
        expectedRevision: Long,
        probeInputs: Map<String, String>?,
        authorize: () -> Unit,
    ): SitePageSelectionReceipt {
        authorize()
        val address = DesignAddress(workspaceId, DesignKind.PAGE, pageId)
        val (savedDigest, compiled) = loadReleasedPageForActivation(address, version)
        val unmet = presentation.unmetRequirements(requireNotNull(compiled.plan)).map { it.setting }.distinct()
        if (unmet.isNotEmpty()) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                "Missing deployment requirements: ${unmet.joinToString()}",
                mapOf("requirements" to unmet),
            )
        }
        checkActivationAuthorities(workspaceId, siteId, pageId, version, savedDigest)
        val approvedSources = PagesDeliveryServiceSupport.loadApprovedPipelineSources(jdbc, workspaceId, siteId)
        val route = requireNotNull(compiled.design.pageSummary).route
        val skeleton = PagesAuthoringService.routeSkeleton(route)
        val newRev =
            compilation.runReleaseProbe(address, compiled, probeInputs, approvedSources).use { session ->
                writer.site(
                    workspaceId,
                    preview = { db ->
                        authorize()
                        compilation.verifyFinalReleaseAuthority(address, compiled, session)
                        SiteManagementSupport.requireSiteForUpdate(db, workspaceId, siteId, expectedRevision)
                        SiteManagementSupport.checkSkeletonAvailable(db, siteId, pageId, skeleton)
                    },
                ) { db ->
                    authorize()
                    compilation.verifyFinalReleaseAuthority(address, compiled, session)
                    SiteManagementSupport.requireSiteForUpdate(db, workspaceId, siteId, expectedRevision)
                    SiteManagementSupport.checkSkeletonAvailable(db, siteId, pageId, skeleton)
                    upsertActiveRoute(db, workspaceId, siteId, pageId, version, route, skeleton)
                    SiteManagementSupport.bumpSiteRevision(db, workspaceId, siteId, expectedRevision)
                }
            }
        return SitePageSelectionReceipt(siteId, pageId, version, newRev)
    }

    /** Deactivates and removes the site route binding (`POST /sites/{site}/pages/{id}/deactivate`). */
    @Suppress("LongParameterList")
    fun deactivatePage(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        version: Int,
        expectedRevision: Long,
        authorize: () -> Unit,
    ): SitePageSelectionReceipt {
        authorize()
        val newRev =
            writer.site(
                workspaceId,
                preview = { db ->
                    authorize()
                    SiteManagementSupport.requireSiteForUpdate(db, workspaceId, siteId, expectedRevision)
                    SiteManagementSupport.requireExposedVersionMatch(db, workspaceId, siteId, pageId, version)
                },
            ) { db ->
                authorize()
                SiteManagementSupport.requireSiteForUpdate(db, workspaceId, siteId, expectedRevision)
                SiteManagementSupport.requireExposedVersionMatch(db, workspaceId, siteId, pageId, version)
                db
                    .prepareStatement(
                        "DELETE FROM site_routes WHERE workspace_id = ? AND site_id = ? AND page_id = ? AND exposed_version = ?",
                    ).use { st ->
                        var i = 1
                        st.setObject(i++, workspaceId)
                        st.setObject(i++, siteId)
                        st.setObject(i++, pageId)
                        st.setInt(i, version)
                        check(st.executeUpdate() == 1)
                    }
                SiteManagementSupport.bumpSiteRevision(db, workspaceId, siteId, expectedRevision)
            }
        return SitePageSelectionReceipt(siteId, pageId, null, newRev)
    }

    /** Reconciles a held workspace (`POST /sites/{site}/reconcile`) with pre-authority workspace confinement (#1354-r2.4). */
    fun reconcile(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        evidenceId: UUID,
        authorize: () -> Unit,
    ): SiteStatusOutcome {
        authorize()
        val svc =
            reconciliation
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Site reconciliation authority is unavailable")
        val res = svc.reconcile(workspaceId, siteId, expectedRevision, evidenceId, beforeAction = authorize)
        if (res.workspaceId != workspaceId) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
        }
        return statusReader.statusOrCompactReceipt(workspaceId, siteId, res.revision, beforeDisclosure = authorize)
    }

    private fun clearOriginAndBindings(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
    ) {
        listOf(
            "DELETE FROM site_origins WHERE workspace_id = ? AND site_id = ?",
            "DELETE FROM site_routes WHERE workspace_id = ? AND site_id = ?",
            "DELETE FROM site_exposure_grants WHERE workspace_id = ? AND site_id = ?",
        ).forEach { sql ->
            db.prepareStatement(sql).use { st ->
                st.setObject(1, workspaceId)
                st.setObject(2, siteId)
                st.executeUpdate()
            }
        }
    }

    private fun replaceSiteOrigin(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        normalized: String,
    ) {
        SiteManagementSupport.checkOriginNotOwnedElsewhere(db, siteId, normalized)
        db.prepareStatement("DELETE FROM site_origins WHERE workspace_id = ? AND site_id = ?").use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeUpdate()
        }
        db.prepareStatement("INSERT INTO site_origins(workspace_id, site_id, authority) VALUES (?, ?, ?)").use { st ->
            var i = 1
            st.setObject(i++, workspaceId)
            st.setObject(i++, siteId)
            st.setString(i, normalized)
            st.executeUpdate()
        }
    }

    private fun validateBrandingPair(
        alt: String?,
        pngBase64: String?,
    ): VerifiedBranding? {
        if (alt == null && pngBase64 == null) return null
        if (alt == null || pngBase64 == null) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Branding requires both alt and png_base64")
        }
        return PagesBrandingValidator.validate(alt, pngBase64)
    }

    private fun serializeBrandingJson(verified: VerifiedBranding?): String =
        if (verified == null) {
            "{}"
        } else {
            SiteManagementSupport.writeJson(
                mapOf(
                    "alt" to verified.alt,
                    "asset_hash" to verified.sha256Hex,
                    "width" to verified.width,
                    "height" to verified.height,
                ),
            )
        }

    private fun insertBrandingAsset(
        db: Connection,
        siteId: UUID,
        verified: VerifiedBranding,
        nextRev: Long,
    ) {
        db
            .prepareStatement(
                "INSERT INTO site_assets(site_id, asset_hash, media_type, bytes, byte_count) " +
                    "VALUES (?, ?, 'image/png', ?, ?) ON CONFLICT (site_id, asset_hash) DO NOTHING",
            ).use { st ->
                var i = 1
                st.setObject(i++, siteId)
                st.setString(i++, verified.sha256Hex)
                st.setBytes(i++, verified.bytes)
                st.setLong(i, verified.size.toLong())
                st.executeUpdate()
            }
        db
            .prepareStatement(
                "INSERT INTO site_release_assets(site_id, asset_hash, page_id, exposed_version, branding_revision) " +
                    "VALUES (?, ?, NULL, NULL, ?) ON CONFLICT DO NOTHING",
            ).use { st ->
                var i = 1
                st.setObject(i++, siteId)
                st.setString(i++, verified.sha256Hex)
                st.setLong(i, nextRev)
                st.executeUpdate()
            }
    }

    private fun hasExpiredSources(
        workspaceId: UUID,
        existing: ExistingGrant?,
    ): Boolean {
        val pipelineSources = existing?.takeIf { it.bindingId == null }?.internalSources.orEmpty()
        return pipelineSources.isNotEmpty() && !SiteManagementSupport.sourcesStillCurrent(datasourceRegistry, workspaceId, pipelineSources)
    }

    private fun deleteSiteGrant(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        grantId: UUID,
    ) {
        db.prepareStatement("DELETE FROM site_exposure_grants WHERE workspace_id = ? AND site_id = ? AND grant_id = ?").use { st ->
            var i = 1
            st.setObject(i++, workspaceId)
            st.setObject(i++, siteId)
            st.setObject(i, grantId)
            st.executeUpdate()
        }
    }

    @Suppress("LongParameterList")
    private fun upsertActiveRoute(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        version: Int,
        route: String,
        skeleton: String,
    ) {
        db
            .prepareStatement(
                """
                INSERT INTO site_routes(workspace_id, site_id, page_id, exposed_version, route, skeleton, active)
                VALUES (?, ?, ?, ?, ?, ?, true)
                ON CONFLICT (site_id, page_id)
                DO UPDATE SET exposed_version = EXCLUDED.exposed_version,
                              route = EXCLUDED.route,
                              skeleton = EXCLUDED.skeleton,
                              active = true
                """.trimIndent(),
            ).use { st ->
                var i = 1
                st.setObject(i++, workspaceId)
                st.setObject(i++, siteId)
                st.setObject(i++, pageId)
                st.setInt(i++, version)
                st.setString(i++, route)
                st.setString(i, skeleton)
                st.executeUpdate()
            }
    }

    private fun checkActivationAuthorities(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        version: Int,
        digest: String,
    ) {
        val pin = DesignPin("page", pageId.toString(), version, released = true, digest = digest)
        val selectionError = classifySelectionDecision(workspaceId, pin)
        if (selectionError != null) throw selectionError
        val policyError = classifyPolicyDecision(workspaceId, siteId, pin)
        if (policyError != null) throw policyError
    }

    private fun classifySelectionDecision(
        workspaceId: UUID,
        pin: DesignPin,
    ): DatapipelinesException? =
        when (
            val decision =
                protectedSelection.classify(
                    SelectionRequest(
                        workspaceId = workspaceId.toString(),
                        mode = SelectionMode.DIRECT,
                        channel = PagesChannel.REST,
                        candidate = pin,
                        resultingGraph = listOf(pin),
                        retainedSelections = emptyList(),
                        preparedGrants = emptyList(),
                        observedRevisions = emptyMap(),
                    ),
                )
        ) {
            SelectionDecision.Allowed -> {
                null
            }

            is SelectionDecision.ActivationConflict -> {
                DatapipelinesException(
                    PipelineErrorCodes.Versioning.PROMOTION_ACTIVATION_CONFLICT,
                    "Activation refused by protected selection guard",
                )
            }

            is SelectionDecision.UnresolvedRequirement -> {
                DatapipelinesException(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, decision.requirement)
            }

            SelectionDecision.ProviderUnavailable -> {
                DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Protected selection provider unavailable")
            }
        }

    private fun classifyPolicyDecision(
        workspaceId: UUID,
        siteId: UUID,
        pin: DesignPin,
    ): DatapipelinesException? =
        when (
            val policy =
                policyPort.check(
                    PolicyRequest(
                        workspaceId = workspaceId.toString(),
                        scope = siteId.toString(),
                        operation = AuthorityOperation.ACTIVATE,
                        channel = PagesChannel.REST,
                        purpose = ReadPurpose.SITE_READ,
                        resource = pin,
                        policyPins = emptyList(),
                    ),
                )
        ) {
            PolicyDecision.Approved -> {
                null
            }

            is PolicyDecision.Unresolved -> {
                DatapipelinesException(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, "Policy unresolved: ${policy.requirement}")
            }

            PolicyDecision.ProviderUnavailable -> {
                DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Policy provider unavailable")
            }
        }

    private fun loadReleasedPageForActivation(
        address: DesignAddress,
        version: Int,
    ): Pair<String, CompileResult.Compiled> =
        checkNotNull(
            jdbc.execute(
                ConnectionCallback { db ->
                    val saved =
                        PostgresDesignRepository(db, compatibility, false).find(address, version)
                            ?: throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Page version not found")
                    if (saved.status != DesignStatus.RELEASED) {
                        throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Only released page versions can be activated")
                    }
                    when (val res = compilation.compile(db, address, DesignOperation.RELEASE, BodyOrigin.STORED, saved.canonical)) {
                        is CompileResult.Compiled -> {
                            saved.digest to res
                        }

                        is CompileResult.LimitRefused -> {
                            throw DatapipelinesException(
                                PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
                                "Page exceeds ${res.setting.key}",
                                mapOf("setting" to res.setting.key),
                            )
                        }

                        is CompileResult.Invalid -> {
                            throw DesignRefusal(res.code, res.issues)
                        }

                        is CompileResult.Conflict -> {
                            throw DesignRefusal(res.code, res.issues)
                        }

                        is CompileResult.Incompatible -> {
                            throw DesignRefusal(res.code, res.issues)
                        }

                        CompileResult.ProviderUnavailable -> {
                            throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Source metadata unavailable")
                        }
                    }
                },
            ),
        )
}
