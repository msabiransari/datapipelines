package co.datapipelines.application.oauth

import co.datapipelines.application.TestRepoFiles
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** The OAuth events written to `audit_log.event` are exactly the ones both audit catalogues list (#1239). */
class OauthAuditSpecDriftTest {
    @Test
    fun `the declared events are exactly the documented ones`() {
        withClue("docs/auth.md 10.1") { documented("docs/auth.md", "### 10.1 Events", "### 10.1A") shouldBe DECLARED }
        withClue("docs/enums.md 15") { documented("docs/enums.md", "## 15.", "## 16.") shouldBe DECLARED }
    }

    private fun documented(
        path: String,
        from: String,
        until: String,
    ): Set<String> {
        val text = TestRepoFiles.read(path)
        val start = text.indexOf(from)
        check(start >= 0) { "'$from' not found in $path" }
        val end = text.indexOf(until, start + from.length)
        check(end > start) { "'$until' not found after '$from' in $path" }
        return ROW
            .findAll(text.substring(start, end))
            .map { it.groupValues[1] }
            .toSet()
    }

    private companion object {
        val DECLARED = IssuerKeyAudit.ALL + SystemAuthorizationFlow.CODE_ISSUED + SystemMint.GRANT_ISSUED
        val ROW = Regex("^\\|\\s*`(auth\\.oauth_[a-z_]+\\.[a-z_]+)`", RegexOption.MULTILINE)
    }
}
