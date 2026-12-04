package co.datapipelines.web.pipelines

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.File

/**
 * #786 §F.2, promotion-tree-walk D4 — the receiver-only import is reachable ONLY from the promotion receiver, and the
 * promotion-only writer only from that import. `EndpointPromotionImport` writes an API without the authoring capability,
 * and `EndpointWrites.insertPromotedRelease` stores a RELEASED row at a number the caller SENT; what keeps both receiver
 * operations is who can reach them: no route, no MCP tool, no bean another component could inject. The scan reads every
 * tracked production Kotlin file (`git ls-files` under `modules/`, `src/main/kotlin`) and pins the exact sets:
 *
 * - the promotion-only writer is referenced — a call, a function reference or a reflective name — only by
 *   `EndpointPromotionImport` (its definition in `EndpointWrites` aside);
 * - the import type is named only by its own file, `EndpointPromotion` (the API family's step port, which the
 *   receiver's save calls) and `PromotionConfiguration` (which constructs it INSIDE the `EndpointPromotion` bean
 *   method); the step port type is named only by `EndpointPromotion`, and `stepPort()` is called only by
 *   `PromotionConfiguration`, which hands the port to the receiver's step families;
 * - no function anywhere returns the import type, so no `@Bean` method exposes it to the context.
 *
 * The general repository insert is not this guard's: the local create and the conversion keep calling it.
 * Non-vacuity: a scanned-file floor, and each expected file must really carry its reference.
 */
class EndpointPromotionImportReachabilityTest {
    @Test
    fun `the receiver-only import is named, built and called only on the promotion receiver's path`() {
        val root = repoRoot()
        val files = productionKotlin(root)
        if (files.size < SCAN_FLOOR) fail("the scan saw only ${files.size} production Kotlin files (floor $SCAN_FLOOR)")
        val texts = files.associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }

        withClue("files that reference the promotion-only writer insertPromotedRelease") {
            filesMatching(texts, WRITER_REFERENCE) shouldBe setOf(OWN_FILE)
        }
        withClue("files that name EndpointPromotionImport") {
            filesMatching(texts, TYPE_TOKEN) shouldBe setOf(OWN_FILE, COLLABORATOR, ASSEMBLY)
        }
        withClue("files that name EndpointStepPort") { filesMatching(texts, PORT_TOKEN) shouldBe setOf(COLLABORATOR) }
        withClue("files that call stepPort()") { filesMatching(texts, PORT_CALL) shouldBe setOf(ASSEMBLY) }

        val exposing = texts.filterValues { RETURNS_TYPE.containsMatchIn(it) }.keys
        withClue("a function returning EndpointPromotionImport would let a @Bean expose it to every component") {
            exposing.shouldBeEmpty()
        }
    }

    @Test
    fun `the matchers see the spellings they exist for`() {
        TYPE_TOKEN.containsMatchIn("co.datapipelines.application.endpoints.EndpointPromotionImport(") shouldBe true
        WRITER_REFERENCE.containsMatchIn("writes.insertPromotedRelease(route, 3, body, actor)") shouldBe true
        WRITER_REFERENCE.containsMatchIn("val write = writes::insertPromotedRelease") shouldBe true
        WRITER_REFERENCE.containsMatchIn("""getMethod("insertPromotedRelease", UUID::class.java)""") shouldBe true
        WRITER_REFERENCE.containsMatchIn("    fun insertPromotedRelease(") shouldBe false
        PORT_CALL.containsMatchIn("endpointPromotion.stepPort()") shouldBe true
        PORT_CALL.containsMatchIn("    fun stepPort(): PromotionStepPort") shouldBe false
        RETURNS_TYPE.containsMatchIn("fun importer(x: Int): co.datapipelines.application.endpoints.EndpointPromotionImport =") shouldBe true
        RETURNS_TYPE.containsMatchIn("fun importer(): EndpointPromotionImport {") shouldBe true
        RETURNS_TYPE.containsMatchIn("private val importer: EndpointPromotionImport,") shouldBe false
    }

    private fun filesMatching(
        texts: Map<String, String>,
        token: Regex,
    ): Set<String> =
        texts
            .filterValues { token.containsMatchIn(it) }
            .keys
            .map { it.substringAfterLast('/') }
            .toSet()

    private fun productionKotlin(root: File): List<File> {
        val process = ProcessBuilder("git", "ls-files", "-z", "modules").directory(root).redirectErrorStream(true).start()
        val listing = process.inputStream.bufferedReader().readText()
        val exit = process.waitFor()
        if (exit != 0) fail("git ls-files exited $exit in $root: ${listing.take(ERROR_EXCERPT)}")
        return listing
            .split('\u0000')
            .filter { it.endsWith(".kt") && "/src/main/kotlin/" in it }
            .map { File(root, it) }
            .filter { it.isFile }
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return requireNotNull(dir) { "repository root not found" }
    }

    private companion object {
        const val OWN_FILE = "EndpointPromotionImport.kt"
        const val COLLABORATOR = "EndpointPromotion.kt"
        const val ASSEMBLY = "PromotionConfiguration.kt"
        const val SCAN_FLOOR = 500
        const val ERROR_EXCERPT = 400
        val TYPE_TOKEN = Regex("""\bEndpointPromotionImport\b""")
        val PORT_TOKEN = Regex("""\bEndpointStepPort\b""")
        val PORT_CALL = Regex("""(?<!fun\s)\bstepPort\s*\(""")

        /** A call or a function reference of the writer, or its name in a string (a reflective lookup); never its definition. */
        val WRITER_REFERENCE = Regex("""(?<!fun\s)\binsertPromotedRelease\s*\(|::insertPromotedRelease\b|"insertPromotedRelease"""")

        /** `): EndpointPromotionImport` with an optional package prefix — a function's declared return type. */
        val RETURNS_TYPE = Regex("""\)\s*:\s*(?:[\w.]+\.)?EndpointPromotionImport\b""")
    }
}
