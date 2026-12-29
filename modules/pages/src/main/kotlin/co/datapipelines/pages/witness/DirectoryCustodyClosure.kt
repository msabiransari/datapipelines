package co.datapipelines.pages.witness

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/** One immutable off-host capture of a directory witness prefix and its custody-v1 extension (E-12). */
data class OffHostClosure(
    val captureDir: Path,
    val installation: UUID,
    val witness: UUID,
    val head: WitnessHead,
    val extensionSetSha256: String,
)

/** One interval event in off-host `admission/<installation>/<witness>/` (A3 / E-12). */
data class AdmissionIntervalEvent(
    val intervalId: Long,
    val event: String,
    val predecessorDigest: String?,
    val captureRef: String?,
    val headDigest: String?,
    val extensionSetSha256: String?,
    val eventDigest: String,
)

/** Off-host directory capture, interval history, and E-12 reinstatement engine. */
object DirectoryCustodyClosure {
    private const val CAPTURE_META = "closure.json"
    private const val EXT_MANIFEST = "extension-manifest.json"
    private const val FRAMES_DIR = "frames"
    private const val EXT_SUBDIR = "custody-v1"
    private const val INTERVAL_FILENAME_WIDTH = 8

    /** Capture the complete committed prefix and custody-v1 extension under writer.lock into an immutable directory. */
    fun capture(
        witnessRoot: Path,
        identity: WitnessIdentity,
        destination: Path,
        externalExclusionRef: String,
    ): OffHostClosure {
        require(externalExclusionRef.isNotBlank())
        require(Files.notExists(destination, NOFOLLOW_LINKS)) { "Capture destination must be create-only" }
        val dw = DirectoryWitness(witnessRoot, identity)
        return dw.withExclusiveLock { dir ->
            val ext = DirectoryCustodyExtension(dir, identity)
            if (!ext.verifyConsistencyUnlocked(dir)) throw WitnessUnavailableException("Witness inconsistent before capture")
            val entries = DirectoryCustodyRules.replayOldestFirst(dw)
            val tip = entries.last().head
            Files.createDirectories(destination.resolve(FRAMES_DIR))
            for (entry in entries) {
                val framePath = dir.resolve(entry.head.digest)
                val bytes = DirectoryCustodyFiles.readFile(framePath)
                DirectoryCustodyFiles.writeAtomic(destination.resolve(FRAMES_DIR).resolve(entry.head.digest), bytes)
            }
            val manifest = copyExtensionAndBuildManifest(dir, destination.resolve(EXT_SUBDIR))
            val manifestBytes = WitnessCoordinates.encode(manifest)
            val extSetSha = DirectoryCustodyFiles.sha256Hex(manifestBytes)
            DirectoryCustodyFiles.writeAtomic(destination.resolve(EXT_MANIFEST), manifestBytes)
            val closureDoc =
                WitnessCoordinates.encode(
                    mapOf(
                        "format" to 1L,
                        "installation_id" to identity.installation.toString(),
                        "witness_id" to identity.witness.toString(),
                        "epoch" to tip.fence,
                        "sequence" to tip.sequence,
                        "head_digest" to tip.digest,
                        "extension_set_sha256" to extSetSha,
                        "external_exclusion_ref" to externalExclusionRef,
                    ),
                )
            DirectoryCustodyFiles.writeAtomic(destination.resolve(CAPTURE_META), closureDoc)
            OffHostClosure(destination, identity.installation, identity.witness, tip, extSetSha)
        }
    }

    /** Verify E-12(i-a), E-12(i-b), prefix continuity, and E-12(ii) relational consistency of a capture. */
    fun verifyCapture(
        captureDir: Path,
        identity: WitnessIdentity,
    ): OffHostClosure {
        val meta = WitnessCoordinates.document(DirectoryCustodyFiles.readFile(captureDir.resolve(CAPTURE_META)))
        require(meta["format"] == 1L)
        require(meta["installation_id"] == identity.installation.toString())
        require(meta["witness_id"] == identity.witness.toString())
        val expectedHead =
            WitnessHead(
                identity,
                requireNotNull(meta["sequence"] as? Long),
                requireNotNull(meta["epoch"] as? Long),
                requireNotNull(meta["head_digest"] as? String),
            )
        val expectedSetSha = requireNotNull(meta["extension_set_sha256"] as? String)
        val entries = verifyPrefixFrames(captureDir.resolve(FRAMES_DIR), identity, expectedHead)
        val extRoot = captureDir.resolve(EXT_SUBDIR)
        verifyExtensionDigests(captureDir.resolve(EXT_MANIFEST), extRoot, expectedSetSha)
        val cutover = DirectoryCustodyFiles.readCutoverOrNull(captureDir)
        val reports = DirectoryCustodyFiles.loadAllReports(captureDir)
        val pending = DirectoryCustodyFiles.loadAllPending(captureDir)
        val consumed = DirectoryCustodyFiles.loadAllConsumed(captureDir)
        val steps = DirectoryCustodyFiles.loadAllSteps(captureDir)
        check(
            DirectoryCustodyRules.verifyConsistency(identity.installation, cutover, entries, reports, pending, consumed, steps),
        ) { "E-12(ii) relational consistency failed" }
        return OffHostClosure(captureDir, identity.installation, identity.witness, expectedHead, expectedSetSha)
    }

    /**
     * Reinstate a rewound directory witness from a verified final closure [captureDir], or verify that local
     * [witnessRoot] is a valid `restore-witness` descendant of `C.head` (returning `false` when already descended
     * and `true` when `C` was copied before atomic `head` replacement).
     *
     * Requires caller to have verified refreshed registry, last-interval finality, and uninterrupted external exclusion.
     */
    fun reinstateOrVerifyDescendant(
        witnessRoot: Path,
        identity: WitnessIdentity,
        captureDir: Path,
        lastIntervalFinal: Boolean,
        uninterruptedExclusion: Boolean,
        nextEpoch: Long? = null,
    ): Boolean {
        if (!lastIntervalFinal || !uninterruptedExclusion) {
            throw WitnessRefusedException("Off-host interval finality or uninterrupted exclusion missing")
        }
        val closure = verifyCapture(captureDir, identity)
        val captureEntries = verifyPrefixFrames(captureDir.resolve(FRAMES_DIR), identity, closure.head)
        val dw = DirectoryWitness(witnessRoot, identity)
        return dw.withExclusiveLock { dir ->
            val localHeadEntry = dw.currentOrNullUnlocked()
            val localEntries = if (localHeadEntry == null) emptyList() else DirectoryCustodyRules.replayOldestFirst(dw)
            if (localEntries.size > captureEntries.size) {
                verifyDescendant(dir, captureDir, localEntries, captureEntries, closure.head, nextEpoch)
                return@withExclusiveLock false
            }
            verifyRewoundPrefix(localEntries, captureEntries)
            copyFramesAndExtension(dir, captureDir, captureEntries)
            val tmpHead = dir.resolve("pending-reinstate-${UUID.randomUUID()}")
            DirectoryCustodyFiles.writeAtomic(tmpHead, closure.head.digest.toByteArray(Charsets.US_ASCII))
            Files.move(tmpHead, dir.resolve("head"), ATOMIC_MOVE, REPLACE_EXISTING)
            DirectoryCustodyFiles.syncDir(dir)
            check(dw.currentUnlocked().head == closure.head)
            true
        }
    }

    /** Append one immutable interval open or close event under `admission/<installation>/<witness>/`. */
    fun appendIntervalEvent(
        offHostRoot: Path,
        identity: WitnessIdentity,
        intervalId: Long,
        event: String,
        predecessorDigest: String?,
        captureRef: String? = null,
        headDigest: String? = null,
        extensionSetSha256: String? = null,
    ): AdmissionIntervalEvent {
        require(intervalId > 0 && (event == "open" || event == "close"))
        val dir = admissionDir(offHostRoot, identity)
        Files.createDirectories(dir)
        val existing = readIntervalHistory(offHostRoot, identity)
        val expectedPrev = existing.lastOrNull()?.eventDigest
        require(predecessorDigest == expectedPrev) { "Interval predecessor digest mismatch" }
        val expectedId = if (event == "open") (existing.lastOrNull()?.intervalId ?: 0L) + 1L else existing.last().intervalId
        require(intervalId == expectedId) { "Interval ID out of order" }
        if (event == "open") {
            require(existing.isEmpty() || existing.last().event == "close") { "Previous interval still open" }
        } else {
            require(existing.isNotEmpty() && existing.last().event == "open") { "No open interval to close" }
            require(!captureRef.isNullOrBlank() && !headDigest.isNullOrBlank() && !extensionSetSha256.isNullOrBlank())
        }
        val body =
            WitnessCoordinates.encode(
                mapOf(
                    "format" to 1L,
                    "installation_id" to identity.installation.toString(),
                    "witness_id" to identity.witness.toString(),
                    "interval_id" to intervalId,
                    "event" to event,
                    "predecessor_digest" to predecessorDigest,
                    "capture_ref" to captureRef,
                    "head_digest" to headDigest,
                    "extension_set_sha256" to extensionSetSha256,
                ),
            )
        val digest = DirectoryCustodyFiles.sha256Hex(body)
        val fileName = "${existing.size.toString().padStart(INTERVAL_FILENAME_WIDTH, '0')}-$event-$intervalId.json"
        val target = dir.resolve(fileName)
        require(Files.notExists(target, NOFOLLOW_LINKS))
        DirectoryCustodyFiles.writeAtomic(target, body)
        return AdmissionIntervalEvent(intervalId, event, predecessorDigest, captureRef, headDigest, extensionSetSha256, digest)
    }

    /** Read and verify contiguous off-host interval history. */
    fun readIntervalHistory(
        offHostRoot: Path,
        identity: WitnessIdentity,
    ): List<AdmissionIntervalEvent> {
        val dir = admissionDir(offHostRoot, identity)
        if (Files.notExists(dir, NOFOLLOW_LINKS)) return emptyList()
        val files = DirectoryCustodyFiles.listJsonFiles(dir)
        var prevDigest: String? = null
        return files.map { file ->
            val bytes = DirectoryCustodyFiles.readFile(file)
            val doc = WitnessCoordinates.document(bytes)
            require(doc["installation_id"] == identity.installation.toString())
            require(doc["witness_id"] == identity.witness.toString())
            val pred = doc["predecessor_digest"] as? String
            require(pred == prevDigest) { "Broken interval chain at ${file.fileName}" }
            val digest = DirectoryCustodyFiles.sha256Hex(bytes)
            prevDigest = digest
            AdmissionIntervalEvent(
                intervalId = requireNotNull(doc["interval_id"] as? Long),
                event = requireNotNull(doc["event"] as? String),
                predecessorDigest = pred,
                captureRef = doc["capture_ref"] as? String,
                headDigest = doc["head_digest"] as? String,
                extensionSetSha256 = doc["extension_set_sha256"] as? String,
                eventDigest = digest,
            )
        }
    }

    /** True iff history is non-empty, ends on a close event, and that close references [closure]. */
    fun provesLastIntervalClosed(
        offHostRoot: Path,
        identity: WitnessIdentity,
        closure: OffHostClosure,
        expectedCaptureRef: String,
    ): Boolean {
        val history = readIntervalHistory(offHostRoot, identity)
        val last = history.lastOrNull() ?: return false
        return last.event == "close" &&
            last.captureRef == expectedCaptureRef &&
            last.headDigest == closure.head.digest &&
            last.extensionSetSha256 == closure.extensionSetSha256
    }

    private fun admissionDir(
        offHostRoot: Path,
        identity: WitnessIdentity,
    ): Path = offHostRoot.resolve("admission").resolve(identity.installation.toString()).resolve(identity.witness.toString())

    private fun copyExtensionAndBuildManifest(
        sourceRoot: Path,
        destExtDir: Path,
    ): Map<String, String> {
        val srcExt = DirectoryCustodyFiles.extDir(sourceRoot)
        Files.createDirectories(destExtDir)
        val manifest = sortedMapOf<String, String>()
        Files.walk(srcExt).use { stream ->
            stream.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.sorted().forEach { file ->
                val rel = srcExt.relativize(file).toString().replace('\\', '/')
                val bytes = DirectoryCustodyFiles.readFile(file)
                DirectoryCustodyFiles.writeAtomic(destExtDir.resolve(rel), bytes)
                manifest[rel] = DirectoryCustodyFiles.sha256Hex(bytes)
            }
        }
        return manifest
    }

    private fun verifyPrefixFrames(
        framesDir: Path,
        identity: WitnessIdentity,
        expectedHead: WitnessHead,
    ): List<WitnessEntry> {
        val reversed = mutableListOf<WitnessEntry>()
        var digest: String? = expectedHead.digest
        while (digest != null) {
            val bytes = DirectoryCustodyFiles.readFile(framesDir.resolve(digest))
            val entry = WitnessFrames.decode(bytes, identity)
            check(entry.head.digest == digest)
            if (reversed.isNotEmpty()) reversed.last().requireEarlier(entry)
            reversed += entry
            digest = entry.predecessor
        }
        check(reversed.isNotEmpty() && reversed.first().head == expectedHead)
        check(reversed.last().kind == WitnessKind.ENROLL && reversed.last().head.sequence == 0L)
        return reversed.asReversed()
    }

    private fun verifyExtensionDigests(
        manifestFile: Path,
        extDir: Path,
        expectedSetSha: String,
    ) {
        val manifestBytes = DirectoryCustodyFiles.readFile(manifestFile)
        // E-12(i-b): sha256(manifest) == closure.extension_set_sha256
        check(DirectoryCustodyFiles.sha256Hex(manifestBytes) == expectedSetSha) { "E-12(i-b) extension_set_sha256 mismatch" }
        val manifest = WitnessCoordinates.document(manifestBytes)
        val actualFiles = sortedMapOf<String, ByteArray>()
        Files.walk(extDir).use { stream ->
            stream.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.sorted().forEach { file ->
                val rel = extDir.relativize(file).toString().replace('\\', '/')
                actualFiles[rel] = DirectoryCustodyFiles.readFile(file)
            }
        }
        // E-12(i-a): exact key set and per-record SHA-256
        check(actualFiles.keys == manifest.keys) { "E-12(i-a) extension file set mismatch" }
        for ((rel, bytes) in actualFiles) {
            val expected = requireNotNull(manifest[rel] as? String)
            check(DirectoryCustodyFiles.sha256Hex(bytes) == expected) { "E-12(i-a) file digest mismatch for $rel" }
        }
    }

    private fun verifyDescendant(
        localDir: Path,
        captureDir: Path,
        localEntries: List<WitnessEntry>,
        captureEntries: List<WitnessEntry>,
        captureHead: WitnessHead,
        nextEpoch: Long?,
    ) {
        for (i in captureEntries.indices) {
            check(localEntries[i].head == captureEntries[i].head) { "Local history forks from verified capture" }
        }
        val firstBeyond = localEntries[captureEntries.size]
        val barrier =
            RecoveryFence.decode(firstBeyond)
                ?: throw WitnessRefusedException("Local entry beyond capture is not a reconstruction barrier")
        check(barrier.original == captureHead) { "Reconstruction barrier does not originate at C.head" }
        if (nextEpoch != null) check(barrier.epoch == nextEpoch && barrier.epoch > captureHead.fence)
        val localExt = snapshotDirMap(DirectoryCustodyFiles.extDir(localDir))
        val capExt = snapshotDirMap(captureDir.resolve(EXT_SUBDIR))
        check(localExt.keys == capExt.keys && localExt.all { (k, v) -> v.contentEquals(capExt[k]) }) {
            "Local extension state diverges from verified capture"
        }
    }

    private fun verifyRewoundPrefix(
        localEntries: List<WitnessEntry>,
        captureEntries: List<WitnessEntry>,
    ) {
        for (i in localEntries.indices) {
            check(localEntries[i].head == captureEntries[i].head) { "Local rewound prefix forks from capture at $i" }
        }
    }

    private fun copyFramesAndExtension(
        localDir: Path,
        captureDir: Path,
        captureEntries: List<WitnessEntry>,
    ) {
        val framesDir = captureDir.resolve(FRAMES_DIR)
        for (entry in captureEntries) {
            val target = localDir.resolve(entry.head.digest)
            val bytes = DirectoryCustodyFiles.readFile(framesDir.resolve(entry.head.digest))
            if (Files.exists(target, NOFOLLOW_LINKS)) {
                check(DirectoryCustodyFiles.readFile(target).contentEquals(bytes))
            } else {
                DirectoryCustodyFiles.writeAtomic(target, bytes)
            }
        }
        val localExt = DirectoryCustodyFiles.extDir(localDir)
        if (Files.exists(localExt, NOFOLLOW_LINKS)) localExt.toFile().deleteRecursively()
        val capExt = captureDir.resolve(EXT_SUBDIR)
        Files.walk(capExt).use { stream ->
            stream.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.sorted().forEach { src ->
                val rel = capExt.relativize(src).toString().replace('\\', '/')
                val dest = localExt.resolve(rel)
                DirectoryCustodyFiles.writeAtomic(dest, DirectoryCustodyFiles.readFile(src))
                Files.setPosixFilePermissions(dest, PosixFilePermissions.fromString("rw-r-----"))
            }
        }
        DirectoryCustodyFiles.syncDir(localDir)
    }

    private fun snapshotDirMap(dir: Path): Map<String, ByteArray> {
        if (Files.notExists(dir, NOFOLLOW_LINKS)) return emptyMap()
        val out = sortedMapOf<String, ByteArray>()
        Files.walk(dir).use { stream ->
            stream.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.sorted().forEach { file ->
                out[dir.relativize(file).toString().replace('\\', '/')] = DirectoryCustodyFiles.readFile(file)
            }
        }
        return out
    }
}
