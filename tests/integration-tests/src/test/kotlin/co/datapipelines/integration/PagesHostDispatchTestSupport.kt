package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.StaticSizeKey
import co.datapipelines.pages.StaticSizes
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.JdbcOperations
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.zip.ZipFile
import javax.sql.DataSource

internal data class RawHttpResponse(
    val status: Int,
    val headers: Map<String, List<String>>,
    val rawBody: ByteArray,
) {
    val body: String get() = rawBody.toString(Charsets.UTF_8)

    fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()
}

internal data class SeededMixedSite(
    val pageId: UUID,
    val bodyHash: String,
    val logoHash: String,
    val logoBytes: ByteArray,
)

internal data class BootJarInspection(
    val digestText: String?,
    val leakedOperatorEntries: List<String>,
    val nestedLeakCount: Int,
)

internal object PagesHostDispatchTestSupport {
    private const val CR: Byte = 13
    private const val LF: Byte = 10

    @Suppress("LongParameterList")
    fun seedMixedSiteFixture(
        dataSource: DataSource,
        jdbc: JdbcOperations,
        designCompilation: DesignCompilation,
        workspaceId: UUID,
        siteId: UUID,
        customerHost: String,
    ): SeededMixedSite {
        val pageDesign =
            """
            {"name":"About","site":"community","route":"/about","title":"About us",
             "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[
               {"id":"intro","component":"heading@1","props":{"text":"Welcome Mixed Delivery"}},
               {"id":"body","component":"text@1","props":{"text":"Live delivery marker alpha-1353"}},
               {"id":"nav","component":"navigation@1","props":{"links":[{"label":"Home","path":"/about"}]}}]},
             "parameters":{},"bindings":{}}
            """.trimIndent()
        val pageId = UUID.randomUUID()
        val compiled =
            dataSource.connection.use { conn ->
                designCompilation.compile(
                    conn,
                    DesignAddress(workspaceId, DesignKind.PAGE, pageId),
                    DesignOperation.VALIDATE,
                    BodyOrigin.SUBMITTED,
                    pageDesign.toByteArray(Charsets.UTF_8),
                ) as CompileResult.Compiled
            }
        val logoBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02, 0x03)
        val logoHash = sha256Hex(logoBytes)
        insertWorkspaceAndPage(jdbc, workspaceId, pageId, compiled.design.canonical.toString(Charsets.UTF_8), compiled.design.digest)
        insertSiteAndAssets(jdbc, workspaceId, siteId, pageId, customerHost, logoHash, logoBytes)
        return SeededMixedSite(pageId, compiled.design.digest, logoHash, logoBytes)
    }

    private fun insertWorkspaceAndPage(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        pageId: UUID,
        canonicalText: String,
        bodyHash: String,
    ) {
        val actorId = UUID.randomUUID()
        jdbc.update(
            """
            INSERT INTO workspaces (id, name, display_name, is_personal, is_deleted, deactivated_at)
            VALUES (?, ?, 'Pages Mixed WS', false, false, NULL) ON CONFLICT DO NOTHING
            """.trimIndent(),
            workspaceId,
            "pages-mixed-ws",
        )
        jdbc.update(
            """
            INSERT INTO pages (id, workspace_id, name, current_version, revision, next_version)
            VALUES (?, ?, 'About', NULL, 1, 2) ON CONFLICT DO NOTHING
            """.trimIndent(),
            pageId,
            workspaceId,
        )
        jdbc.update(
            """
            INSERT INTO page_versions (
                workspace_id, object_id, version, status, schema_format,
                body_json, body_hash, pins_json, requirements_json,
                created_by, created_at, released_at, released_by
            )
            VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), now(), ?)
            ON CONFLICT DO NOTHING
            """.trimIndent(),
            workspaceId,
            pageId,
            canonicalText,
            bodyHash,
            actorId,
            actorId,
        )
        jdbc.update("UPDATE pages SET current_version = 1 WHERE id = ?", pageId)
    }

    @Suppress("LongParameterList")
    private fun insertSiteAndAssets(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        customerHost: String,
        logoHash: String,
        logoBytes: ByteArray,
    ) {
        jdbc.update(
            """
            INSERT INTO sites (id, workspace_id, name, enabled, revision, policies_json, branding_json)
            VALUES (?, ?, 'community', true, 1, '{}'::jsonb, '{}'::jsonb) ON CONFLICT DO NOTHING
            """.trimIndent(),
            siteId,
            workspaceId,
        )
        jdbc.update(
            "INSERT INTO site_origins (workspace_id, site_id, authority) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            workspaceId,
            siteId,
            customerHost,
        )
        jdbc.update(
            """
            INSERT INTO site_routes (workspace_id, site_id, page_id, exposed_version, route, skeleton, active)
            VALUES (?, ?, ?, 1, '/about', '/about', true) ON CONFLICT DO NOTHING
            """.trimIndent(),
            workspaceId,
            siteId,
            pageId,
        )
        jdbc.update(
            """
            INSERT INTO site_assets (site_id, asset_hash, media_type, bytes, byte_count)
            VALUES (?, ?, 'image/png', ?, ?) ON CONFLICT DO NOTHING
            """.trimIndent(),
            siteId,
            logoHash,
            logoBytes,
            logoBytes.size.toLong(),
        )
        jdbc.update(
            """
            INSERT INTO site_release_assets (site_id, asset_hash, page_id, exposed_version, branding_revision)
            VALUES (?, ?, ?, 1, NULL) ON CONFLICT DO NOTHING
            """.trimIndent(),
            siteId,
            logoHash,
            pageId,
        )
    }

    fun inspectBootJar(bootJar: Path): BootJarInspection {
        var digestText: String? = null
        val leaked = mutableListOf<String>()
        var nestedLeaks = 0
        ZipFile(bootJar.toFile()).use { boot ->
            for (entry in boot.entries().asSequence()) {
                val (digest, leak, nested) = inspectBootEntry(boot, entry)
                if (digest != null) digestText = digest
                if (leak != null) leaked += leak
                nestedLeaks += nested
            }
        }
        return BootJarInspection(digestText, leaked, nestedLeaks)
    }

    private fun inspectBootEntry(
        boot: ZipFile,
        entry: java.util.zip.ZipEntry,
    ): Triple<String?, String?, Int> {
        val name = entry.name
        if (name.contains("co/datapipelines/pages/operator/")) return Triple(null, name, 0)
        if (name == "BOOT-INF/classes/co/datapipelines/pages/build-digest.txt") {
            val text =
                boot
                    .getInputStream(entry)
                    .readAllBytes()
                    .toString(Charsets.UTF_8)
                    .trim()
            return Triple(text, null, 0)
        }
        if (name.startsWith("BOOT-INF/lib/pages-") || name.startsWith("BOOT-INF/lib/components-")) {
            val (hasDigest, hasOp) = inspectNestedJar(boot.getInputStream(entry).readAllBytes())
            return Triple(null, if (hasOp) "$name:operator" else null, if (hasDigest) 1 else 0)
        }
        return Triple(null, null, 0)
    }

    private fun inspectNestedJar(bytes: ByteArray): Pair<Boolean, Boolean> {
        val tmp = Files.createTempFile("nested-check-", ".jar")
        return try {
            Files.write(tmp, bytes)
            ZipFile(tmp.toFile()).use { nested ->
                val hasDigest = nested.getEntry("co/datapipelines/pages/build-digest.txt") != null
                val hasOp = nested.entries().asSequence().any { it.name.contains("co/datapipelines/pages/operator/") }
                hasDigest to hasOp
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun verifyStaticSizeLifecycle(
        dataSource: DataSource,
        siteId: UUID,
        pageId: UUID,
    ) {
        val kRetiring = StaticSizeKey(siteId, pageId, 1, "1".repeat(64))
        val kCurrent = StaticSizeKey(siteId, pageId, 1, "2".repeat(64))
        val kStaged = StaticSizeKey(siteId, pageId, 1, "3".repeat(64))
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                insertStaticSizes(conn, listOf(kRetiring to 1024L, kCurrent to 2048L, kStaged to 4096L))
                val sizes = StaticSizes(conn)
                sizes.lookup(listOf(kRetiring, kCurrent, kStaged)).size shouldBe 3
                sizes.reclaimObsolete(siteId, setOf(kCurrent, kStaged)) shouldBeGreaterThanOrEqual 1
                val after = sizes.lookup(listOf(kRetiring, kCurrent, kStaged))
                after.containsKey(kRetiring) shouldBe false
                after.containsKey(kCurrent) shouldBe true
                after.containsKey(kStaged) shouldBe true
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }

    private fun insertStaticSizes(
        conn: java.sql.Connection,
        rows: List<Pair<StaticSizeKey, Long>>,
    ) {
        val sql =
            """
            INSERT INTO site_static_sizes (site_id, page_id, exposed_version, input_digest, byte_count, overflow)
            VALUES (?, ?, ?, ?, ?, false) ON CONFLICT DO NOTHING
            """.trimIndent()
        for ((k, sz) in rows) {
            conn.prepareStatement(sql).use { st ->
                st.setObject(1, k.siteId)
                st.setObject(2, k.pageId)
                st.setInt(3, k.version)
                st.setString(4, k.digest)
                st.setLong(5, sz)
                st.executeUpdate()
            }
        }
    }

    @Suppress("LongParameterList")
    fun rawHttp(
        port: Int,
        method: String,
        target: String,
        host: String,
        contentType: String? = null,
        body: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): RawHttpResponse {
        val bodyBytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val req =
            buildString {
                append("$method $target HTTP/1.1\r\n")
                append("Host: $host\r\n")
                append("Connection: close\r\n")
                if (contentType != null) append("Content-Type: $contentType\r\n")
                if (body != null) append("Content-Length: ${bodyBytes.size}\r\n")
                extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
                append("\r\n")
            }
        return sendRaw(port, req.toByteArray(Charsets.ISO_8859_1) + bodyBytes)
    }

    @Suppress("LongParameterList")
    fun rawHttpChunked(
        port: Int,
        method: String,
        target: String,
        host: String,
        contentType: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): RawHttpResponse {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head =
            buildString {
                append("$method $target HTTP/1.1\r\n")
                append("Host: $host\r\n")
                append("Connection: close\r\n")
                append("Content-Type: $contentType\r\n")
                append("Transfer-Encoding: chunked\r\n")
                extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
                append("\r\n")
            }.toByteArray(Charsets.ISO_8859_1)
        val chunked =
            ByteArrayOutputStream().apply {
                write(head)
                write("${Integer.toHexString(bytes.size)}\r\n".toByteArray(Charsets.ISO_8859_1))
                write(bytes)
                write("\r\n0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            }
        return sendRaw(port, chunked.toByteArray())
    }

    private fun sendRaw(
        port: Int,
        wire: ByteArray,
    ): RawHttpResponse {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 10_000
            sock.getOutputStream().write(wire)
            sock.getOutputStream().flush()
            val all = sock.getInputStream().readAllBytes()
            val sep = findHeaderSeparator(all)
            val headText = String(all, 0, sep, StandardCharsets.ISO_8859_1)
            val rawBody = all.copyOfRange(sep + 4, all.size)
            val lines = headText.split("\r\n")
            val status = lines.first().split(' ')[1].toInt()
            val headers = parseHeaders(lines.drop(1))
            val decoded =
                if (headers["transfer-encoding"]?.any { it.contains("chunked", ignoreCase = true) } == true) {
                    decodeChunked(rawBody)
                } else {
                    rawBody
                }
            return RawHttpResponse(status, headers, decoded)
        }
    }

    private fun parseHeaders(lines: List<String>): Map<String, List<String>> {
        val headers = linkedMapOf<String, MutableList<String>>()
        for (line in lines) {
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim().lowercase()
                val v = line.substring(colon + 1).trim()
                headers.computeIfAbsent(k) { mutableListOf() }.add(v)
            }
        }
        return headers
    }

    private fun findHeaderSeparator(bytes: ByteArray): Int {
        for (i in 0..bytes.size - 4) {
            if (isCrLf(bytes, i) && isCrLf(bytes, i + 2)) return i
        }
        error("Malformed HTTP response without CRLFCRLF")
    }

    private fun isCrLf(
        bytes: ByteArray,
        offset: Int,
    ): Boolean = bytes[offset] == CR && bytes[offset + 1] == LF

    private fun decodeChunked(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var pos = 0
        while (pos < bytes.size) {
            var end = pos
            while (end + 1 < bytes.size && !isCrLf(bytes, end)) end++
            val len = String(bytes, pos, end - pos, StandardCharsets.ISO_8859_1).trim().toInt(16)
            pos = end + 2
            if (len == 0) break
            out.write(bytes, pos, len)
            pos += len + 2
        }
        return out.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
