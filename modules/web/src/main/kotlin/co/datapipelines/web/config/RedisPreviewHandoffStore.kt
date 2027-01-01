package co.datapipelines.web.config

import co.datapipelines.pages.PreviewConsumeResult
import co.datapipelines.pages.PreviewCookieResult
import co.datapipelines.pages.PreviewHandoffPort
import co.datapipelines.pages.PreviewMintResult
import co.datapipelines.pages.PreviewRecoveryCodec
import co.datapipelines.pages.PreviewRecoveryRecord
import co.datapipelines.pages.PreviewRedisScripts
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.PreviewSnapshotCodec
import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import org.springframework.beans.factory.DisposableBean
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.UUID

/**
 * Dedicated lifecycle-managed Lettuce preview handoff store authenticating strictly as `pages-handoff`
 * (#1353 A3).
 *
 * Keeps Spring's single `RedisConnectionFactory` untouched for platform Redis, disables automatic retries
 * and redirects, verifies mounted `preview-recovery.json`, master `ROLE`, `INFO server run_id`, and the
 * `%R~`-protected admission marker before every `EVALSHA`-only script invocation.
 */
@Suppress("LongParameterList")
class RedisPreviewHandoffStore(
    private val installationId: UUID,
    private val redisHost: String,
    private val redisPort: Int,
    private val handoffPasswordFile: Path,
    private val recoveryFile: Path,
    private val commandTimeout: Duration = DEFAULT_TIMEOUT,
) : PreviewHandoffPort,
    DisposableBean {
    private val random = SecureRandom()
    private val lock = Any()
    private var client: RedisClient? = null
    private var connection: StatefulRedisConnection<String, String>? = null

    private val mintSha = PreviewRedisScripts.script(PreviewRedisScripts.PREVIEW_MINT).sha1Hex
    private val consumeSha = PreviewRedisScripts.script(PreviewRedisScripts.PREVIEW_CONSUME).sha1Hex
    private val lookupSha = PreviewRedisScripts.script(PreviewRedisScripts.PREVIEW_COOKIE_LOOKUP).sha1Hex

    override fun currentGeneration(): Long? = verifiedRecordAndConnection()?.first?.generation

    override fun isHealthy(): Boolean = verifiedRecordAndConnection() != null

    @Suppress("TooGenericExceptionCaught")
    override fun mint(
        snapshot: PreviewSnapshot,
        ttlSeconds: Long,
    ): PreviewMintResult {
        val pair = verifiedRecordAndConnection() ?: return PreviewMintResult.Unavailable
        val (record, conn) = pair
        if (snapshot.recoveryGeneration != record.generation || snapshot.installationId != installationId) {
            return PreviewMintResult.Unavailable
        }
        val token = randomToken()
        val key = PreviewRedisScripts.tokenKey(installationId, PreviewRedisScripts.sha256Hex(token))
        val payload = PreviewSnapshotCodec.encode(snapshot).toString(Charsets.UTF_8)
        val ttlMs = (ttlSeconds * MILLIS_PER_SECOND).coerceAtLeast(MILLIS_PER_SECOND)
        return try {
            val reply =
                conn.sync().evalsha<List<Any?>>(
                    mintSha,
                    ScriptOutputType.MULTI,
                    arrayOf(key),
                    payload,
                    ttlMs.toString(),
                )
            if (reply?.firstOrNull()?.toString() == "OK") {
                PreviewMintResult.Minted(token, snapshot.expiresAtEpochSeconds, record.generation)
            } else {
                PreviewMintResult.Unavailable
            }
        } catch (_: Exception) {
            resetConnection()
            PreviewMintResult.Unavailable
        }
    }

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    override fun consume(
        token: String,
        nowEpochSeconds: Long,
        cookieTtlSeconds: Long,
    ): PreviewConsumeResult {
        if (token.isBlank()) return PreviewConsumeResult.InvalidOrExpired
        val pair = verifiedRecordAndConnection() ?: return PreviewConsumeResult.Unavailable
        val (record, conn) = pair
        val tokKey = PreviewRedisScripts.tokenKey(installationId, PreviewRedisScripts.sha256Hex(token))
        val cookieToken = randomToken()
        val ckKey = PreviewRedisScripts.cookieKey(installationId, PreviewRedisScripts.sha256Hex(cookieToken))
        val ttlMs = (cookieTtlSeconds * MILLIS_PER_SECOND).coerceAtLeast(MILLIS_PER_SECOND)
        return try {
            val reply =
                conn.sync().evalsha<List<Any?>>(
                    consumeSha,
                    ScriptOutputType.MULTI,
                    arrayOf(tokKey, ckKey),
                    ttlMs.toString(),
                )
            val status = reply?.firstOrNull()?.toString()
            if (status == "ERR_MISSING") return PreviewConsumeResult.InvalidOrExpired
            if (status != "OK") return PreviewConsumeResult.Unavailable
            val raw = reply.getOrNull(1)?.toString() ?: return PreviewConsumeResult.InvalidOrExpired
            val snapshot = PreviewSnapshotCodec.decode(raw.toByteArray(Charsets.UTF_8))
            if (snapshot.recoveryGeneration != record.generation || snapshot.expiresAtEpochSeconds <= nowEpochSeconds) {
                PreviewConsumeResult.InvalidOrExpired
            } else {
                PreviewConsumeResult.Consumed(snapshot, cookieToken)
            }
        } catch (_: Exception) {
            resetConnection()
            PreviewConsumeResult.Unavailable
        }
    }

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    override fun lookupCookie(
        cookieToken: String,
        nowEpochSeconds: Long,
    ): PreviewCookieResult {
        if (cookieToken.isBlank()) return PreviewCookieResult.InvalidOrExpired
        val pair = verifiedRecordAndConnection() ?: return PreviewCookieResult.Unavailable
        val (record, conn) = pair
        val ckKey = PreviewRedisScripts.cookieKey(installationId, PreviewRedisScripts.sha256Hex(cookieToken))
        return try {
            val reply = conn.sync().evalsha<List<Any?>>(lookupSha, ScriptOutputType.MULTI, arrayOf(ckKey))
            val status = reply?.firstOrNull()?.toString()
            if (status == "ERR_MISSING") return PreviewCookieResult.InvalidOrExpired
            if (status != "OK") return PreviewCookieResult.Unavailable
            val raw = reply.getOrNull(1)?.toString() ?: return PreviewCookieResult.InvalidOrExpired
            val snapshot = PreviewSnapshotCodec.decode(raw.toByteArray(Charsets.UTF_8))
            if (snapshot.recoveryGeneration != record.generation || snapshot.expiresAtEpochSeconds <= nowEpochSeconds) {
                PreviewCookieResult.InvalidOrExpired
            } else {
                PreviewCookieResult.Valid(snapshot)
            }
        } catch (_: Exception) {
            resetConnection()
            PreviewCookieResult.Unavailable
        }
    }

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    private fun verifiedRecordAndConnection(): Pair<PreviewRecoveryRecord, StatefulRedisConnection<String, String>>? =
        synchronized(lock) {
            val record = loadRecoveryRecord() ?: return null
            if (record.installationId != installationId) return null
            if (record.scriptDigests != PreviewRedisScripts.previewDigestMap()) return null
            val conn = ensureConnection() ?: return null
            return try {
                val sync = conn.sync()
                val role = sync.role()
                if (role.firstOrNull()?.toString() != "master") return null
                val info = sync.info("server")
                val runId =
                    info
                        .lineSequence()
                        .firstOrNull { it.startsWith("run_id:") }
                        ?.substringAfter("run_id:")
                        ?.trim()
                if (runId != record.redisRunId) return null
                val marker = sync.get(PreviewRedisScripts.admissionMarkerKey(installationId))
                if (marker != record.admissionMarkerValue) return null
                record to conn
            } catch (_: Exception) {
                resetConnectionLocked()
                null
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private fun loadRecoveryRecord(): PreviewRecoveryRecord? =
        try {
            if (!Files.isRegularFile(recoveryFile)) null else PreviewRecoveryCodec.decode(Files.readAllBytes(recoveryFile))
        } catch (_: Exception) {
            null
        }

    @Suppress("TooGenericExceptionCaught")
    private fun ensureConnection(): StatefulRedisConnection<String, String>? {
        val existing = connection
        if (existing != null && existing.isOpen) return existing
        resetConnectionLocked()
        return try {
            val password = Files.readString(handoffPasswordFile, Charsets.UTF_8).trimEnd('\r', '\n')
            if (password.isEmpty()) return null
            val uri =
                RedisURI
                    .builder()
                    .withHost(redisHost)
                    .withPort(redisPort)
                    .withAuthentication(HANDOFF_USER, password.toCharArray())
                    .withTimeout(commandTimeout)
                    .build()
            val newClient =
                RedisClient.create(uri).apply {
                    options =
                        ClientOptions
                            .builder()
                            .autoReconnect(false)
                            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                            .build()
                }
            val newConn = newClient.connect()
            client = newClient
            connection = newConn
            newConn
        } catch (_: Exception) {
            resetConnectionLocked()
            null
        }
    }

    private fun resetConnection() = synchronized(lock) { resetConnectionLocked() }

    private fun resetConnectionLocked() {
        runCatching { connection?.close() }
        runCatching { client?.shutdown(Duration.ofMillis(SHUTDOWN_QUIET_MS), Duration.ofMillis(SHUTDOWN_TIMEOUT_MS)) }
        connection = null
        client = null
    }

    private fun randomToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    override fun destroy() {
        resetConnection()
    }

    companion object {
        const val HANDOFF_USER = "pages-handoff"
        private const val TOKEN_BYTES = 32
        private const val MILLIS_PER_SECOND = 1_000L
        private const val SHUTDOWN_QUIET_MS = 50L
        private const val SHUTDOWN_TIMEOUT_MS = 200L
        val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(2)
    }
}
