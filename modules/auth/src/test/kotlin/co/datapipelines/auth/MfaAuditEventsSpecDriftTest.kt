package co.datapipelines.auth

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

/**
 * Spec-drift guard for MFA audit events (#1237): every event constant in [MfaAuditEvents.ALL]
 * must appear verbatim in both `docs/auth.md` §10.1 and `docs/enums.md` §15.
 */
class MfaAuditEventsSpecDriftTest {
    @Test
    fun `every MFA audit event is documented in auth-md 10-1 and enums-md 15`() {
        val authEvents = parseTableEvents(RepoFiles.read(RepoFiles.AUTH_SPEC_PATH), "### 10.1 Events", "### 10.1A")
        val enumEvents = parseTableEvents(RepoFiles.read("docs/enums.md"), "## 15. `AuthAuditEvent`", "## 16.")

        MfaAuditEvents.ALL.size shouldBe 3
        withClue("docs/auth.md §10.1 events") { authEvents shouldContainAll MfaAuditEvents.ALL }
        withClue("docs/enums.md §15 events") { enumEvents shouldContainAll MfaAuditEvents.ALL }
    }

    @Test
    fun `auth login success documents the detail that says whether a code was verified`() {
        val row = Regex("""^\|\s*`auth\.login\.success`.*$""", RegexOption.MULTILINE)
        listOf(RepoFiles.AUTH_SPEC_PATH, "docs/enums.md").forEach { path ->
            withClue(path) {
                val rows = row.findAll(RepoFiles.read(path)).map { it.value }.toList()
                rows.size shouldBe 1
                rows.single() shouldContain "`${MfaLoginCompletion.AUTHENTICATOR_VERIFIED_DETAIL}`"
            }
        }
    }

    private fun parseTableEvents(
        doc: String,
        startHeading: String,
        endHeading: String,
    ): Set<String> {
        val start = doc.indexOf(startHeading)
        require(start >= 0) { "Missing heading: $startHeading" }
        val end = doc.indexOf(endHeading, start)
        require(end > start) { "Missing end heading: $endHeading" }
        return ROW_CODE
            .findAll(doc.substring(start, end))
            .map { it.groupValues[1] }
            .toSet()
    }

    private companion object {
        val ROW_CODE = Regex("""^\|\s*`([a-z0-9_.]+)`""", RegexOption.MULTILINE)
    }
}
