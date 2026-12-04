package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.EndpointBodyContract
import co.datapipelines.application.endpoints.EndpointKeyCount
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointPath
import co.datapipelines.application.endpoints.EndpointPromotionImport
import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.release.StepObject
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * The API as a promotion row (level 2; promotion-tree-walk D4, R8, R10 level 2) — the sender's builder of one API step's
 * entries and the receiver's call into [EndpointPromotionImport], in one place: one subject, what an API entry means on
 * the wire and how the receiver stores it.
 *
 * An API travels as its OWN step, never with its pipeline (O10): one route per step, every RELEASED number above the
 * target's, each entry the stored release at the source's number with its stored hash and ONE `pins` row naming the
 * pipeline release it pins. Nothing about keys travels (#1153, D5): who may call the route is decided on the receiver, by
 * its own bindings, and the receiver answers only how many (R9).
 */
class EndpointPromotion(
    private val versions: PublishedEndpointVersionRepository,
    /** #786 F.2 — the receiver-only import; constructed for this one collaborator, never a bean. */
    private val importer: EndpointPromotionImport,
    /** R9 — the receiver's two numbers of a created route; it reads bindings and writes none. */
    private val keyCounter: EndpointKeyCount,
) {
    // ---------------------------------------------------------------------------------------
    // Sender
    // ---------------------------------------------------------------------------------------

    /**
     * The entry of release [version] of the route [routeKey] — `pins` NOT included (the payload builder appends them as
     * for every family): the stored release's number, hash and four hashed fields, `method` written for a GET too. Null
     * when that version is not RELEASED here (a planning race the press reports as the API's not-found).
     */
    fun entryOf(
        workspaceId: UUID,
        routeKey: String,
        version: Int,
    ): ObjectNode? {
        val route = EndpointRouteKey.parse(routeKey) ?: return null
        val stored =
            versions
                .findByPath(workspaceId, route.path, version, route.method)
                ?.second
                ?.takeIf { it.status == PipelineVersionStatus.RELEASED } ?: return null
        val entry =
            PromotionWire.EndpointEntry(
                path = route.path,
                method = route.method.name,
                version = stored.version,
                bodyHash = stored.bodyHash,
                pipeline = stored.body.pipelineName,
                pipelineVersion = stored.body.pipelineVersion,
                timeoutSeconds = stored.body.timeoutSeconds,
                description = stored.body.description,
            )
        return MAPPER.valueToTree(entry)
    }

    // ---------------------------------------------------------------------------------------
    // Receiver
    // ---------------------------------------------------------------------------------------

    /** The API family's step port: every read, check and write is [EndpointPromotionImport]'s. */
    fun stepPort(): PromotionStepPort = EndpointStepPort(importer, keyCounter)

    companion object {
        private val MAPPER = ObjectMapper()

        /** `details.reason` of an API number the target holds otherwise: the receiver's, and the sender's rank 8. */
        const val REASON_VERSION_TAKEN = EndpointPromotionImport.REASON_VERSION_TAKEN

        /** O11's sentence for the sender's rank 8: the receiver's own words, from the one place they are written. */
        fun versionTakenMessage(
            route: String,
            version: Int,
        ): String = EndpointPromotionImport.versionTakenMessage(route, version)

        /**
         * #1040 — what this build's receiver half imports of a method-bearing route, still advertised in its inventory for
         * a sender older than #523 ([PromotionWire.Inventory.endpointCapabilities]); this build's sender reads the level.
         * Every mutation method, exactly pinned, every body mode; it promises no bind (#1153).
         */
        val CAPABILITIES: PromotionWire.EndpointCapabilities =
            PromotionWire.EndpointCapabilities(
                methods = EndpointMethod.ALL.filter { it.isMutation }.map { it.name },
                exactPin = true,
                requestBodyModes = EndpointBodyContract.Mode.entries.map { it.wire },
            )
    }
}

/**
 * level 2 (R7, R8) — the API family's part in saving a step, through [EndpointPromotionImport]. An entry's id is its ROUTE
 * KEY; the release it reads carries the sent path, method, number, hash and four fields, and the parsed pattern.
 */
class EndpointStepPort(
    private val importer: EndpointPromotionImport,
    private val keyCounter: EndpointKeyCount,
) : PromotionStepPort {
    override val family = FamilyKey.API_ENDPOINT

    /** One API release as read: the import's release and the parsed path. */
    data class Read(
        val release: EndpointPromotionImport.Release,
        val parsed: EndpointPath.Parsed,
    )

    private fun StepItem.api() = read as Read

    /**
     * R7.2 / R8 (a) — the path parsed by the publish route's rule (its three refusals as they are), then ONE spelling: a
     * parsed pattern that is another string than the sent `path` (an `/api` alias) is `step_malformed` / `entry_invalid`;
     * then the hash recomputed by the ONE expression. The body names one pin, the pipeline release.
     */
    override fun read(
        workspaceId: UUID,
        entry: PromotionStepShape.Entry,
    ): StepItem {
        val body = entry.body
        val path = body.get("path").asText()
        val method = checkNotNull(EndpointMethod.of(body.get("method").asText())) { "row 8 admits the four words only" }
        val parsed = importer.parse(path)
        if (parsed.pattern != path) {
            throw PromotionStepShape.malformed(
                PromotionStepShape.REASON_ENTRY_INVALID,
                "arm" to PromotionFamilies.arm(family),
                "path" to "${PromotionFamilies.arm(family)}[${entry.index}].path",
            )
        }
        val release =
            EndpointPromotionImport.Release(
                method = method,
                path = path,
                version = entry.version,
                bodyHash = body.get("body_hash").asText(),
                body =
                    EndpointVersionBody(
                        pipelineName = body.get("pipeline").asText(),
                        pipelineVersion = body.get("pipeline_version").intValue(),
                        timeoutSeconds = body.get("timeout_seconds").intValue(),
                        description = body.get("description").asText(),
                    ),
            )
        importer.refuseHashMismatch(release)
        val pin = StepPinKey(FamilyKey.PIPELINE, release.body.pipelineName, release.body.pipelineVersion)
        return StepItem(entry, release.bodyHash, entry.id, setOf(pin), Read(release, parsed))
    }

    override fun storedVersion(
        workspaceId: UUID,
        id: String,
        version: Int,
    ): StepStoredVersion? {
        val route = EndpointRouteKey.parse(id) ?: return null
        return importer.storedAt(workspaceId, route.method, route.path, version)?.let { StepStoredVersion(it.released, it.bodyHash) }
    }

    override fun storedObject(
        workspaceId: UUID,
        id: String,
    ): StepObject? {
        val route = EndpointRouteKey.parse(id) ?: return null
        return importer.storedRoute(workspaceId, route.method, route.path)?.let { StepObject(it.currentVersion) }
    }

    /** Nothing pins an API: no pin key ever resolves to one. */
    override fun identityOf(
        workspaceId: UUID,
        key: String,
    ): String? = null

    override fun lockForSave(
        workspaceId: UUID,
        ids: Collection<String>,
    ) {
        ids.mapNotNull(EndpointRouteKey::parse).forEach { importer.lockRoute(workspaceId, it.method, it.path) }
    }

    override fun prepareRow(
        workspaceId: UUID,
        highest: StepItem,
        stored: Boolean,
        actor: UUID,
    ): Boolean {
        if (stored) return false
        importer.createRoute(workspaceId, highest.api().parsed, highest.api().release, actor)
        return true
    }

    override fun land(
        workspaceId: UUID,
        item: StepItem,
        actor: UUID,
    ) = importer.land(workspaceId, item.api().parsed, item.api().release, actor)

    override fun conflict(
        workspaceId: UUID,
        item: StepItem,
    ): RuntimeException = importer.conflict(item.api().release)

    override fun missingDependency(
        item: StepItem,
        pin: PlannedPin,
    ): RuntimeException = importer.missingPipelineVersion(item.api().release)

    override fun setPointer(
        workspaceId: UUID,
        highest: StepItem,
    ) = importer.setPointerIfNone(workspaceId, highest.api().release)

    /**
     * R9 — the two numbers of a route this step CREATED, by [EndpointKeyCount]: for a method other than GET both are 0 and
     * nothing is read; for a GET, the deciding nodes of the route's pattern among the workspace's own bindings and the keys
     * bound there that would be served now.
     */
    override fun keyCount(
        workspaceId: UUID,
        item: StepItem,
    ): KeyCount =
        keyCounter.of(workspaceId, item.api().release.method, item.api().parsed).let {
            KeyCount(callableKeys = it.callableKeys, boundNodes = it.boundNodes)
        }
}
