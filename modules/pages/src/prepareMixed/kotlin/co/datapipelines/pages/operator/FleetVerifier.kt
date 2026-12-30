package co.datapipelines.pages.operator

import co.datapipelines.pages.PagesBuildDigest
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.witness.WitnessCoordinates
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.HexFormat
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Operator `--verify-fleet` verifier (P7 A2 + P2 4th replacement case `1348-r4-2 R6-2`).
 *
 * Independently extracts `build-capabilities.json` (and `build-digest.txt` when present in a bootJar)
 * from 1 or 2 candidate archives, computes the exact canonical intersection + SHA-256, and UNCONDITIONALLY
 * evaluates authoritative deployment history before admission — even when a valid fleet pair is present
 * and enrollment pins/mounts are omitted under absent or `stock` admission mode.
 */
object FleetVerifier {
    data class FleetRequest(
        val archives: List<Path>,
        val admissionMode: String?,
        val hasEnrollmentPins: Boolean,
        val hasEnrollmentMount: Boolean,
        val expectedCapabilitiesFile: Path? = null,
        val expectedCapabilitiesSha256: String? = null,
        val historySnapshotFile: Path? = null,
        val historyJdbcUrl: String? = null,
        val historyDbUser: String? = null,
        val historyDbPasswordFile: Path? = null,
        val outputFile: Path? = null,
    )

    data class FleetResult(
        val admitted: Boolean,
        val reason: String,
        val intersectionJson: String? = null,
        val intersectionSha256: String? = null,
        val buildDigests: List<String> = emptyList(),
        val historyEnrolled: Boolean = false,
        val dualLossNote: String = DUAL_LOSS_RESIDUAL,
    )

    const val DUAL_LOSS_RESIDUAL = "accepted residual"

    @Suppress("ReturnCount")
    fun verify(request: FleetRequest): FleetResult {
        if (request.archives.isEmpty() || request.archives.size > 2) {
            return FleetResult(false, "invalid_archive_count")
        }
        val mode = request.admissionMode?.trim()?.takeIf { it.isNotEmpty() }
        if (mode != null && mode != "stock" && mode != "enrolled") {
            return FleetResult(false, "invalid_admission_mode")
        }

        val extracted =
            runCatching { request.archives.map(::extractBuildMetadata) }.getOrElse {
                return FleetResult(false, "unreadable_or_invalid_archive")
            }

        val intersected = intersect(extracted.map { it.capabilities })
        val encoded = encodeCanonical(intersected)
        val digest = sha256Hex(encoded)

        if (!matchesExpectedFleet(request, encoded, digest)) {
            return FleetResult(false, "fleet_capabilities_mismatch", encoded.toString(Charsets.UTF_8), digest)
        }

        val historyEnrolled =
            runCatching { checkAuthoritativeHistory(request) }.getOrElse {
                return FleetResult(false, "history_unavailable")
            }

        val policyRefusal =
            checkAdmissionPolicy(
                mode = mode,
                archiveCount = request.archives.size,
                hasFleetPair = request.expectedCapabilitiesFile != null && request.expectedCapabilitiesSha256 != null,
                hasPins = request.hasEnrollmentPins,
                hasMount = request.hasEnrollmentMount,
                historyEnrolled = historyEnrolled,
            )
        if (policyRefusal != null) {
            return FleetResult(
                admitted = false,
                reason = policyRefusal,
                intersectionJson = encoded.toString(Charsets.UTF_8),
                intersectionSha256 = digest,
                buildDigests = extracted.mapNotNull { it.buildDigest },
                historyEnrolled = historyEnrolled,
            )
        }

        request.outputFile?.let { out -> atomicWrite(out, encoded) }
        return FleetResult(
            admitted = true,
            reason = if (mode == "enrolled") "enrolled_admitted" else "virgin_stock_admitted",
            intersectionJson = encoded.toString(Charsets.UTF_8),
            intersectionSha256 = digest,
            buildDigests = extracted.mapNotNull { it.buildDigest },
            historyEnrolled = historyEnrolled,
        )
    }

    @Suppress("LongParameterList")
    private fun checkAdmissionPolicy(
        mode: String?,
        archiveCount: Int,
        hasFleetPair: Boolean,
        hasPins: Boolean,
        hasMount: Boolean,
        historyEnrolled: Boolean,
    ): String? =
        when {
            mode != "enrolled" && historyEnrolled -> "enrolled_history_refuses_stock"
            mode != "enrolled" && (hasPins || hasMount) -> "stock_conflicts_with_enrollment_inputs"
            mode == "enrolled" && (!hasPins || !hasMount) -> "enrolled_requires_pins_and_mount"
            mode == "enrolled" && !hasFleetPair -> "enrolled_requires_fleet_pair"
            archiveCount > 1 && !hasFleetPair -> "multi_build_requires_fleet_pair"
            else -> null
        }

    private fun matchesExpectedFleet(
        request: FleetRequest,
        encoded: ByteArray,
        digest: String,
    ): Boolean {
        val expectedFile = request.expectedCapabilitiesFile
        val expectedSha = request.expectedCapabilitiesSha256
        if (expectedFile == null && expectedSha == null) return true
        if (expectedFile == null || expectedSha == null) return false
        if (!Files.isRegularFile(expectedFile)) return false
        val actualBytes = Files.readAllBytes(expectedFile)
        val actualSha = sha256Hex(actualBytes)
        return actualSha == expectedSha && actualSha == digest && actualBytes.contentEquals(encoded)
    }

    private fun checkAuthoritativeHistory(request: FleetRequest): Boolean {
        request.historySnapshotFile?.let { path ->
            val root = WitnessCoordinates.document(Files.readAllBytes(path))
            return root["enrolled_history"] == true
        }
        val url = request.historyJdbcUrl ?: return false
        val user = requireNotNull(request.historyDbUser) { "historyDbUser required with historyJdbcUrl" }
        val password =
            request.historyDbPasswordFile?.let { Files.readString(it, Charsets.UTF_8).trimEnd('\r', '\n') }.orEmpty()
        DriverManager.getConnection(url, user, password).use { db ->
            val tableCheck =
                "SELECT EXISTS (SELECT 1 FROM information_schema.tables " +
                    "WHERE table_schema = 'public' AND table_name = 'site_continuity')"
            val queries =
                listOf(
                    tableCheck,
                    "SELECT EXISTS (SELECT 1 FROM public.site_continuity LIMIT 1)",
                    "SELECT EXISTS (SELECT 1 FROM public.site_operations LIMIT 1)",
                    "SELECT EXISTS (SELECT 1 FROM public.sites LIMIT 1)",
                )
            if (!queryBoolean(db, queries[0])) return false
            return queries.drop(1).any { queryBoolean(db, it) }
        }
    }

    private const val HISTORY_QUERY_TIMEOUT_SECONDS = 5

    private fun queryBoolean(
        db: java.sql.Connection,
        sql: String,
    ): Boolean =
        db.createStatement().use { st ->
            st.queryTimeout = HISTORY_QUERY_TIMEOUT_SECONDS
            st.executeQuery(sql).use { rs -> rs.next() && rs.getBoolean(1) }
        }

    private data class ExtractedBuild(
        val capabilities: PagesCapabilities,
        val buildDigest: String?,
    )

    private fun extractBuildMetadata(archive: Path): ExtractedBuild {
        ZipFile(archive.toFile()).use { zip ->
            val direct = zip.getEntry("co/datapipelines/pages/build-capabilities.json")
            if (direct != null) {
                val raw = zip.getInputStream(direct).use { it.readBytes() }
                return ExtractedBuild(PagesCapabilities.decode(raw), null)
            }
            val pagesJarEntry =
                zip.entries().asSequence().singleOrNull {
                    it.name.startsWith("BOOT-INF/lib/pages-") && it.name.endsWith(".jar")
                } ?: throw IllegalArgumentException("No pages module JAR inside $archive")
            val pagesBytes = zip.getInputStream(pagesJarEntry).use { it.readBytes() }
            val capBytes = readZipEntryFromBytes(pagesBytes, "co/datapipelines/pages/build-capabilities.json")
            val digestEntry = zip.getEntry("BOOT-INF/classes/co/datapipelines/pages/build-digest.txt")
            val digest =
                digestEntry?.let { entry ->
                    PagesBuildDigest.requireValid(
                        zip
                            .getInputStream(entry)
                            .use { it.readBytes() }
                            .toString(Charsets.UTF_8)
                            .trim(),
                    )
                }
            return ExtractedBuild(PagesCapabilities.decode(capBytes), digest)
        }
    }

    private fun readZipEntryFromBytes(
        zipBytes: ByteArray,
        entryName: String,
    ): ByteArray {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name == entryName) return zis.readBytes()
            }
        }
        throw IllegalArgumentException("Missing $entryName in nested pages archive")
    }

    private fun intersect(list: List<PagesCapabilities>): Map<String, Any> {
        val catalogs = list.map { it.catalogIds }.reduce { a, b -> a intersect b }.sorted()
        val schemas = intersectRanges(list.map { it.schemas })
        val writers = intersectRanges(list.map { it.writers })
        return linkedMapOf(
            "catalogIds" to catalogs,
            "schemas" to schemas,
            "writers" to writers,
        )
    }

    private fun intersectRanges(maps: List<Map<String, IntRange>>): Map<String, List<Int>> {
        val keys = maps.map { it.keys }.reduce { a, b -> a intersect b }.sorted()
        val result = linkedMapOf<String, List<Int>>()
        for (key in keys) {
            val low = maps.maxOf { it.getValue(key).first }
            val high = maps.minOf { it.getValue(key).last }
            if (low <= high) result[key] = listOf(low, high)
        }
        return result
    }

    private fun encodeCanonical(data: Map<String, Any>): ByteArray = WitnessCoordinates.encode(data)

    private fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
