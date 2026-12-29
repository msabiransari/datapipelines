package co.datapipelines.pages.store

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** The in-process operator boundary: exit status, the single diagnostic line and no reply before custody is proven. */
class PagesStoreMainTest {
    private val installation = "4216811d-8da3-4ab1-a43e-8f768b426c69"

    private fun run(
        args: Array<String>,
        environment: Map<String, String>,
    ): Triple<Int, List<String>, List<String>> {
        val output = mutableListOf<String>()
        val diagnostic = mutableListOf<String>()
        val status = PagesStoreMain.execute(args, environment, output::add, diagnostic::add)
        return Triple(status, output, diagnostic)
    }

    @Test
    fun `a malformed command line returns the usage line and status 2 before reading custody`() {
        listOf(arrayOf(), arrayOf("enroll"), arrayOf("enroll", "--installation"), arrayOf("unknown", "--installation", installation))
            .forEach { args ->
                run(args, emptyMap()) shouldBe Triple(2, emptyList(), listOf("Usage: dp-pages-store <command> <options>"))
            }
    }

    @Test
    fun `a command without proven host custody returns only the closed refusal`(
        @TempDir dir: Path,
    ) {
        val lock = Files.createFile(dir.resolve("enrollment.lock")).toRealPath()
        val profile = dir.resolve("absent-profile.json").toString()
        val refusal = Triple(1, emptyList<String>(), listOf("""{"code":"page.unavailable"}"""))
        val args = arrayOf("enroll", "--installation", installation)
        run(args, mapOf("DP_PAGES_STORE_PROFILE" to profile)) shouldBe refusal
        run(args, mapOf("DP_PAGES_CUSTODY_INHERITED" to "8", "DP_PAGES_CUSTODY_LOCK_FILE" to lock.toString())) shouldBe refusal
        val unproven =
            mapOf(
                "DP_PAGES_CUSTODY_INHERITED" to "9",
                "DP_PAGES_CUSTODY_LOCK_FILE" to lock.toString(),
                "DP_PAGES_STORE_PROFILE" to profile,
            )
        run(args, unproven) shouldBe refusal
        run(args, mapOf("DP_PAGES_CUSTODY_INHERITED" to "9", "DP_PAGES_CUSTODY_LOCK_FILE" to "relative.lock")) shouldBe refusal
    }

    @Test
    fun `only an enrollment conflict refusal names its installation while P4 conflicts are code-only`() {
        val id = UUID.fromString(installation)
        StoreRefusal(StoreFailure.CONFLICT, id).envelope() shouldBe """{"code":"page.conflict","installation_id":"$installation"}"""
        StoreRefusal(StoreFailure.CONFLICT).envelope() shouldBe """{"code":"page.conflict"}"""
        StoreFailure.entries.filter { it != StoreFailure.CONFLICT }.forEach { failure ->
            StoreRefusal(failure).envelope() shouldBe """{"code":"${failure.code}"}"""
        }
    }
}
