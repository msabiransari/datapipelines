package co.datapipelines.pages

import co.datapipelines.pages.witness.WitnessCoordinates
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

/** Outcome of live-preview caller authorization (P7 A3, B §8). */
sealed interface LivePreviewAuthResult {
    data class Admitted
        @JvmOverloads
        constructor(
            val actorId: UUID,
            val sessionId: String,
            val channel: PagesChannel,
            val canReadDrafts: Boolean,
            val visiblePageNames: Set<String>?,
            val sessionExpiresAtEpochSeconds: Long? = null,
        ) : LivePreviewAuthResult

    data object Unauthenticated : LivePreviewAuthResult

    data object RoleDenied : LivePreviewAuthResult

    /** Delegated `#1241` denial preserving typed status and code. */
    data class DelegatedDenied(
        val status: Int,
        val code: String,
        val message: String,
    ) : LivePreviewAuthResult

    /** Opaque 404 when workspace/site/page is not visible to caller. */
    data object NotVisible : LivePreviewAuthResult

    data object Unavailable : LivePreviewAuthResult
}

/** Editorial record projection mode selected by a live preview mint request (#1354 A3, B 235). */
enum class PreviewRecordsMode(
    val wire: String,
) {
    PUBLISHED("published"),
    WORKING("working"),
    ;

    companion object {
        fun parseOrNull(raw: String?): PreviewRecordsMode? =
            when (raw) {
                null, "published" -> PUBLISHED
                "working" -> WORKING
                else -> null
            }
    }
}

/** Lookup seam for active `(workspace, site, editorType)` mappings used by working live preview (#1354 A3). */
fun interface WorkingEditorMappingLookup {
    fun hasActiveMapping(
        workspaceId: UUID,
        siteId: UUID,
        editorType: String,
    ): Boolean
}

/**
 * Evaluates live-preview authorization before mint and before disclosure (P7 A3).
 * Stock boot keeps [RefusingLivePreviewAuthorizationPort] wired so live preview stays closed.
 */
fun interface LivePreviewAuthorizationPort {
    fun authorize(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        sessionId: String?,
        actorId: UUID?,
    ): LivePreviewAuthResult
}

/** Exact compiled source/record grant requirements for a saved page version (#1354-r2.2). */
data class PreviewCompiledScope(
    val logicalSiteName: String,
    val pipelineBindings: List<PipelineBindingDescriptor> = emptyList(),
    val recordBindings: List<RecordBindingDescriptor> = emptyList(),
)

/**
 * Mode- and grant-aware extension implemented by P8's session adapter (#1354 A3, P-7).
 * Keeps P7's 5-arg [LivePreviewAuthorizationPort] SAM and reflection proxies compatible.
 */
interface LivePreviewModeAuthorizationPort : LivePreviewAuthorizationPort {
    @Suppress("LongParameterList")
    fun authorizeForMode(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        sessionId: String?,
        actorId: UUID?,
        recordsMode: PreviewRecordsMode,
        requiredTypes: Set<String> = emptySet(),
        requiredSources: Set<String> = emptySet(),
    ): LivePreviewAuthResult

    @Suppress("LongParameterList")
    fun authorizeForCompiledScope(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        pageVersion: Int,
        bodyHash: String,
        sessionId: String?,
        actorId: UUID?,
        recordsMode: PreviewRecordsMode,
        scope: PreviewCompiledScope,
    ): LivePreviewAuthResult =
        authorizeForMode(
            workspaceId = workspaceId,
            siteId = siteId,
            pageId = pageId,
            sessionId = sessionId,
            actorId = actorId,
            recordsMode = recordsMode,
            requiredTypes = scope.recordBindings.mapTo(linkedSetOf()) { it.recordType },
            requiredSources =
                scope.pipelineBindings.mapTo(linkedSetOf()) { "${it.pipelinePin.name}@${it.pipelinePin.version}" },
        )
}

/** Stock closed live-preview authorization binding. */
object RefusingLivePreviewAuthorizationPort : LivePreviewAuthorizationPort {
    override fun authorize(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        sessionId: String?,
        actorId: UUID?,
    ): LivePreviewAuthResult = LivePreviewAuthResult.Unavailable
}

/** Closed B §8 live-preview handoff snapshot stored in Redis behind `pages-handoff`. */
data class PreviewSnapshot(
    val handoffId: UUID,
    val installationId: UUID,
    val workspaceId: UUID,
    val siteId: UUID,
    val pageId: UUID,
    val pageVersion: Int,
    val bodyHash: String,
    val actorId: UUID,
    val sessionId: String,
    val channel: PagesChannel,
    val query: Map<String, String>,
    val positions: Map<String, Int>,
    val detail: String?,
    val createdAtEpochSeconds: Long,
    val expiresAtEpochSeconds: Long,
    val recoveryGeneration: Long,
    val recordsMode: PreviewRecordsMode = PreviewRecordsMode.PUBLISHED,
) {
    init {
        require(pageVersion > 0 && HEX64.matches(bodyHash))
        require(sessionId.isNotBlank() && sessionId.length <= MAX_SESSION_ID_LENGTH)
        require(createdAtEpochSeconds > 0L && expiresAtEpochSeconds > createdAtEpochSeconds)
        require(recoveryGeneration > 0L)
    }

    /** The isolated preview scope `/preview/{pageId}/{bodyHash}` for this handoff. */
    val scopePath: String get() = "/preview/$pageId/$bodyHash"

    private companion object {
        val HEX64 = Regex("[0-9a-f]{64}")
        const val MAX_SESSION_ID_LENGTH = 256
    }
}

/** Closed JSON codec for [PreviewSnapshot]. */
object PreviewSnapshotCodec {
    private val BASE_KEYS =
        setOf(
            "format",
            "handoff_id",
            "installation_id",
            "workspace_id",
            "site_id",
            "page_id",
            "page_version",
            "body_hash",
            "actor_id",
            "session_id",
            "channel",
            "query",
            "positions",
            "detail",
            "created_at",
            "expires_at",
            "recovery_generation",
        )
    private val EXTENDED_KEYS = BASE_KEYS + "records_mode"
    private const val FORMAT = 1L

    fun encode(snapshot: PreviewSnapshot): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "format" to FORMAT,
                "handoff_id" to snapshot.handoffId.toString(),
                "installation_id" to snapshot.installationId.toString(),
                "workspace_id" to snapshot.workspaceId.toString(),
                "site_id" to snapshot.siteId.toString(),
                "page_id" to snapshot.pageId.toString(),
                "page_version" to snapshot.pageVersion,
                "body_hash" to snapshot.bodyHash,
                "actor_id" to snapshot.actorId.toString(),
                "session_id" to snapshot.sessionId,
                "channel" to snapshot.channel.name,
                "query" to snapshot.query,
                "positions" to snapshot.positions,
                "detail" to snapshot.detail,
                "created_at" to snapshot.createdAtEpochSeconds,
                "expires_at" to snapshot.expiresAtEpochSeconds,
                "recovery_generation" to snapshot.recoveryGeneration,
                "records_mode" to snapshot.recordsMode.wire,
            ),
        )

    fun decode(bytes: ByteArray): PreviewSnapshot {
        val root = WitnessCoordinates.document(bytes)
        require((root.keys == BASE_KEYS || root.keys == EXTENDED_KEYS) && root["format"] == FORMAT) {
            "Invalid preview snapshot schema"
        }
        val mode =
            if ("records_mode" in root) {
                requireNotNull(PreviewRecordsMode.parseOrNull(root["records_mode"] as? String)) {
                    "Invalid records_mode in preview snapshot"
                }
            } else {
                PreviewRecordsMode.PUBLISHED
            }
        val rawQuery = requireNotNull(root["query"] as? Map<*, *>)
        val query =
            rawQuery.entries.associate { (k, v) ->
                requireNotNull(k as? String) to requireNotNull(v as? String)
            }
        val rawPositions = requireNotNull(root["positions"] as? Map<*, *>)
        val positions =
            rawPositions.entries.associate { (k, v) ->
                val num = requireNotNull(v as? Long)
                require(num in 1L..MAX_PAGE_NUMBER.toLong())
                requireNotNull(k as? String) to num.toInt()
            }
        return PreviewSnapshot(
            handoffId = uuid(root, "handoff_id"),
            installationId = uuid(root, "installation_id"),
            workspaceId = uuid(root, "workspace_id"),
            siteId = uuid(root, "site_id"),
            pageId = uuid(root, "page_id"),
            pageVersion = requireNotNull(root["page_version"] as? Long).toInt(),
            bodyHash = requireNotNull(root["body_hash"] as? String),
            actorId = uuid(root, "actor_id"),
            sessionId = requireNotNull(root["session_id"] as? String),
            channel = PagesChannel.valueOf(requireNotNull(root["channel"] as? String)),
            query = query,
            positions = positions,
            detail = root["detail"] as? String,
            createdAtEpochSeconds = requireNotNull(root["created_at"] as? Long),
            expiresAtEpochSeconds = requireNotNull(root["expires_at"] as? Long),
            recoveryGeneration = requireNotNull(root["recovery_generation"] as? Long),
            recordsMode = mode,
        )
    }

    private fun uuid(
        map: Map<String, Any?>,
        key: String,
    ): UUID {
        val text = requireNotNull(map[key] as? String)
        val parsed = UUID.fromString(text)
        require(parsed.toString() == text) { "Non-canonical UUID in $key" }
        return parsed
    }

    private const val MAX_PAGE_NUMBER = 1_000
}

/** Result of minting a single-use preview handoff token. */
sealed interface PreviewMintResult {
    data class Minted(
        val token: String,
        val expiresAtEpochSeconds: Long,
        val recoveryGeneration: Long,
    ) : PreviewMintResult

    data object Busy : PreviewMintResult

    data object Unavailable : PreviewMintResult
}

/** Result of atomically consuming a single-use preview handoff token at `POST /preview/exchange`. */
sealed interface PreviewConsumeResult {
    data class Consumed(
        val snapshot: PreviewSnapshot,
        val cookieToken: String,
    ) : PreviewConsumeResult

    data object InvalidOrExpired : PreviewConsumeResult

    data object Unavailable : PreviewConsumeResult
}

/** Result of validating a preview session cookie against Redis. */
sealed interface PreviewCookieResult {
    data class Valid(
        val snapshot: PreviewSnapshot,
    ) : PreviewCookieResult

    data object InvalidOrExpired : PreviewCookieResult

    data object Unavailable : PreviewCookieResult
}

/** Dedicated live-preview handoff store (implemented by Web over Redis 7 `pages-handoff` + `EVALSHA`). */
interface PreviewHandoffPort {
    fun currentGeneration(): Long?

    fun mint(
        snapshot: PreviewSnapshot,
        ttlSeconds: Long,
    ): PreviewMintResult

    fun consume(
        token: String,
        nowEpochSeconds: Long,
        cookieTtlSeconds: Long,
    ): PreviewConsumeResult

    fun lookupCookie(
        cookieToken: String,
        nowEpochSeconds: Long,
    ): PreviewCookieResult

    fun isHealthy(): Boolean
}

/** Mounted read-only preview recovery admission record written by `prepare-mixed --recover-preview`. */
data class PreviewRecoveryRecord(
    val installationId: UUID,
    val generation: Long,
    val redisRunId: String,
    val admittedAt: Instant,
    val scriptDigests: Map<String, String>,
) {
    init {
        require(generation > 0L) { "Recovery generation must be positive" }
        require(redisRunId.isNotBlank() && redisRunId.none(Char::isWhitespace)) { "Invalid redis_run_id" }
        require(scriptDigests.keys == PreviewRedisScripts.PREVIEW_SCRIPT_NAMES) { "Incomplete script digests" }
        require(scriptDigests.values.all { SHA1.matches(it) }) { "Script digest must be 40 lowercase hex chars" }
    }

    /** Exact admission marker stored in Redis at `dp:pages:pv:gen:<installationId>`. */
    val admissionMarkerValue: String get() = "$generation:$redisRunId"

    private companion object {
        val SHA1 = Regex("[0-9a-f]{40}")
    }
}

/** Closed JSON codec for [PreviewRecoveryRecord]. */
object PreviewRecoveryCodec {
    private const val FORMAT = 1L
    private val KEYS = setOf("format", "installation_id", "generation", "redis_run_id", "admitted_at", "script_digests")

    fun encode(record: PreviewRecoveryRecord): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "format" to FORMAT,
                "installation_id" to record.installationId.toString(),
                "generation" to record.generation,
                "redis_run_id" to record.redisRunId,
                "admitted_at" to record.admittedAt.toString(),
                "script_digests" to record.scriptDigests.toSortedMap(),
            ),
        )

    fun decode(bytes: ByteArray): PreviewRecoveryRecord {
        val root = WitnessCoordinates.document(bytes)
        require(root.keys == KEYS && root["format"] == FORMAT) { "Invalid preview recovery record" }
        val rawId = requireNotNull(root["installation_id"] as? String)
        val installationId = UUID.fromString(rawId).also { require(it.toString() == rawId) }
        val generation = requireNotNull(root["generation"] as? Long)
        val runId = requireNotNull(root["redis_run_id"] as? String)
        val admittedAt = Instant.parse(requireNotNull(root["admitted_at"] as? String))
        val rawDigests = requireNotNull(root["script_digests"] as? Map<*, *>)
        val digests =
            rawDigests.entries.associate { (k, v) ->
                requireNotNull(k as? String) to requireNotNull(v as? String)
            }
        return PreviewRecoveryRecord(installationId, generation, runId, admittedAt, digests)
    }
}

/**
 * Single-source packaged Redis Lua scripts shared by `prepare-mixed --recover-preview` (which loads them
 * via `SCRIPT LOAD` as `pages-recovery`) and Web (which invokes them strictly via `EVALSHA` as `pages-handoff`).
 */
object PreviewRedisScripts {
    const val PREVIEW_MINT = "preview_mint"
    const val PREVIEW_CONSUME = "preview_consume"
    const val PREVIEW_COOKIE_LOOKUP = "preview_cookie_lookup"
    const val PAGES_ADMISSION = "pages_admission"

    val PREVIEW_SCRIPT_NAMES: Set<String> = setOf(PREVIEW_MINT, PREVIEW_CONSUME, PREVIEW_COOKIE_LOOKUP)
    val ALL_SCRIPT_NAMES: Set<String> = PREVIEW_SCRIPT_NAMES + PAGES_ADMISSION

    private const val BASE_PATH = "co/datapipelines/pages/redis"

    data class PackagedScript(
        val name: String,
        val source: String,
        val sha1Hex: String,
    )

    private val loaded: Map<String, PackagedScript> by lazy {
        ALL_SCRIPT_NAMES.associateWith { name ->
            val resource = "$BASE_PATH/$name.lua"
            val bytes =
                requireNotNull(PreviewRedisScripts::class.java.classLoader.getResourceAsStream(resource)) {
                    "Missing packaged Redis Lua script: $resource"
                }.use { it.readBytes() }
            val source = bytes.toString(Charsets.UTF_8)
            val sha1 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes))
            PackagedScript(name, source, sha1)
        }
    }

    fun script(name: String): PackagedScript = requireNotNull(loaded[name]) { "Unknown Pages Redis script: $name" }

    fun previewScripts(): List<PackagedScript> = PREVIEW_SCRIPT_NAMES.sorted().map(::script)

    fun previewDigestMap(): Map<String, String> = previewScripts().associate { it.name to it.sha1Hex }

    /** Key prefix helpers matching Redis 7 ACL patterns (`%R~dp:pages:pv:gen:*`, `%RW~dp:pages:pv:tok:*`, `%RW~dp:pages:pv:ck:*`). */
    fun admissionMarkerKey(installationId: UUID): String = "dp:pages:pv:gen:$installationId"

    fun tokenKey(
        installationId: UUID,
        tokenSha256: String,
    ): String = "dp:pages:pv:tok:$installationId:$tokenSha256"

    fun cookieKey(
        installationId: UUID,
        cookieSha256: String,
    ): String = "dp:pages:pv:ck:$installationId:$cookieSha256"

    fun sha256Hex(raw: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8)))
}
