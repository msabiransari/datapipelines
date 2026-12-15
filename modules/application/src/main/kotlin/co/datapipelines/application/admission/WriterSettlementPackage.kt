package co.datapipelines.application.admission

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Loads and verifies the packaged PostgreSQL writer settlement v1 SQL artifacts
 * (`write-settlement/v1/{install.sql,verify.sql,SHA256SUMS}`) in the JVM with zero host subprocesses.
 */
object WriterSettlementPackage {
    const val BASE_RESOURCE = "write-settlement/v1"
    const val INSTALL_FILE = "install.sql"
    const val VERIFY_FILE = "verify.sql"
    const val CHECKSUMS_FILE = "SHA256SUMS"
    const val EXPECTED_WRITER_CONTRACT_VERSION = 1

    /** Exact SHA-256 of shipped `write-settlement/v1/install.sql` bytes, pinned in the build-tested probe. */
    const val EXPECTED_INSTALL_SHA256 = "89c42bbfbb7c2d93784ed9e775a717526732697dc6d05aedc93a42273dfb5d06"

    /** Exact SHA-256 of shipped `write-settlement/v1/verify.sql` bytes. */
    const val EXPECTED_VERIFY_SHA256 = "24174e088d21c5e9d87cf9a76f8225c0bb35f4ca9daa62601a23cc4e1ca9e5ea"

    private val DOLLAR_ROUTINE_REGEX =
        Regex(
            """CREATE\s+FUNCTION\s+(dp_settlement\.[a-z_]+)\([^)]*\).*?AS\s+(\$[a-z_]+\$)(.*?)\2""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )

    private val cachedInstallBytes: ByteArray by lazy { readResourceBytes("$BASE_RESOURCE/$INSTALL_FILE") }
    private val cachedVerifyBytes: ByteArray by lazy { readResourceBytes("$BASE_RESOURCE/$VERIFY_FILE") }
    private val cachedChecksumsText: String by lazy {
        String(readResourceBytes("$BASE_RESOURCE/$CHECKSUMS_FILE"), StandardCharsets.UTF_8)
    }

    /** Returns exact shipped bytes of `install.sql`. */
    fun installBytes(): ByteArray = cachedInstallBytes.copyOf()

    /** Returns exact shipped bytes of `verify.sql`. */
    fun verifyBytes(): ByteArray = cachedVerifyBytes.copyOf()

    /** Returns UTF-8 text of `install.sql`. */
    fun installSql(): String = String(cachedInstallBytes, StandardCharsets.UTF_8)

    /** Returns UTF-8 text of `verify.sql`. */
    fun verifySql(): String = String(cachedVerifyBytes, StandardCharsets.UTF_8)

    /** Computes lowercase hex SHA-256 of [bytes] in the JVM. */
    fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    /** Parses `SHA256SUMS` as `filename -> lowercase sha256`. */
    fun parseChecksums(): Map<String, String> =
        cachedChecksumsText
            .lines()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .associate { line ->
                val parts = line.split(Regex("\\s+"), limit = 2)
                require(parts.size == 2) { "Malformed SHA256SUMS line: $line" }
                parts[1] to parts[0]
            }

    /** Verifies packaged SQL digests against both the pinned constants and `SHA256SUMS`. */
    fun verifyPackageIntegrity(): Boolean {
        val actualInstall = sha256Hex(cachedInstallBytes)
        val actualVerify = sha256Hex(cachedVerifyBytes)
        val sums = runCatching { parseChecksums() }.getOrNull() ?: return false
        return actualInstall == EXPECTED_INSTALL_SHA256 &&
            actualVerify == EXPECTED_VERIFY_SHA256 &&
            sums[INSTALL_FILE] == EXPECTED_INSTALL_SHA256 &&
            sums[VERIFY_FILE] == EXPECTED_VERIFY_SHA256
    }

    /** Extracts exact `dp_settlement.<name> -> trimmed routine body` directly from the packaged `install.sql`. */
    fun expectedRoutineBodies(): Map<String, String> =
        DOLLAR_ROUTINE_REGEX
            .findAll(installSql())
            .associate { match ->
                match.groupValues[ROUTINE_NAME_GROUP].lowercase() to match.groupValues[ROUTINE_BODY_GROUP].trim()
            }

    /** `<name>:<sha256 of the trimmed body>` for each packaged routine, in name order, as the catalog query returns them. */
    fun expectedRoutineBodyDigests(): List<String> =
        expectedRoutineBodies()
            .map { (name, body) ->
                val normalized = body.replace("\r\n", "\n").toByteArray(StandardCharsets.UTF_8)
                "${name.substringAfter('.')}:${sha256Hex(normalized)}"
            }.sorted()

    private const val ROUTINE_NAME_GROUP = 1
    private const val ROUTINE_BODY_GROUP = 3

    private fun readResourceBytes(path: String): ByteArray {
        val stream =
            requireNotNull(WriterSettlementPackage::class.java.classLoader.getResourceAsStream(path)) {
                "Packaged writer settlement resource missing: $path"
            }
        return stream.use { it.readBytes() }
    }
}
