package co.datapipelines.pages.operator

import co.datapipelines.pages.PreviewRecoveryCodec
import co.datapipelines.pages.PreviewRecoveryRecord
import co.datapipelines.pages.PreviewRedisScripts
import co.datapipelines.pages.witness.WitnessCoordinates
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/**
 * Operator `--recover-preview` and `--recover-preview --resume <generation>` coordinator (P7 A3).
 *
 * Authenticates as `pages-recovery`, verifies master `ROLE` and `INFO server run_id`, flushes stale
 * preview keys, preloads all packaged Lua scripts via `SCRIPT LOAD` and verifies SHA-1 parity, waits
 * the required 60 s monotonic recovery window (resumable across interruptions by generation), publishes
 * and reads back the Redis admission marker, and atomically writes `preview-recovery.json`.
 */
object PreviewRecoveryOperator {
    const val DEFAULT_WAIT_MS = 60_000L
    const val RECOVERY_USERNAME = "pages-recovery"

    data class RecoveryRequest(
        val installationId: UUID,
        val redisHost: String,
        val redisPort: Int,
        val passwordFile: Path,
        val outputFile: Path,
        val stateDir: Path,
        val resumeGeneration: Long? = null,
        val waitMs: Long = DEFAULT_WAIT_MS,
        val nowEpochMs: () -> Long = System::currentTimeMillis,
        val nowNanos: () -> Long = System::nanoTime,
        val sleeper: (Long) -> Unit = Thread::sleep,
        val beforePublishMarkerHook: (() -> Unit)? = null,
    )

    data class RecoveryOutcome(
        val record: PreviewRecoveryRecord,
        val elapsedMs: Long,
        val flushedKeys: Int,
        val resumed: Boolean,
    )

    fun recover(request: RecoveryRequest): RecoveryOutcome {
        require(request.waitMs >= 0L) { "waitMs must be non-negative" }
        val password = Files.readString(request.passwordFile, Charsets.UTF_8).trimEnd('\r', '\n')
        require(password.isNotEmpty()) { "Recovery password file must not be empty" }
        Files.createDirectories(request.stateDir)
        val stateFile = request.stateDir.resolve("preview-recovery-state.json")

        val startedNanos = request.nowNanos()
        RespRedisClient(request.redisHost, request.redisPort).use { redis ->
            redis.auth(RECOVERY_USERNAME, password)
            redis.requireMasterRole()
            val runId = redis.serverRunId()

            val (generation, remainingWaitMs, resumed) = resolveGenerationAndWait(request, stateFile, runId)
            val flushed =
                redis.deleteByPattern("dp:pages:pv:tok:${request.installationId}:*") +
                    redis.deleteByPattern("dp:pages:pv:ck:${request.installationId}:*")
            val loadedDigests = loadAndVerifyScripts(redis)

            waitMonotonically(remainingWaitMs, request.nowNanos, request.sleeper)
            request.beforePublishMarkerHook?.invoke()

            val record =
                PreviewRecoveryRecord(
                    installationId = request.installationId,
                    generation = generation,
                    redisRunId = runId,
                    admittedAt = Instant.ofEpochMilli(request.nowEpochMs()),
                    scriptDigests = loadedDigests,
                )
            publishAndVerifyMarker(redis, record)
            val encoded = PreviewRecoveryCodec.encode(record)
            atomicWrite(request.outputFile, encoded)
            val readback = PreviewRecoveryCodec.decode(Files.readAllBytes(request.outputFile))
            check(readback == record) { "Preview recovery readback mismatch" }
            Files.deleteIfExists(stateFile)

            val elapsedMs = (request.nowNanos() - startedNanos) / NANOS_PER_MILLI
            return RecoveryOutcome(record, elapsedMs, flushed, resumed)
        }
    }

    private fun resolveGenerationAndWait(
        request: RecoveryRequest,
        stateFile: Path,
        runId: String,
    ): Triple<Long, Long, Boolean> {
        val resumeGen = request.resumeGeneration
        if (resumeGen != null) {
            require(Files.isRegularFile(stateFile)) { "No in-progress recovery state to resume" }
            val state = WitnessCoordinates.document(Files.readAllBytes(stateFile))
            val storedGen = requireNotNull(state["generation"] as? Long)
            val storedRunId = requireNotNull(state["redis_run_id"] as? String)
            val startedEpochMs = requireNotNull(state["started_at_epoch_ms"] as? Long)
            val targetWaitMs = requireNotNull(state["wait_ms"] as? Long)
            require(storedGen == resumeGen) { "Resume generation $resumeGen does not match active generation $storedGen" }
            require(storedRunId == runId) { "Redis run_id changed during recovery resume" }
            val alreadyElapsed = (request.nowEpochMs() - startedEpochMs).coerceAtLeast(0L)
            val remaining = (targetWaitMs - alreadyElapsed).coerceAtLeast(0L)
            return Triple(storedGen, remaining, true)
        }

        val previousGen =
            if (Files.isRegularFile(request.outputFile)) {
                PreviewRecoveryCodec.decode(Files.readAllBytes(request.outputFile)).generation
            } else {
                0L
            }
        val nextGen = Math.incrementExact(previousGen)
        val stateBytes =
            WitnessCoordinates.encode(
                mapOf(
                    "generation" to nextGen,
                    "installation_id" to request.installationId.toString(),
                    "redis_run_id" to runId,
                    "started_at_epoch_ms" to request.nowEpochMs(),
                    "wait_ms" to request.waitMs,
                ),
            )
        atomicWrite(stateFile, stateBytes)
        return Triple(nextGen, request.waitMs, false)
    }

    private fun loadAndVerifyScripts(redis: RespRedisClient): Map<String, String> =
        PreviewRedisScripts.previewScripts().associate { script ->
            val sha = redis.scriptLoad(script.source)
            check(sha == script.sha1Hex) { "Redis SCRIPT LOAD SHA mismatch for ${script.name}: $sha != ${script.sha1Hex}" }
            script.name to sha
        }

    private fun waitMonotonically(
        waitMs: Long,
        nowNanos: () -> Long,
        sleeper: (Long) -> Unit,
    ) {
        if (waitMs <= 0L) return
        val deadline = nowNanos() + waitMs * NANOS_PER_MILLI
        while (true) {
            val remainingNanos = deadline - nowNanos()
            if (remainingNanos <= 0L) break
            val sleepMs = ((remainingNanos + NANOS_PER_MILLI - 1L) / NANOS_PER_MILLI).coerceAtMost(MAX_SLEEP_SLICE_MS)
            sleeper(sleepMs)
        }
    }

    private fun publishAndVerifyMarker(
        redis: RespRedisClient,
        record: PreviewRecoveryRecord,
    ) {
        val key = PreviewRedisScripts.admissionMarkerKey(record.installationId)
        val setReply = redis.command("SET", key, record.admissionMarkerValue)
        check(setReply == "OK") { "Failed to publish preview admission marker" }
        val readback = redis.command("GET", key) as? String
        check(readback == record.admissionMarkerValue) { "Admission marker readback mismatch" }
    }

    private const val NANOS_PER_MILLI = 1_000_000L
    private const val MAX_SLEEP_SLICE_MS = 250L
}
