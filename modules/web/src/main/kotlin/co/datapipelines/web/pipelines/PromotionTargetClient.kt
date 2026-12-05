package co.datapipelines.web.pipelines

import co.datapipelines.auth.PromotionProperties
import co.datapipelines.auth.PromotionServerKeyFilter
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.JsonNode
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * The SENDER's HTTP client for its one configured target (versioning §10, §10.6).
 *
 * The JDK's own `java.net.http.HttpClient` — the repo carries no outbound HTTP client and no
 * dependency needs adding for three calls. Every call presents
 * `DP-Promotion-Key`; nothing else does, and the key never reaches a log line here or
 * anywhere else.
 *
 * ## The target's refusal is the caller's refusal
 * A 4xx from the receiver carries a §13 error envelope that already says exactly what went
 * wrong — `pipeline.promotion.target_is_authoring`, `pipeline.import.missing_datasource`,
 * `pipeline.version.conflict`. Re-labelling it here would hide the receiver's own diagnosis
 * behind a generic "promotion failed", so the code, message and details are re-raised
 * verbatim with `details.target` naming which deployment refused. Transport failures — an
 * unreachable target, a timeout, a non-JSON body — are a different thing entirely and get
 * `pipeline.promotion.target_unreachable` (502), the one promotion code that is not a
 * refusal.
 */
class PromotionTargetClient(
    private val promotionProperties: PromotionProperties,
    /** The HTTP client; null builds today's, whose connect wait is [connectTimeout]. */
    httpClient: HttpClient? = null,
    /** The lens's inventory counter (§4.1) — a real registry in production and in tests, never a strict mock. */
    private val meterRegistry: MeterRegistry = SimpleMeterRegistry(),
    /** Injected so the cache's TTL can be tested without sleeping — `AuthCache`'s shape. */
    private val nowNanos: () -> Long = System::nanoTime,
    /** #523 (§C) — the wait for a connection; production passes none (today's 10 s). */
    connectTimeout: Duration = CONNECT_TIMEOUT,
    /** #523 (§C) — the wait for an answer once the request is sent; production passes none (today's 120 s). */
    private val requestTimeout: Duration = REQUEST_TIMEOUT,
) {
    private val log = LoggerFactory.getLogger(PromotionTargetClient::class.java)

    private val httpClient: HttpClient =
        httpClient ?: HttpClient
            .newBuilder()
            .connectTimeout(connectTimeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    /** True when this deployment has a target at all — the screen's "promotes nowhere" state. */
    val hasTarget: Boolean get() = promotionProperties.target.isConfigured

    /** The configured target's base URL, for display. Never the key. */
    val targetBaseUrl: String get() = promotionProperties.target.baseUrl.orEmpty()

    /**
     * §18.1 — the target's inventory for [workspace], FRESH: the push path's read (§10.3 guards against a fresh inventory).
     *
     * #523 r9 (§A, R10) — an answer that advertises `promotion_steps` 1 or more is returned only when it carries
     * `stored_releases` with all five families' lists, and level 2 at 2 or more the `endpoints` list too (an empty list is a
     * valid one): T is read from those lists by
     * identity, so an absent list would read as "the target stores none" and plan a release the target may hold. Such an
     * answer is `malformed_response`, here, before posture, the page, the lens or the planner can read it. An answer with
     * no level, a null one or one below 1 is an older target's and passes unchanged (R4.1's upgrade sentence).
     */
    fun inventory(workspace: String): PromotionWire.Inventory = inventoryAnswer(workspace).inventory

    /**
     * #888 (§C) — the ONE inventory request and decode, shared by [inventory] and [cachedInventory]: the GET, the envelope
     * ([envelopeData]), a JSON-`null` `data` refused as `malformed_response`, the decode ([decode]), the presence evidence
     * read from the SAME parsed `data`, then [requireStoredReleases]. A result is a value: no field keeps it between calls.
     *
     * #1167 — directly after the decode, an answer whose `workspace` is not EXACTLY [workspace] with its surrounding
     * whitespace removed (what the target echoes) is refused `workspace_mismatch`: no case folding, and the answered name
     * reaches no message, detail or log line. Nothing after the decode reads such an answer.
     */
    private fun inventoryAnswer(workspace: String): InventoryAnswer {
        val uri = uri("/api/v1/promotion/inventory?workspace=" + java.net.URLEncoder.encode(workspace, StandardCharsets.UTF_8))
        val request = authorized(HttpRequest.newBuilder(uri).GET()).build()
        val response = send(request)
        val data = envelopeData(response)
        if (data.isNull) throw malformed(response, "the success envelope's 'data' is null")
        val inventory = decode(response, data, PromotionWire.Inventory::class.java)
        if (inventory.workspace != workspace.trim()) {
            throw malformed(response, "the inventory is for another workspace than the one asked", WORKSPACE_MISMATCH)
        }
        requireStoredReleases(response, inventory)
        return InventoryAnswer(inventory, sentNames(data), sentNames(data.get(STORED_RELEASES)))
    }

    /** One decoded inventory with the names of the members the target sent (#888 §C): its own `data`, and `stored_releases`. */
    private class InventoryAnswer(
        val inventory: PromotionWire.Inventory,
        val sentMembers: Set<String>,
        val sentReleaseLists: Set<String>,
    )

    /** §A — a step-capable [inventory] names all five stored-release lists; the members it lacks are named, never its bytes. */
    private fun requireStoredReleases(
        response: HttpResponse<String>,
        inventory: PromotionWire.Inventory,
    ) {
        val level = inventory.promotionSteps ?: return
        if (level < 1) return
        if (inventory.storedReleases == null) {
            throw malformed(response, "reports promotion_steps $level with no 'stored_releases'")
        }
        val absent =
            PromotionFamilies.RANKED.filter { PromotionStoredReleases.targetRows(inventory, it) == null } +
                // level 2 — at level 2 or more the API list is one of them: a missing list is never read as an empty one.
                listOfNotNull(
                    FamilyKey.API_ENDPOINT.takeIf {
                        level >= PromotionWire.API_PROMOTION_STEPS && PromotionStoredReleases.targetEndpointRows(inventory) == null
                    },
                )
        if (absent.isNotEmpty()) {
            throw malformed(
                response,
                "reports promotion_steps $level with no 'stored_releases' list for ${absent.joinToString { PromotionFamilies.arm(it) }}",
            )
        }
    }

    /**
     * #792 §C (rest-api §18.3) — the lake question: [rows] for [workspace], asked of the target in ONE POST on the
     * inventory's path ([authorized]: the same wait, the same key header; [send]; [read]). Never cached, never retried.
     *
     * Every failure is what the base's client makes of an inventory answer of the same kind — the transport ones
     * `target_unreachable` with the exception's class, a body that is not this answer `malformed_response`, the target's
     * own coded refusal relayed — plus ONE rule of this call: the answer's STRUCTURE ([LakeTableStatesAnswerRule]),
     * checked against [rows] before anything is read from it. A state word this client does not know is not a breach.
     */
    fun lakeTableStates(
        workspace: String,
        rows: List<PromotionWire.LakeTableStatesRow>,
    ): PromotionWire.LakeTableStatesAnswer {
        val body = MAPPER.writeValueAsString(PromotionWire.LakeTableStatesRequest(workspace, rows))
        val request =
            authorized(HttpRequest.newBuilder(uri("/api/v1/promotion/lake-table-states")))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build()
        val response = send(request)
        val data: JsonNode? = read(response, JsonNode::class.java)
        LakeTableStatesAnswerRule.breach(data, rows)?.let { throw malformed(response, it) }
        return runCatching { MAPPER.treeToValue(data, PromotionWire.LakeTableStatesAnswer::class.java) }.getOrElse {
            throw malformed(response, "the response 'data' does not match LakeTableStatesAnswer")
        }
    }

    /**
     * The inventory as the promoter LENS reads it (178, roles design §3.1): one target call
     * per workspace per `inventory-cache-ttl-seconds` window, and never a throw.
     *
     * A failed probe — unreachable, malformed, a refusal, no target configured — is
     * [CachedInventory.Unreachable], remembered for the SAME window: the lens then shows
     * nothing (fail closed), and a dead target costs one probe and one WARN per window rather
     * than one per read a promoter makes. `event=pipeline.promotion.lens_unavailable` is that
     * WARN, logged on the probe and not on the cached answers, so it is once per window by
     * construction. The counter's `outcome` is a closed set: `hit` (served from the window),
     * `miss` (probed, answered), `unreachable` (probed, failed).
     *
     * `0` disables the cache: every call probes. [invalidate] drops a workspace's entry after
     * a successful push so the next read sees the target as it now is.
     */
    fun cachedInventory(workspace: String): CachedInventory {
        val ttl = promotionProperties.inventoryCacheTtlSeconds * NANOS_PER_SECOND
        val now = nowNanos()
        val cached = inventories[workspace]
        if (ttl > 0 && cached != null && now - cached.readAt < ttl) {
            count(OUTCOME_HIT)
            return cached.value
        }
        val fresh =
            try {
                inventoryAnswer(workspace)
                    .let { CachedInventory.Present(it.inventory, it.sentMembers, it.sentReleaseLists) }
                    .also { count(OUTCOME_MISS) }
            } catch (e: ApiException) {
                // Every failure the fresh read can raise is an ApiException carrying the §13
                // code and a `reason` — the transport ones from unreachable()/malformed(),
                // the target's own refusal from targetRefused(), the unconfigured target from
                // uri(). The reason is what the operator needs; the key is never in it.
                val reason = (e.details["reason"] as? String) ?: e.code
                log.warn(
                    "event=pipeline.promotion.lens_unavailable target={} reason={} workspace={} code={}",
                    targetBaseUrl,
                    reason,
                    workspace,
                    e.code,
                )
                count(OUTCOME_UNREACHABLE)
                CachedInventory.Unreachable(reason, e.code)
            }
        if (ttl > 0) inventories[workspace] = Entry(fresh, now)
        return fresh
    }

    /** Drops [workspace]'s cached inventory — after a successful push, so the next lens read is current. */
    fun invalidate(workspace: String) {
        inventories.remove(workspace)
    }

    /** What [cachedInventory] remembers: the target's answer, or why there is none. */
    sealed interface CachedInventory {
        /**
         * The target's answer. #888 (§C): [sentMembers] are the names of the members of the answer's `data` whose value is
         * not JSON `null`; [sentReleaseLists] those of its `stored_releases` OBJECT (empty when that member is missing,
         * `null` or not an object). Plain names, each read from its own parent — never a joined path. The defaults say "it
         * is not known what was sent": a reader that needs presence treats a name outside its set as not sent, because the
         * decoded type defaults a missing list to an empty one.
         */
        data class Present(
            val inventory: PromotionWire.Inventory,
            val sentMembers: Set<String> = emptySet(),
            val sentReleaseLists: Set<String> = emptySet(),
        ) : CachedInventory

        /** [reason] is the transport/config reason (`ConnectException`, `no_target_configured`, …); [code] the §13 code. */
        data class Unreachable(
            val reason: String,
            val code: String,
        ) : CachedInventory
    }

    private class Entry(
        val value: CachedInventory,
        val readAt: Long,
    )

    private val inventories = ConcurrentHashMap<String, Entry>()

    private fun count(outcome: String) {
        meterRegistry.counter(LENS_INVENTORY_METRIC, "outcome", outcome).increment()
    }

    /**
     * #523 (§C, "What one push can be") — ONE step sent, and what came back told apart: [Pushed.Applied] only for a 2xx
     * whose `data` passes [PromotionAnswerRule] against the step that was SENT; the target's own refusal; a request that
     * did not connect (nothing was sent); and everything else — no answer, or an answer that cannot be read as this
     * step's — unknown. A transport or answer failure is never thrown: the runner reads the four outcomes.
     */
    fun push(batch: PromotionWire.Batch): Pushed {
        val body = MAPPER.writeValueAsString(batch)
        val bytes = body.toByteArray(StandardCharsets.UTF_8).size
        val request =
            authorized(HttpRequest.newBuilder(uri("/api/v1/promotion/push")))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build()
        val response =
            try {
                httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            } catch (e: IOException) {
                return pushFailed(transportFailure(e), e)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return pushFailed(Pushed.Unknown(Pushed.NO_ANSWER), e)
            }
        return outcomeOf(batch, response, bytes)
    }

    /** A request that did not connect sent nothing; any other transport failure may have reached the target. */
    private fun transportFailure(e: IOException): Pushed =
        if (e is java.net.ConnectException || e is java.net.http.HttpConnectTimeoutException) {
            Pushed.Unreachable(Pushed.CONNECT_FAILED)
        } else {
            Pushed.Unknown(Pushed.NO_ANSWER)
        }

    /** A response, read as one of [Pushed]'s answers. */
    private fun outcomeOf(
        batch: PromotionWire.Batch,
        response: HttpResponse<String>,
        bytes: Int,
    ): Pushed {
        val tree = runCatching { MAPPER.readTree(response.body()) }.getOrNull()
        if (response.statusCode() in SUCCESS) {
            val applied =
                tree
                    ?.get("data")
                    ?.takeIf { PromotionAnswerRule.accepts(batch, it) }
                    ?.let { runCatching { MAPPER.treeToValue(it, PromotionWire.Applied::class.java) }.getOrNull() }
            return applied?.let(Pushed::Applied) ?: Pushed.Unknown(Pushed.UNREADABLE_ANSWER)
        }
        val error = tree?.get("error")
        val code = error?.get("code")?.takeIf { it.isTextual && it.asText().isNotBlank() }?.asText()
        if (error == null || code == null) return Pushed.Unknown(Pushed.UNREADABLE_ANSWER)
        log.info("event=pipeline.promotion.target_refused target={} status={} code={}", targetBaseUrl, response.statusCode(), code)
        val details = linkedMapOf<String, Any?>()
        (error.get("details") as? com.fasterxml.jackson.databind.node.ObjectNode)?.properties()?.forEach { (key, value) ->
            details[key] = MAPPER.convertValue(value, Any::class.java)
        }
        return Pushed.Refused(code, error.get("message")?.asText().orEmpty(), details, response.statusCode(), bytes)
    }

    private fun pushFailed(
        outcome: Pushed,
        cause: Throwable,
    ): Pushed {
        log.info("event=pipeline.promotion.push_failed target={} outcome={} cause={}", targetBaseUrl, outcome, cause.javaClass.simpleName)
        return outcome
    }

    /** The four things one push can be (§C): the dispatched arm of a step's [PromotionStepOutcome]. */
    sealed interface Pushed : PromotionStepOutcome {
        /** A 2xx that passed the answer rule: the step is applied. */
        data class Applied(
            val applied: PromotionWire.Applied,
        ) : Pushed

        /** The target's envelope with an error code, 4xx or 5xx: its own refusal, as it sent it. */
        data class Refused(
            val code: String,
            val message: String,
            val details: Map<String, Any?>,
            val status: Int,
            /** The bytes of the request body this server sent (a body-cap refusal reports them beside `limit_bytes`). */
            val bytesSent: Int,
        ) : Pushed

        /** The request did not connect: nothing was sent. */
        data class Unreachable(
            val reason: String,
        ) : Pushed

        /** No answer, or one that is not this step's: whether the step was saved is not known. */
        data class Unknown(
            val reason: String,
        ) : Pushed

        companion object {
            const val CONNECT_FAILED = "connect_failed"
            const val NO_ANSWER = "no_answer"
            const val UNREADABLE_ANSWER = "unreadable_answer"
        }
    }

    private fun authorized(builder: HttpRequest.Builder): HttpRequest.Builder =
        builder
            .timeout(requestTimeout)
            .header(PromotionServerKeyFilter.HEADER, requireKey())
            .header("Accept", "application/json")

    private fun requireKey(): String =
        promotionProperties.target.serverKey?.takeIf { it.isNotBlank() }
            ?: throw ApiException(
                PipelineErrorCodes.Auth.PROMOTION_KEY_INVALID,
                "This deployment has a promotion target configured with no server key; startup should have refused it " +
                    "(configuration.md §7). Set datapipelines.deployment.promotion.target.server-key.",
                mapOf("target" to targetBaseUrl),
            )

    private fun uri(path: String): URI {
        val base = promotionProperties.target.baseUrl?.trimEnd('/')
        if (base.isNullOrBlank()) {
            throw ApiException(
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE,
                "This deployment has no promotion target configured " +
                    "(datapipelines.deployment.promotion.target.base-url); there is nowhere to promote to.",
                mapOf("reason" to "no_target_configured"),
            )
        }
        return URI.create(base + path)
    }

    private fun send(request: HttpRequest): HttpResponse<String> =
        try {
            httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        } catch (e: IOException) {
            throw unreachable(e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw unreachable(e)
        }

    /**
     * The envelope's `data`, or the target's own error re-raised.
     *
     * A `2xx` body is `{schema_version, correlation_id, data}` (rest-api §4.1); anything else
     * is `{..., error: {code, message, details}}` (§4.2) and the code is re-raised as-is.
     */
    private fun <T> read(
        response: HttpResponse<String>,
        type: Class<T>,
    ): T = decode(response, envelopeData(response), type)

    /**
     * The first step of [read] (#888 §C): a success envelope's `data` node as sent, JSON `null` included; a body that is
     * not JSON, a success envelope with no `data` and the target's refusal are refused here, in that order.
     */
    @Suppress("ThrowsCount") // a boundary: each distinct way the target's answer can be wrong is its own catalogued refusal
    private fun envelopeData(response: HttpResponse<String>): JsonNode {
        val tree =
            runCatching { MAPPER.readTree(response.body()) }.getOrElse {
                throw malformed(response, "the response body is not JSON")
            }
        if (response.statusCode() in SUCCESS) {
            return tree.get("data") ?: throw malformed(response, "the success envelope carries no 'data'")
        }
        throw targetRefused(response, tree)
    }

    /** The second step of [read]: [data] decoded to [type], or the malformed refusal. */
    private fun <T> decode(
        response: HttpResponse<String>,
        data: JsonNode,
        type: Class<T>,
    ): T =
        runCatching { MAPPER.treeToValue(data, type) }.getOrElse {
            throw malformed(response, "the response 'data' does not match ${type.simpleName}")
        }

    /** #888 — the names of [node]'s members whose value is not JSON `null`; none when [node] is not an object. */
    private fun sentNames(node: JsonNode?): Set<String> =
        node
            ?.takeIf { it.isObject }
            ?.properties()
            ?.filterNot { it.value.isNull }
            ?.mapTo(LinkedHashSet()) { it.key }
            .orEmpty()

    /** Re-raises the receiver's §13 code verbatim, with the target named in `details`. */
    private fun targetRefused(
        response: HttpResponse<String>,
        tree: JsonNode,
    ): ApiException {
        val error = tree.get("error")
        val code = error?.get("code")?.asText()?.takeIf { it.isNotBlank() }
        val message = error?.get("message")?.asText().orEmpty()
        log.info(
            "event=pipeline.promotion.target_refused target={} status={} code={}",
            targetBaseUrl,
            response.statusCode(),
            code ?: "(none)",
        )
        if (code == null) {
            return malformed(response, "the target refused with HTTP ${response.statusCode()} and no error code")
        }
        val details = linkedMapOf<String, Any?>("target" to targetBaseUrl, "target_status" to response.statusCode())
        (error.get("details") as? com.fasterxml.jackson.databind.node.ObjectNode)?.properties()?.forEach { (key, value) ->
            details[key] = MAPPER.convertValue(value, Any::class.java)
        }
        return ApiException(code, "The promotion target refused: $message", details)
    }

    private fun unreachable(cause: Throwable): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE,
            "The promotion target at $targetBaseUrl could not be reached: ${cause.javaClass.simpleName}.",
            mapOf("target" to targetBaseUrl, "reason" to cause.javaClass.simpleName),
            cause,
        )

    private fun malformed(
        response: HttpResponse<String>,
        why: String,
        reason: String = MALFORMED_RESPONSE,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE,
            "The promotion target at $targetBaseUrl answered HTTP ${response.statusCode()} and $why.",
            mapOf("target" to targetBaseUrl, "target_status" to response.statusCode(), "reason" to reason),
        )

    companion object {
        /** `datapipelines.promotion.lens.inventory{outcome=hit|miss|unreachable}` (observability §4.1). */
        const val LENS_INVENTORY_METRIC = "datapipelines.promotion.lens.inventory"
        const val OUTCOME_HIT = "hit"
        const val OUTCOME_MISS = "miss"
        const val OUTCOME_UNREACHABLE = "unreachable"

        private const val NANOS_PER_SECOND = 1_000_000_000L

        private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(10)

        /** A batch is one request; a large closure over a slow link needs more than a default. */
        private val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(120)

        private val SUCCESS = 200..299

        /** The reason words of an answer that came and is refused (§13, `target_unreachable`). */
        private const val MALFORMED_RESPONSE = "malformed_response"
        internal const val WORKSPACE_MISMATCH = "workspace_mismatch"

        /** #888 — the inventory member whose own members are the release lists ([CachedInventory.Present.sentReleaseLists]). */
        private const val STORED_RELEASES = "stored_releases"
        private val MAPPER = PipelineJson.objectMapper()
    }
}

/**
 * #792 §C — the structure rule of a lake answer: another deployment's data, checked before it is used. `rows` is an array
 * of objects, each with a string `datasource`, an object `written` (a string `table`; `catalog` and `schema` a string,
 * `null` or omitted) and a string `state`; the rows are EXACTLY the rows asked — none missing, none extra, no two with one
 * identity (the datasource and the three written members compared exactly, `null` equal to omitted); a present non-null
 * `resolved` is an object with a `namespace` of one or more strings and a string `table`; `available` HAS a `resolved`,
 * `unresolved` and `not_checked` have none, `absent` either. A state word not listed here is admitted.
 *
 * The reason names a row by its index, never a value of it: the answer's names never reach a message or a log line.
 */
private object LakeTableStatesAnswerRule {
    /** Why [data] breaks the rule for the [asked] rows, or null when it keeps it. */
    @Suppress("ReturnCount") // a validator: each distinct breach returns its own reason
    fun breach(
        data: JsonNode?,
        asked: List<PromotionWire.LakeTableStatesRow>,
    ): String? {
        val rows = data?.takeIf { it.isObject }?.get("rows")
        if (rows == null || !rows.isArray) return "the lake answer's 'rows' is not an array"
        val owed = HashMap<List<String?>, Int>()
        asked.forEach { owed.merge(identity(it), 1, Int::plus) }
        rows.forEachIndexed { index, row ->
            rowBreach(row)?.let { return "the lake answer's row $index $it" }
            val left = owed[identity(row)] ?: 0
            if (left == 0) return "the lake answer's row $index is not a row that was asked, or answers one twice"
            owed[identity(row)] = left - 1
        }
        return if (owed.values.any { it > 0 }) "the lake answer leaves a row that was asked unanswered" else null
    }

    @Suppress("ReturnCount", "CyclomaticComplexMethod") // one reason per member, in the rule's order
    private fun rowBreach(row: JsonNode): String? {
        if (!row.isObject) return "is not an object"
        val written = row.get("written")
        if (row.get("datasource")?.isTextual != true) return "has no string 'datasource'"
        if (written == null || !written.isObject) return "has no object 'written'"
        if (written.get("table")?.isTextual != true) return "has no string 'written.table'"
        if (!optionalText(written.get("catalog")) || !optionalText(written.get("schema"))) {
            return "has a 'written' catalog or schema that is not a string or null"
        }
        val state = row.get("state")
        if (state?.isTextual != true) return "has no string 'state'"
        val resolved = row.get("resolved")?.takeUnless { it.isNull }
        if (resolved != null && !identityShape(resolved)) return "has a 'resolved' that is not a namespace and a table"
        return when (state.asText()) {
            PromotionWire.LakeTableStateWord.AVAILABLE -> {
                if (resolved == null) "is available with no 'resolved'" else null
            }

            PromotionWire.LakeTableStateWord.UNRESOLVED, PromotionWire.LakeTableStateWord.NOT_CHECKED -> {
                if (resolved != null) "is ${state.asText()} with a 'resolved'" else null
            }

            else -> {
                null
            }
        }
    }

    private fun optionalText(node: JsonNode?): Boolean = node == null || node.isNull || node.isTextual

    private fun identityShape(resolved: JsonNode): Boolean {
        val namespace = resolved.get("namespace")
        return resolved.isObject &&
            namespace != null &&
            namespace.isArray &&
            !namespace.isEmpty &&
            namespace.all { it.isTextual } &&
            resolved.get("table")?.isTextual == true
    }

    private fun identity(row: PromotionWire.LakeTableStatesRow): List<String?> =
        listOf(row.datasource, row.written.catalog, row.written.schema, row.written.table)

    private fun identity(row: JsonNode): List<String?> {
        val written = row.get("written")
        return listOf(
            row.get("datasource").asText(),
            text(written.get("catalog")),
            text(written.get("schema")),
            written.get("table").asText(),
        )
    }

    private fun text(node: JsonNode?): String? = node?.takeUnless { it.isNull }?.asText()
}
