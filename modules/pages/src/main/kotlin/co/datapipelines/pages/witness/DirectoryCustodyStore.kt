package co.datapipelines.pages.witness

import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.StoreParticipant
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermission.GROUP_WRITE
import java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** Stored R1 record on the directory custody-v1 backend. */
internal data class StoredDirReport(
    val evidenceId: UUID,
    val installation: UUID,
    val workspaceId: UUID,
    val holdGeneration: UUID,
    val holdPosition: UUID,
    val markers: ParticipantMarkers,
    val canonicalReleasePayload: ByteArray,
    val participants: List<ReportParticipant>,
    val manifestDigest: String,
    val recordedSequence: Long,
    val reportOrder: Long,
    val inputsDigest: String,
)

/** Stored R2 record on the directory custody-v1 backend. */
internal data class StoredDirPending(
    val installation: UUID,
    val evidenceId: UUID,
    val operationId: UUID,
    val siteId: UUID,
    val expectedRevision: Long,
)

/** Stored R4 record on the directory custody-v1 backend. */
internal data class StoredDirConsumed(
    val installation: UUID,
    val evidenceId: UUID,
    val operationId: UUID,
)

/** Low-level file I/O, codecs, Current(E), and E-12(ii) checks for directory custody-v1. */
internal object DirectoryCustodyFiles {
    const val EXT_DIR = "custody-v1"
    const val CUTOVER_FILE = "cutover"
    const val REPORTS_DIR = "reports"
    const val PENDING_DIR = "pending"
    const val CONSUMED_DIR = "consumed"
    const val STEPS_DIR = "steps"
    private const val MAX_FILE_BYTES = 1_048_576
    private val HEX = HexFormat.of()

    fun extDir(root: Path): Path = root.resolve(EXT_DIR)

    fun cutoverPath(root: Path): Path = extDir(root).resolve(CUTOVER_FILE)

    fun readCutoverOrNull(root: Path): CutoverPin? {
        val path = cutoverPath(root)
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        val doc = WitnessCoordinates.document(readFile(path))
        return CutoverPin(
            sequence = requireNotNull(doc["cutover_sequence"] as? Long),
            digest = doc["cutover_digest"] as? String,
        )
    }

    fun writeAtomic(
        target: Path,
        bytes: ByteArray,
    ) {
        val parent = target.parent
        createConfinedDir(parent)
        val tmp = parent.resolve(".tmp-${UUID.randomUUID()}")
        FileChannel.open(tmp, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { ch ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) check(ch.write(buf) > 0)
            ch.force(true)
        }
        Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-r-----"))
        Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)
        syncDir(parent)
    }

    private fun createConfinedDir(dir: Path) {
        val missing = mutableListOf<Path>()
        var cursor: Path? = dir
        while (cursor != null && Files.notExists(cursor, NOFOLLOW_LINKS)) {
            missing.add(cursor)
            cursor = cursor.parent
        }
        val mode = PosixFilePermissions.fromString("rwxr-x---")
        missing.asReversed().forEach { path ->
            Files.createDirectory(path, PosixFilePermissions.asFileAttribute(mode))
            Files.setPosixFilePermissions(path, mode)
        }
    }

    fun syncDir(dir: Path) {
        FileChannel.open(dir, READ, NOFOLLOW_LINKS).use { it.force(true) }
    }

    fun readFile(path: Path): ByteArray {
        check(Files.isRegularFile(path, NOFOLLOW_LINKS))
        return Files.newInputStream(path, READ, NOFOLLOW_LINKS).use {
            val bytes = it.readNBytes(MAX_FILE_BYTES + 1)
            check(bytes.size in 1..MAX_FILE_BYTES)
            bytes
        }
    }

    fun sha256Hex(bytes: ByteArray): String = HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun verifyFileModes(
        root: Path,
        servingUser: String,
    ) {
        val ext = extDir(root)
        requireCustody(Files.exists(ext, NOFOLLOW_LINKS)) { "custody-v1 missing" }
        val owner = Files.getOwner(root, NOFOLLOW_LINKS)
        Files.walk(ext).use { stream ->
            stream.forEach { path -> checkSinglePathMode(path, owner, servingUser) }
        }
    }

    private fun checkSinglePathMode(
        path: Path,
        owner: java.nio.file.attribute.UserPrincipal,
        servingUser: String,
    ) {
        requireCustody(!Files.isSymbolicLink(path)) { "Symlink in custody-v1" }
        val fileOwner = Files.getOwner(path, NOFOLLOW_LINKS)
        val perms = Files.getPosixFilePermissions(path, NOFOLLOW_LINKS)
        val safe = fileOwner == owner && GROUP_WRITE !in perms && OTHERS_WRITE !in perms
        val notServingOwned = fileOwner.name != servingUser
        requireCustody(safe && notServingOwned) { "Writable or foreign file in custody-v1" }
    }

    private inline fun requireCustody(
        condition: Boolean,
        message: () -> String,
    ) {
        if (!condition) throw WitnessUnavailableException(message())
    }

    fun loadAllReports(root: Path): List<StoredDirReport> =
        listJsonFiles(extDir(root).resolve(REPORTS_DIR)).map { DirectoryCustodyCodecs.decodeReport(readFile(it)) }

    fun loadAllPending(root: Path): List<StoredDirPending> =
        listJsonFiles(extDir(root).resolve(PENDING_DIR)).map { DirectoryCustodyCodecs.decodePending(readFile(it)) }

    fun loadAllConsumed(root: Path): List<StoredDirConsumed> =
        listJsonFiles(extDir(root).resolve(CONSUMED_DIR)).map { DirectoryCustodyCodecs.decodeConsumed(readFile(it)) }

    fun loadStepsForOp(
        root: Path,
        operationId: UUID,
    ): Map<String, ByteArray> {
        val dir = extDir(root).resolve(STEPS_DIR).resolve(operationId.toString())
        if (Files.notExists(dir, NOFOLLOW_LINKS)) return emptyMap()
        return listJsonFiles(dir).associate { file ->
            val doc = WitnessCoordinates.document(readFile(file))
            val key = requireNotNull(doc["step_key"] as? String)
            val hex = requireNotNull(doc["step_value_hex"] as? String)
            key to HEX.parseHex(hex)
        }
    }

    fun loadAllSteps(root: Path): List<Pair<UUID, String>> {
        val stepsRoot = extDir(root).resolve(STEPS_DIR)
        if (Files.notExists(stepsRoot, NOFOLLOW_LINKS)) return emptyList()
        val opDirs = Files.list(stepsRoot).use { s -> s.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }.toList() }
        return opDirs.flatMap { loadStepKeysForDir(it) }
    }

    private fun loadStepKeysForDir(opDir: Path): List<Pair<UUID, String>> {
        val opId = UUID.fromString(opDir.fileName.toString())
        return listJsonFiles(opDir).map { file ->
            val doc = WitnessCoordinates.document(readFile(file))
            opId to requireNotNull(doc["step_key"] as? String)
        }
    }

    fun listJsonFiles(dir: Path): List<Path> {
        if (Files.notExists(dir, NOFOLLOW_LINKS)) return emptyList()
        return Files.list(dir).use { stream ->
            stream.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && it.fileName.toString().endsWith(".json") }.sorted().toList()
        }
    }
}

/** Shared relational consistency (E-12(ii)) and Current(E) evaluator for the directory witness. */
internal object DirectoryCustodyRules {
    fun replayOldestFirst(witness: DirectoryWitness): List<WitnessEntry> {
        val newest = mutableListOf<WitnessEntry>()
        witness.replayUnlocked { newest += it }
        return newest.asReversed()
    }

    fun isCurrent(
        report: StoredDirReport,
        allReports: List<StoredDirReport>,
        cutover: CutoverPin,
        entriesOldestFirst: List<WitnessEntry>,
    ): Boolean {
        val tip = entriesOldestFirst.lastOrNull()?.head ?: return false
        val inBounds = report.recordedSequence in maxOf(0L, cutover.sequence)..tip.sequence
        val ready = inBounds && WorkspacePrefix.reconstructionsComplete(entriesOldestFirst)
        if (!ready) return false
        val folded = foldWorkspace(ContinuityScope(report.installation, report.workspaceId), entriesOldestFirst)
        val settledHeld =
            folded.state == WorkspacePrefix.State.HELD &&
                folded.holdGeneration == report.holdGeneration &&
                folded.position == report.holdPosition &&
                folded.pending == null
        val maxOrder =
            allReports
                .filter {
                    it.installation == report.installation &&
                        it.workspaceId == report.workspaceId &&
                        it.holdGeneration == report.holdGeneration
                }.maxOf { it.reportOrder }
        return settledHeld && report.reportOrder == maxOrder
    }

    fun foldWorkspace(
        scope: ContinuityScope,
        entriesOldestFirst: List<WitnessEntry>,
    ): WorkspacePrefix {
        val newestFirst = entriesOldestFirst.asReversed()
        val tip = newestFirst.first().head
        return WorkspacePrefix.reconstruct(scope) { visit ->
            newestFirst.forEach(visit)
            tip
        }
    }

    fun verifyConsistency(
        installation: UUID,
        cutover: CutoverPin?,
        entriesOldestFirst: List<WitnessEntry>,
        reports: List<StoredDirReport>,
        pending: List<StoredDirPending>,
        consumed: List<StoredDirConsumed>,
        steps: List<Pair<UUID, String>>,
    ): Boolean {
        if (cutover == null) return false
        val cutOk = checkCutover(cutover, entriesOldestFirst, reports, pending)
        val relOk = cutOk && checkRelations(installation, cutover, entriesOldestFirst, reports, pending, consumed, steps)
        return relOk && checkReleases(installation, cutover, entriesOldestFirst, reports, pending, consumed)
    }

    private fun checkCutover(
        cutover: CutoverPin,
        entries: List<WitnessEntry>,
        reports: List<StoredDirReport>,
        pending: List<StoredDirPending>,
    ): Boolean {
        if (entries.isEmpty()) {
            return cutover.sequence == -1L && cutover.digest == null && reports.isEmpty() && pending.isEmpty()
        }
        val tipSeq = entries.last().head.sequence
        val match = if (cutover.sequence >= 0) entries.firstOrNull { it.head.sequence == cutover.sequence } else null
        return cutover.sequence < 0 || (cutover.sequence <= tipSeq && match?.head?.digest == cutover.digest)
    }

    private fun checkRelations(
        installation: UUID,
        cutover: CutoverPin,
        entries: List<WitnessEntry>,
        reports: List<StoredDirReport>,
        pending: List<StoredDirPending>,
        consumed: List<StoredDirConsumed>,
        steps: List<Pair<UUID, String>>,
    ): Boolean {
        val tipSeq = entries.lastOrNull()?.head?.sequence ?: -1L
        val floor = maxOf(0L, cutover.sequence)
        val reportIds = reports.map { it.evidenceId }.toSet()
        val uniqueOps = pending.map { it.operationId }.toSet()
        val pendByEid = pending.associateBy { it.evidenceId }
        val r1Ok = reports.all { it.installation == installation && it.recordedSequence in floor..tipSeq }
        val r2Ok = pending.all { it.installation == installation && it.evidenceId in reportIds } && uniqueOps.size == pending.size
        val r4Ok = consumed.all { it.installation == installation && pendByEid[it.evidenceId]?.operationId == it.operationId }
        return r1Ok && r2Ok && r4Ok && steps.all { (opId, _) -> opId in uniqueOps }
    }

    private fun checkReleases(
        installation: UUID,
        cutover: CutoverPin,
        entries: List<WitnessEntry>,
        reports: List<StoredDirReport>,
        pending: List<StoredDirPending>,
        consumed: List<StoredDirConsumed>,
    ): Boolean {
        val tipSeq = entries.lastOrNull()?.head?.sequence ?: return true
        val reportsById = reports.associateBy { it.evidenceId }
        val pendById = pending.associateBy { it.evidenceId }
        val consById = consumed.associateBy { it.evidenceId }
        for (entry in entries) {
            if (entry.kind != WitnessKind.RELEASE) continue
            val pos = WorkspaceEvidence.decode(entry).position
            val rep = reportsById[pos]
            if (entry.head.sequence <= cutover.sequence) {
                if (rep != null) return false
            } else {
                val ok =
                    rep != null &&
                        rep.installation == installation &&
                        rep.recordedSequence < entry.head.sequence &&
                        entry.head.sequence <= tipSeq &&
                        rep.canonicalReleasePayload.contentEquals(entry.payload) &&
                        pendById[pos] != null &&
                        consById[pos]?.operationId == pendById[pos]?.operationId
                if (!ok) return false
            }
        }
        return true
    }
}
