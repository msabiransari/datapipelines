package co.datapipelines.web.pipelines

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.File

/**
 * #523 (A16, Security 1) — no path pushes without R4's checks. The runner is reachable only through the one mutation
 * entry, `PromotionService.promote`, which plans from the fresh inventory and only then hands the plan to the runner.
 * The scan reads every tracked production Kotlin file (`git ls-files` under `modules/`) and pins the exact set:
 *
 * - `PromotionRunner` is named only by its own file and by `PromotionService` (which builds it; no bean exposes it);
 * - among the files that name the type `PromotionTargetClient`, exactly one — `PromotionService` — calls a `.push(`
 *   or holds a `::push` reference, whatever the receiver is named (`client`, `target`, …). The runner is pure of HTTP
 *   and receives the push of one step from `promote`, so the one place the target's push is reached sits inside the
 *   entry that ran R4's checks. The declaration `fun push(` in `PromotionTargetClient.kt` is not a call (#523 r2, D2:
 *   the scan pins the property, not one receiver's spelling);
 * - no function anywhere returns `PromotionRunner`, so no `@Bean` method lets another component reach it;
 * - no type named `Closure` exists in the promotion package (the hand-written walker this lane removed).
 *
 * Non-vacuity: a scanned-file floor, and each expected file must really carry its reference.
 */
class PromotionRunnerReachabilityTest {
    @Test
    fun `the runner and the target's push are reached only through the one mutation entry`() {
        val root = repoRoot()
        val files = productionKotlin(root)
        if (files.size < SCAN_FLOOR) fail("the scan saw only ${files.size} production Kotlin files (floor $SCAN_FLOOR)")
        val texts = files.associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }

        withClue("files that name PromotionRunner") { namesOf(texts, RUNNER_TOKEN) shouldBe setOf(RUNNER_FILE, ENTRY_FILE) }
        val holders = texts.filterValues { CLIENT_TYPE.containsMatchIn(it) }
        withClue("files that name PromotionTargetClient (floor: the client's own file and the entry)") {
            namesOf(holders, CLIENT_TYPE).containsAll(setOf(CLIENT_FILE, ENTRY_FILE)) shouldBe true
        }
        withClue("files that name PromotionTargetClient and reach a push - a .push( call or a ::push reference") {
            namesOf(holders, PUSH_CALL) + namesOf(holders, PUSH_REFERENCE) shouldBe setOf(ENTRY_FILE)
        }
        withClue("a function returning PromotionRunner would let a @Bean expose it to every component") {
            texts.filterValues { RETURNS_RUNNER.containsMatchIn(it) }.keys.shouldBeEmpty()
        }
        withClue("a type named Closure in the promotion package (the hand-written walker is gone)") {
            texts
                .filterKeys { it.contains(PROMOTION_PACKAGE) }
                .filterValues { CLOSURE_TYPE.containsMatchIn(it) }
                .keys
                .shouldBeEmpty()
        }
    }

    @Test
    fun `the matchers see the spellings they exist for`() {
        RUNNER_TOKEN.containsMatchIn("private val runner: co.datapipelines.web.pipelines.PromotionRunner =") shouldBe true
        RUNNER_TOKEN.containsMatchIn("PromotionRunnerTest") shouldBe false
        PUSH_CALL.containsMatchIn("client.push(stepOf(x))") shouldBe true
        PUSH_CALL.containsMatchIn("targetClient .push (body)") shouldBe true
        PUSH_CALL.containsMatchIn("target.push(x)") shouldBe true
        PUSH_CALL.containsMatchIn("target\n    .push(x)") shouldBe true
        PUSH_CALL.containsMatchIn("fun push(body: Batch)") shouldBe false
        PUSH_REFERENCE.containsMatchIn("run(plan, id, budget, client::push)") shouldBe true
        PUSH_REFERENCE.containsMatchIn("val send = target :: push") shouldBe true
        PUSH_REFERENCE.containsMatchIn("val pushed = client::pushed") shouldBe false
        CLIENT_TYPE.containsMatchIn("private val target: PromotionTargetClient,") shouldBe true
        CLIENT_TYPE.containsMatchIn("PromotionTargetClientCacheTest") shouldBe false
        RETURNS_RUNNER.containsMatchIn("fun runner(): co.datapipelines.web.pipelines.PromotionRunner =") shouldBe true
        RETURNS_RUNNER.containsMatchIn("private val runner: PromotionRunner,") shouldBe false
        CLOSURE_TYPE.containsMatchIn("internal data class Closure(") shouldBe true
        CLOSURE_TYPE.containsMatchIn("private object Closure {") shouldBe true
        CLOSURE_TYPE.containsMatchIn("val closure = 1") shouldBe false
    }

    private fun namesOf(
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
        const val RUNNER_FILE = "PromotionRunner.kt"
        const val CLIENT_FILE = "PromotionTargetClient.kt"
        const val ENTRY_FILE = "PromotionService.kt"
        const val PROMOTION_PACKAGE = "/co/datapipelines/web/pipelines/"
        const val SCAN_FLOOR = 500
        const val ERROR_EXCERPT = 400
        val RUNNER_TOKEN = Regex("""\bPromotionRunner\b""")

        /** The type of the target's client, by its simple name. */
        val CLIENT_TYPE = Regex("""\bPromotionTargetClient\b""")

        /** A call of `push` on any receiver (`client.push(`, `target.push(`, a chained `.push(`), never its declaration. */
        val PUSH_CALL = Regex("""\.\s*push\s*\(""")

        /** A bound or unbound callable reference to `push` (`client::push`, `PromotionTargetClient::push`). */
        val PUSH_REFERENCE = Regex("""::\s*push\b""")

        /** `): PromotionRunner` with an optional package prefix — a function's declared return type. */
        val RETURNS_RUNNER = Regex("""\)\s*:\s*(?:[\w.]+\.)?PromotionRunner\b""")

        /** A class, object or interface declared with the name `Closure`, under any modifiers. */
        val CLOSURE_TYPE = Regex("""\b(?:class|object|interface)\s+Closure\b""")
    }
}
