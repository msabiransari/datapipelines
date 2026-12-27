package co.datapipelines.web.pipelines

import co.datapipelines.auth.PromotionProperties
import co.datapipelines.auth.PromotionServerKeyFilter
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
 *
 * ## Every answer is bounded (#1168, #1169) and an inventory is for the workspace asked (#1167)
 * Both sending places ([send] and [push]) read the body themselves through [readBounded]: no more than [maxResponseBytes]
 * + 1 bytes are taken from the stream whatever the status or the declared length, and ONE instant per exchange — the
 * start of the send plus [requestTimeout], on the client's own clock — ends it, the body included: a timer task closes
 * the stream at that instant and the instant is checked before every read and after the last. An inventory whose
 * `workspace` is not the asked name, trimmed as the target trims it, is refused `workspace_mismatch` before anything
 * reads it. [close] (the bean's inferred destroy method, as `AvatarImageFetcher`'s) refuses every new exchange and keeps
 * every deadline already armed.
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
    /** #1168 — the most bytes read of one answer; production passes `max-target-response-bytes` (§3.19). */
    private val maxResponseBytes: Int = PromotionProperties.DEFAULT_MAX_TARGET_RESPONSE_BYTES,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(PromotionTargetClient::class.java)

    /** #1169 — set by [close]; read first by both sending places, before anything is sent. */
    private val closed = AtomicBoolean(false)

    /**
     * #1169 — closes an answer's stream at its exchange's instant: a read blocked on a body that stopped arriving cannot
     * check a clock, and the JDK's response stream wakes such a reader when it is closed. One daemon thread per client,
     * started by the first schedule; a cancelled task leaves the queue at once.
     */
    private val deadlines =
        ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, DEADLINE_THREAD).apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

    /** The number of deadline tasks armed and not yet run or cancelled — for the tests (none is left behind). */
    internal val armedDeadlines: Int get() = deadlines.queue.size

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

    /** §18.1 — fresh envelope v1 inventory of [workspace] (omits `receipt`). */
    fun inventory(workspace: String): PromotionWire.Inventory =
        try {
            inventoryAnswer(workspace).inventory
        } catch (e: ApiException) {
            throw answerRefused(e)
        }

    /**
     * §18.1 / A3 — uncached peer-bound receipt lookup for `(operationId, stepId)` in [workspace].
     * Always bypasses the shared inventory cache and requires the `receipt` member (object or JSON `null`).
     */
    fun inventoryLookup(
        workspace: String,
        operationId: String,
        stepId: Int,
    ): PromotionWire.InventoryLookup =
        try {
            val encodedWs = java.net.URLEncoder.encode(workspace, StandardCharsets.UTF_8)
            val encodedOp = java.net.URLEncoder.encode(operationId, StandardCharsets.UTF_8)
            val uri = uri("/api/v1/promotion/inventory?workspace=$encodedWs&operation_id=$encodedOp&step_id=$stepId")
            val request = authorized(HttpRequest.newBuilder(uri).GET()).build()
            val response = send(request)
            val data = envelopeData(response)
            requireEnvelopeV1(response, data)
            if (!data.has("receipt")) throw malformed(response, "receipt lookup inventory lacks 'receipt'")
            val lookup = decodeStrict(response, data, PromotionWire.InventoryLookup::class.java)
            if (lookup.workspace != workspace.trim()) {
                throw malformed(response.statusCode(), "the inventory names a workspace that was not the one asked", WORKSPACE_MISMATCH)
            }
            validateFamilies(response, data.get("families"), lookup.families)
            lookup
        } catch (e: ApiException) {
            throw answerRefused(e)
        }

    private fun inventoryAnswer(workspace: String): InventoryAnswer {
        val uri = uri("/api/v1/promotion/inventory?workspace=" + java.net.URLEncoder.encode(workspace, StandardCharsets.UTF_8))
        val request = authorized(HttpRequest.newBuilder(uri).GET()).build()
        val response = send(request)
        val data = envelopeData(response)
        requireEnvelopeV1(response, data)
        if (data.has("receipt")) throw malformed(response, "normal inventory must omit 'receipt'")
        val inventory = decodeStrict(response, data, PromotionWire.Inventory::class.java)
        if (inventory.workspace != workspace.trim()) {
            throw malformed(response.statusCode(), "the inventory names a workspace that was not the one asked", WORKSPACE_MISMATCH)
        }
        validateFamilies(response, data.get("families"), inventory.families)
        return InventoryAnswer(inventory, sentNames(data), sentNames(data.get("families")))
    }

    private class InventoryAnswer(
        val inventory: PromotionWire.Inventory,
        val sentMembers: Set<String>,
        val sentFamilies: Set<String>,
    )

    @Suppress("ThrowsCount")
    private fun requireEnvelopeV1(
        response: Answer,
        data: JsonNode,
    ) {
        if (!data.isObject) throw malformed(response, "the success envelope's 'data' is not an object")
        val env = data.get("envelope_version")
        if (env == null || env.isNull) {
            throw PromotionRefusals.stepsUnsupported(required = PromotionWire.ENVELOPE_VERSION, reported = null)
        }
        if (!env.isIntegralNumber || !env.canConvertToInt()) {
            throw malformed(response, "'envelope_version' is not an integer")
        }
        val version = env.intValue()
        if (version != PromotionWire.ENVELOPE_VERSION) {
            throw PromotionRefusals.stepsUnsupported(required = PromotionWire.ENVELOPE_VERSION, reported = version)
        }
    }

    private fun validateFamilies(
        response: Answer,
        rawFamilies: JsonNode?,
        families: Map<String, PromotionWire.FamilyInventory>,
    ) {
        if (rawFamilies == null || !rawFamilies.isObject) {
            throw malformed(response, "inventory 'families' must be a JSON object")
        }
        val reason =
            families.entries.firstNotNullOfOrNull { (familyWire, info) ->
                invalidFamilyReason(rawFamilies.get(familyWire), familyWire, info)
            }
        if (reason != null) throw malformed(response, reason)
        validateExposure(response, families)
    }

    private fun validateExposure(
        response: Answer,
        families: Map<String, PromotionWire.FamilyInventory>,
    ) {
        if (RetainedExposure.CAPABILITY !in families[RetainedExposure.PAGE.wire]?.capabilities.orEmpty()) return
        try {
            RetainedExposure.project(families)
        } catch (invalid: IllegalArgumentException) {
            throw malformed(response, "invalid retained exposure").also { it.addSuppressed(invalid) }
        }
    }

    private fun invalidFamilyReason(
        rawInfo: JsonNode?,
        familyWire: String,
        info: PromotionWire.FamilyInventory,
    ): String? {
        val hasMetadata =
            rawInfo != null &&
                rawInfo.isObject &&
                rawInfo.hasNonNull("transfer_classification") &&
                rawInfo.hasNonNull("format_versions")
        val rawStored = rawInfo?.get("stored_releases")
        return when {
            !hasMetadata -> {
                "family '$familyWire' must declare transfer_classification and format_versions"
            }

            rawStored == null || !rawStored.isArray || rawStored.any { it.isNull } -> {
                "family '$familyWire' must declare a non-null stored_releases array"
            }

            info.transferClassification != "portable" -> {
                "family '$familyWire' is not portable"
            }

            info.formatVersions.isEmpty() || info.formatVersions.any { it < 1 } -> {
                "family '$familyWire' declares invalid format_versions"
            }

            else -> {
                null
            }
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
        val response = sendLoggingRefusals(request)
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
                    .let { CachedInventory.Present(it.inventory, it.sentMembers, it.sentFamilies) }
                    .also { count(OUTCOME_MISS) }
            } catch (e: ApiException) {
                // Every failure the fresh read can raise is an ApiException carrying the §13
                // code and a `reason` — the transport ones from unreachable()/malformed(),
                // the target's own refusal from targetRefused(), the unconfigured target from
                // uri(). The reason is what the operator needs; the key is never in it.
                val reason =
                    when {
                        e.code == PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED -> "steps_unsupported"
                        else -> (e.details["reason"] as? String) ?: e.code
                    }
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
     * Envelope v1 push (#1291 A1/A2): sends exact immutable [rawBytes] for [step] and verifies the 2xx `data`
     * against [PromotionAnswerRule.acceptsReceipt]. Any malformed/mismatched 2xx or lost reply returns [Pushed.Unknown].
     */
    fun push(
        step: PromotionWire.PushStep,
        rawBytes: ByteArray = PromotionWireParser.writePushBytes(step),
    ): Pushed {
        val request =
            authorized(HttpRequest.newBuilder(uri("/api/v1/promotion/push")))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(rawBytes))
                .build()
        if (closed.get()) return pushFailed(Pushed.Unreachable(Pushed.CONNECT_FAILED), CLIENT_CLOSED)
        val deadline = nowNanos() + requestTimeout.toNanos()
        val response =
            try {
                httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
            } catch (e: IOException) {
                return pushFailed(transportFailure(e), e.javaClass.simpleName)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return pushFailed(Pushed.Unknown(Pushed.NO_ANSWER), e.javaClass.simpleName)
            }
        return when (val read = boundedBody(response, deadline)) {
            is BoundedRead.Bytes -> outcomeOfPush(step, Answer(response.statusCode(), read.text()), rawBytes.size)
            is BoundedRead.TooLarge -> pushFailed(Pushed.Unknown(Pushed.UNREADABLE_ANSWER), ANSWER_TOO_LARGE, maxResponseBytes)
            is BoundedRead.Deadline -> pushFailed(Pushed.Unknown(Pushed.NO_ANSWER), ANSWER_DEADLINE)
            is BoundedRead.ClientClosed -> pushFailed(Pushed.Unknown(Pushed.NO_ANSWER), CLIENT_CLOSED)
            is BoundedRead.Failed -> pushFailed(Pushed.Unknown(Pushed.NO_ANSWER), read.causeName())
        }
    }

    /**
     * A3 locked `reconcile_only` settlement on `POST /api/v1/promotion/push`: returns [Reconciled.WinningReceipt] if
     * the original step won the lock race, [Reconciled.Stopped] if definitively settled, or refused/unknown/unreachable.
     */
    fun reconcile(
        settlement: PromotionWire.ReconcileRequest,
        originalStep: PromotionWire.PushStep,
    ): Reconciled {
        val rawBytes = PromotionWireParser.writeReconcileBytes(settlement)
        val request =
            authorized(HttpRequest.newBuilder(uri("/api/v1/promotion/push")))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(rawBytes))
                .build()
        if (closed.get()) return Reconciled.Unreachable(Pushed.CONNECT_FAILED)
        val deadline = nowNanos() + requestTimeout.toNanos()
        val outcome = sendReconcileRequest(request)
        if (outcome is ReconcileSend.Failed) return outcome.reconciled
        val response = (outcome as ReconcileSend.Responded).response
        return when (val read = boundedBody(response, deadline)) {
            is BoundedRead.Bytes -> outcomeOfReconcile(settlement, originalStep, Answer(response.statusCode(), read.text()), rawBytes.size)
            is BoundedRead.TooLarge -> Reconciled.Unknown(Pushed.UNREADABLE_ANSWER)
            is BoundedRead.Deadline, is BoundedRead.ClientClosed, is BoundedRead.Failed -> Reconciled.Unknown(Pushed.NO_ANSWER)
        }
    }

    private sealed interface ReconcileSend {
        data class Responded(
            val response: HttpResponse<InputStream>,
        ) : ReconcileSend

        data class Failed(
            val reconciled: Reconciled,
        ) : ReconcileSend
    }

    private fun sendReconcileRequest(request: HttpRequest): ReconcileSend =
        try {
            ReconcileSend.Responded(httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream()))
        } catch (_: java.net.ConnectException) {
            ReconcileSend.Failed(Reconciled.Unreachable(Pushed.CONNECT_FAILED))
        } catch (_: java.net.http.HttpConnectTimeoutException) {
            ReconcileSend.Failed(Reconciled.Unreachable(Pushed.CONNECT_FAILED))
        } catch (_: IOException) {
            ReconcileSend.Failed(Reconciled.Unknown(Pushed.NO_ANSWER))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ReconcileSend.Failed(Reconciled.Unknown(Pushed.NO_ANSWER))
        }

    /** A request that did not connect sent nothing; any other transport failure may have reached the target. */
    private fun transportFailure(e: IOException): Pushed =
        if (e is java.net.ConnectException || e is java.net.http.HttpConnectTimeoutException) {
            Pushed.Unreachable(Pushed.CONNECT_FAILED)
        } else {
            Pushed.Unknown(Pushed.NO_ANSWER)
        }

    private fun outcomeOfPush(
        step: PromotionWire.PushStep,
        response: Answer,
        bytes: Int,
    ): Pushed {
        val tree = runCatching { PromotionWireParser.EXACT_STRICT_MAPPER.readTree(response.body()) }.getOrNull()
        if (response.statusCode() in SUCCESS) {
            val data = tree?.get("data")
            if (PromotionAnswerRule.acceptsReceipt(step, data)) {
                val receipt =
                    runCatching {
                        PromotionWireParser.EXACT_STRICT_MAPPER.treeToValue(data, PromotionWire.StepReceipt::class.java)
                    }.getOrNull()
                if (receipt != null) {
                    return Pushed.Applied(receipt, PromotionWireParser.writeCanonicalReceiptBytes(receipt))
                }
            }
            return Pushed.Unknown(Pushed.UNREADABLE_ANSWER)
        }
        return parseError(tree, response.statusCode(), bytes)
    }

    private fun outcomeOfReconcile(
        settlement: PromotionWire.ReconcileRequest,
        originalStep: PromotionWire.PushStep,
        response: Answer,
        bytes: Int,
    ): Reconciled {
        val tree = runCatching { PromotionWireParser.EXACT_STRICT_MAPPER.readTree(response.body()) }.getOrNull()
        if (response.statusCode() in SUCCESS) {
            val data = tree?.get("data")
            if (PromotionAnswerRule.acceptsReconcileStopped(settlement, data)) {
                val stopped =
                    runCatching {
                        PromotionWireParser.EXACT_STRICT_MAPPER.treeToValue(data, PromotionWire.ReconcileStopped::class.java)
                    }.getOrNull()
                if (stopped != null) return Reconciled.Stopped(stopped)
            }
            if (PromotionAnswerRule.acceptsReceipt(originalStep, data)) {
                val receipt =
                    runCatching {
                        PromotionWireParser.EXACT_STRICT_MAPPER.treeToValue(data, PromotionWire.StepReceipt::class.java)
                    }.getOrNull()
                if (receipt != null) {
                    return Reconciled.WinningReceipt(receipt, PromotionWireParser.writeCanonicalReceiptBytes(receipt))
                }
            }
            return Reconciled.Unknown(Pushed.UNREADABLE_ANSWER)
        }
        return when (val err = parseError(tree, response.statusCode(), bytes)) {
            is Pushed.Refused -> Reconciled.Refused(err.code, err.message, err.details, err.status)
            else -> Reconciled.Unknown(Pushed.UNREADABLE_ANSWER)
        }
    }

    private fun parseError(
        tree: JsonNode?,
        status: Int,
        bytes: Int,
    ): Pushed {
        val error = tree?.get("error")
        val code = error?.get("code")?.takeIf { it.isTextual && it.asText().isNotBlank() }?.asText()
        if (error == null || code == null) return Pushed.Unknown(Pushed.UNREADABLE_ANSWER)
        log.info("event=pipeline.promotion.target_refused target={} status={} code={}", targetBaseUrl, status, code)
        val details = linkedMapOf<String, Any?>()
        (error.get("details") as? ObjectNode)?.properties()?.forEach { (key, value) ->
            details[key] = MAPPER.convertValue(value, Any::class.java)
        }
        return Pushed.Refused(code, error.get("message")?.asText().orEmpty(), details, status, bytes)
    }

    private fun pushFailed(
        outcome: Pushed,
        cause: String,
        limitBytes: Int? = null,
    ): Pushed {
        if (limitBytes == null) {
            log.info("event=pipeline.promotion.push_failed target={} outcome={} cause={}", targetBaseUrl, outcome, cause)
        } else {
            log.info(
                "event=pipeline.promotion.push_failed target={} outcome={} cause={} limit_bytes={}",
                targetBaseUrl,
                outcome,
                cause,
                limitBytes,
            )
        }
        return outcome
    }

    /** The four things one push can be (§C): the dispatched arm of a step's [PromotionStepOutcome]. */
    sealed interface Pushed : PromotionStepOutcome {
        /** A 2xx that passed [PromotionAnswerRule.acceptsReceipt]: the step is durably applied. */
        data class Applied(
            val receipt: PromotionWire.StepReceipt,
            val rawReceiptBytes: ByteArray = PromotionWireParser.writeCanonicalReceiptBytes(receipt),
        ) : Pushed {
            override fun equals(other: Any?): Boolean =
                this === other || (other is Applied && receipt == other.receipt && rawReceiptBytes.contentEquals(other.rawReceiptBytes))

            override fun hashCode(): Int = 31 * receipt.hashCode() + rawReceiptBytes.contentHashCode()
        }

        /** The target's envelope with an error code, 4xx or 5xx: its own refusal, as it sent it. */
        data class Refused(
            val code: String,
            val message: String,
            val details: Map<String, Any?>,
            val status: Int,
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

    /** Outcome of an A3 `reconcile_only` settlement request. */
    sealed interface Reconciled {
        data class Stopped(
            val stopped: PromotionWire.ReconcileStopped,
        ) : Reconciled

        data class WinningReceipt(
            val receipt: PromotionWire.StepReceipt,
            val rawReceiptBytes: ByteArray,
        ) : Reconciled {
            override fun equals(other: Any?): Boolean =
                this === other ||
                    (other is WinningReceipt && receipt == other.receipt && rawReceiptBytes.contentEquals(other.rawReceiptBytes))

            override fun hashCode(): Int = 31 * receipt.hashCode() + rawReceiptBytes.contentHashCode()
        }

        data class Refused(
            val code: String,
            val message: String,
            val details: Map<String, Any?>,
            val status: Int,
        ) : Reconciled

        data class Unreachable(
            val reason: String,
        ) : Reconciled

        data class Unknown(
            val reason: String,
        ) : Reconciled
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

    /**
     * The inventory's and the lake question's sending place: the answer, bounded (§B), or the refusal. Before the headers
     * a failure is what it always was (the exception's class, no status); after them the four bound endings carry the
     * status, and a read that failed is a failed send — an interrupted one `InterruptedException`, the flag left set.
     */
    @Suppress("ThrowsCount") // a boundary: each ending of an exchange is its own catalogued refusal (§B.4)
    private fun send(request: HttpRequest): Answer {
        if (closed.get()) throw clientClosed()
        val deadline = nowNanos() + requestTimeout.toNanos()
        val response =
            try {
                httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
            } catch (e: IOException) {
                throw unreachable(e)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw unreachable(e)
            }
        val status = response.statusCode()
        return when (val read = boundedBody(response, deadline)) {
            is BoundedRead.Bytes -> Answer(status, read.text())
            is BoundedRead.TooLarge -> throw malformed(status, "its answer is larger than $maxResponseBytes bytes", ANSWER_TOO_LARGE)
            is BoundedRead.Deadline -> throw malformed(status, "its answer did not end within $requestTimeout", ANSWER_DEADLINE)
            is BoundedRead.ClientClosed -> throw malformed(status, "this server is shutting down", CLIENT_CLOSED)
            is BoundedRead.Failed -> throw unreachable(read.interruptOrCause())
        }
    }

    /**
     * #1168/#1169 — the body of [response], read through [readBounded] before [deadline]: a declared length over the
     * ceiling refuses before the first read; otherwise ONE task closes the stream at the instant — its delay is what the
     * headers LEFT of the budget — and a schedule the closed timer rejects refuses unread (a body is never read without a
     * deadline). The task is cancelled and the stream closed whatever the ending.
     */
    private fun boundedBody(
        response: HttpResponse<InputStream>,
        deadline: Long,
    ): BoundedRead {
        val stream = response.body()
        val declared = response.headers().firstValueAsLong("Content-Length")
        if (declared.isPresent && declared.asLong > maxResponseBytes) {
            runCatching { stream.close() }
            return BoundedRead.TooLarge
        }
        val closeAtDeadline =
            try {
                deadlines.schedule({ runCatching { stream.close() } }, deadline - nowNanos(), TimeUnit.NANOSECONDS)
            } catch (ignored: RejectedExecutionException) {
                // The client is closed — the context is shutting down with this exchange in flight — so no deadline can
                // be armed: a read with no deadline is what this bound exists to prevent. Refuse, and let the stream go.
                runCatching { stream.close() }
                return BoundedRead.ClientClosed
            }
        try {
            return readBounded(stream, maxResponseBytes, deadline, nowNanos)
        } finally {
            closeAtDeadline.cancel(false)
            runCatching { stream.close() }
        }
    }

    /**
     * #1169 — refuses every new exchange, then stops the timer with `shutdown()`: a task already armed still fires at its
     * instant, so a reader blocked on a stalled body is still woken (`shutdownNow()` would drop it). Harmless twice.
     */
    override fun close() {
        closed.set(true)
        deadlines.shutdown()
    }

    /** What a sending place hands the helpers that read an answer: the status and the body that passed both bounds. */
    private class Answer(
        private val status: Int,
        private val body: String,
    ) {
        fun statusCode(): Int = status

        fun body(): String = body
    }

    /**
     * R10 — the fresh read's and the lake question's one line for an answer a bound or the workspace check refused (the
     * cached read's is its WARN): the reason, the status where there is one and, for the ceiling, `limit_bytes`. Never
     * the answered workspace, never a byte of the body. Returns [e] for the caller to throw.
     */
    private fun answerRefused(e: ApiException): ApiException {
        val reason = e.details["reason"] as? String
        if (reason in REFUSED_ANSWER_REASONS) {
            val fields =
                buildList {
                    add("reason=$reason")
                    e.details["target_status"]?.let { add("status=$it") }
                    if (reason == ANSWER_TOO_LARGE) add("limit_bytes=$maxResponseBytes")
                }.joinToString(" ")
            log.info("event=pipeline.promotion.answer_refused target={} {}", targetBaseUrl, fields)
        }
        return e
    }

    /** The lake question's [send]: an answer a bound refused gets its [answerRefused] line, then is thrown as it came. */
    private fun sendLoggingRefusals(request: HttpRequest): Answer =
        try {
            send(request)
        } catch (e: ApiException) {
            throw answerRefused(e)
        }

    private fun clientClosed(): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE,
            "The promotion target at $targetBaseUrl was not asked: this server is shutting down.",
            mapOf("target" to targetBaseUrl, "reason" to CLIENT_CLOSED),
        )

    /**
     * The envelope's `data`, or the target's own error re-raised.
     *
     * A `2xx` body is `{schema_version, correlation_id, data}` (rest-api §4.1); anything else
     * is `{..., error: {code, message, details}}` (§4.2) and the code is re-raised as-is.
     */
    private fun <T> read(
        response: Answer,
        type: Class<T>,
    ): T = decode(response, envelopeData(response), type)

    /**
     * The first step of [read] (#888 §C): a success envelope's `data` node as sent, JSON `null` included; a body that is
     * not JSON, a success envelope with no `data` and the target's refusal are refused here, in that order.
     */
    @Suppress("ThrowsCount") // a boundary: each distinct way the target's answer can be wrong is its own catalogued refusal
    private fun envelopeData(response: Answer): JsonNode {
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
        response: Answer,
        data: JsonNode,
        type: Class<T>,
    ): T =
        runCatching { MAPPER.treeToValue(data, type) }.getOrElse {
            throw malformed(response, "the response 'data' does not match ${type.simpleName}")
        }

    /** Strict envelope v1 decode (rejecting unknown members and preserving exact decimals). */
    private fun <T> decodeStrict(
        response: Answer,
        data: JsonNode,
        type: Class<T>,
    ): T =
        runCatching { PromotionWireParser.EXACT_STRICT_MAPPER.treeToValue(data, type) }.getOrElse {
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
        response: Answer,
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
        response: Answer,
        why: String,
    ): ApiException = malformed(response.statusCode(), why)

    /** An answer that came and is refused: the code, the status and [reason] (`malformed_response` unless a bound says). */
    private fun malformed(
        status: Int,
        why: String,
        reason: String = MALFORMED_RESPONSE,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE,
            "The promotion target at $targetBaseUrl answered HTTP $status and $why.",
            mapOf("target" to targetBaseUrl, "target_status" to status, "reason" to reason),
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

        private const val DEADLINE_THREAD = "dp-promotion-deadline"

        /** The reason words of an answer that came and is refused (§13, `target_unreachable`). */
        private const val MALFORMED_RESPONSE = "malformed_response"
        internal const val WORKSPACE_MISMATCH = "workspace_mismatch"
        internal const val ANSWER_TOO_LARGE = "answer_too_large"
        internal const val ANSWER_DEADLINE = "answer_deadline"
        internal const val CLIENT_CLOSED = "client_closed"
        private val REFUSED_ANSWER_REASONS = setOf(WORKSPACE_MISMATCH, ANSWER_TOO_LARGE, ANSWER_DEADLINE, CLIENT_CLOSED)

        private val MAPPER = PipelineJson.objectMapper()
    }
}

/** What ended a bounded read (#1168, #1169): the bytes, or which bound — or failure — ended it. */
internal sealed interface BoundedRead {
    /** The whole body, at most the ceiling, ended before the instant. */
    class Bytes(
        val bytes: ByteArray,
    ) : BoundedRead {
        fun text(): String = String(bytes, StandardCharsets.UTF_8)
    }

    /** One byte past the ceiling was read, or the declared length is over it. */
    data object TooLarge : BoundedRead

    /** The instant passed: a read still waiting, or the body's end arriving late. */
    data object Deadline : BoundedRead

    /** The sending path only: the headers came after the client was closed, so no deadline could be armed. */
    data object ClientClosed : BoundedRead

    /** A read failed before the instant; [interrupted] when the failure carried an interrupt (the flag is then set). */
    class Failed(
        val cause: IOException,
        val interrupted: Boolean,
    ) : BoundedRead {
        /** The failure as the base's failed send names it: an interrupt is `InterruptedException`. */
        fun interruptOrCause(): Exception =
            if (interrupted) {
                causes(cause).filterIsInstance<InterruptedException>().firstOrNull()
                    ?: InterruptedException("interrupted while reading the answer")
            } else {
                cause
            }

        fun causeName(): String = interruptOrCause().javaClass.simpleName
    }
}

/**
 * #1168/#1169 (§B.1) — reads [stream] to its end, taking no more than [ceiling] + 1 bytes from it: every read asks for at
 * most `min(8 192, ceiling − bytes so far + 1)`. The [deadline] instant (on [nowNanos]) is checked before every read and
 * once more after the read that returns the end, so an end that arrives late is the deadline, whatever the bytes. A read
 * that fails is judged in order: the instant passed → [BoundedRead.Deadline]; it carries an interrupt (an
 * `InterruptedException` in its causes, or the thread's flag) → [BoundedRead.Failed] marked interrupted; else a plain
 * [BoundedRead.Failed]. Whenever an interrupt was seen the flag is left set.
 */
internal fun readBounded(
    stream: InputStream,
    ceiling: Int,
    deadline: Long,
    nowNanos: () -> Long,
): BoundedRead {
    val buffer = ByteArrayOutputStream(minOf(ceiling, READ_CHUNK))
    val chunk = ByteArray(READ_CHUNK)
    while (true) {
        if (nowNanos() - deadline >= 0) return BoundedRead.Deadline
        val read =
            try {
                stream.read(chunk, 0, minOf(READ_CHUNK, ceiling - buffer.size() + 1))
            } catch (e: IOException) {
                return failedRead(e, deadline, nowNanos)
            }
        if (read < 0) return if (nowNanos() - deadline >= 0) BoundedRead.Deadline else BoundedRead.Bytes(buffer.toByteArray())
        buffer.write(chunk, 0, read)
        if (buffer.size() > ceiling) return BoundedRead.TooLarge
    }
}

private fun failedRead(
    e: IOException,
    deadline: Long,
    nowNanos: () -> Long,
): BoundedRead {
    val interrupted = Thread.currentThread().isInterrupted || causes(e).any { it is InterruptedException }
    if (interrupted) Thread.currentThread().interrupt()
    return if (nowNanos() - deadline >= 0) BoundedRead.Deadline else BoundedRead.Failed(e, interrupted)
}

/** [e] and its causes, bounded so a cyclic chain cannot loop. */
private fun causes(e: Throwable): Sequence<Throwable> = generateSequence(e) { it.cause }.take(MAX_CAUSES)

/** The exemplar's read size (`AvatarImageFetcher`'s `READ_CHUNK`). */
private const val READ_CHUNK = 8 * 1024
private const val MAX_CAUSES = 16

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
