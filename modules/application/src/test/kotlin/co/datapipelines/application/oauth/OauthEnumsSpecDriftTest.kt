package co.datapipelines.application.oauth

import co.datapipelines.application.TestRepoFiles
import co.datapipelines.auth.oauth.BusinessGrantType
import co.datapipelines.auth.oauth.CeremonyCloseCause
import co.datapipelines.auth.oauth.IssuerKeyAction
import co.datapipelines.auth.oauth.IssuerKeyCommandState
import co.datapipelines.auth.oauth.IssuerKeyProgress
import co.datapipelines.auth.oauth.IssuerKeyRetirement
import co.datapipelines.auth.oauth.IssuerKeyState
import co.datapipelines.auth.oauth.OauthCodeState
import co.datapipelines.auth.oauth.OauthPurpose
import co.datapipelines.auth.oauth.OauthTargetKind
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.auth.oauth.SystemGrantType
import co.datapipelines.persistence.ScheduledJob
import io.kotest.assertions.withClue
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** `docs/enums.md` names every stored OAuth code and every scheduled job as the code spells it (#1239). */
class OauthEnumsSpecDriftTest {
    @Test
    fun `the OAuth codes are the documented ones, in order`() {
        val documented =
            table("## 65.", "| Enum |").associate { cells ->
                CODE
                    .find(cells[0])
                    ?.groupValues
                    ?.get(1)
                    .orEmpty() to CODE.findAll(cells[1]).map { it.groupValues[1] }.toList()
            }
        documented shouldContainExactly
            mapOf(
                "OauthTrigger" to OauthTrigger.entries.map { it.wire },
                "OauthTargetKind" to OauthTargetKind.entries.map { it.wire },
                "SystemGrantType" to SystemGrantType.entries.map { it.wire },
                "BusinessGrantType" to BusinessGrantType.entries.map { it.wire },
                "IssuerKeyState" to IssuerKeyState.entries.map { it.name },
                "IssuerKeyRetirement" to IssuerKeyRetirement.entries.map { it.wire },
                "IssuerKeyAction" to IssuerKeyAction.entries.map { it.wire },
                "IssuerKeyCommandState" to IssuerKeyCommandState.entries.map { it.name },
                "IssuerKeyProgress" to IssuerKeyProgress.entries.map { it.name },
                "OauthPurpose" to OauthPurpose.entries.map { it.wire },
                "OauthCodeState" to OauthCodeState.entries.map { it.name },
                "CeremonyCloseCause" to CeremonyCloseCause.entries.map { it.wire },
            )
    }

    @Test
    fun `the scheduled jobs are the documented ones, here and at the meter`() {
        val tags = ScheduledJob.entries.map { it.tag }
        table("## 66.", "| Value |").map { CODE.find(it[0])?.groupValues?.get(1) } shouldBe tags
        val meter =
            TestRepoFiles
                .read(
                    "docs/observability.md",
                ).lineSequence()
                .single { it.startsWith("| `${ScheduledJob.FAILED_TICK_METER}` |") }
        withClue("docs/observability.md 4.1") {
            CODE.findAll(meter.split(" | ")[2]).map { it.groupValues[1] }.toList() shouldBe listOf(ScheduledJob.JOB_TAG) + tags
        }
    }

    /** The cells of the first table under [section] whose header starts with [header]. */
    private fun table(
        section: String,
        header: String,
    ): List<List<String>> {
        val text = TestRepoFiles.read("docs/enums.md")
        val start = text.indexOf("\n$section")
        check(start >= 0) { "'$section' is not in docs/enums.md" }
        return text
            .substring(start)
            .lineSequence()
            .dropWhile { !it.startsWith(header) }
            .takeWhile { it.startsWith("|") }
            .drop(HEADER_LINES)
            .map { row ->
                row
                    .trim()
                    .trim('|')
                    .split(" | ")
                    .map(String::trim)
            }.toList()
    }

    private companion object {
        const val HEADER_LINES = 2
        val CODE = Regex("`([A-Za-z_]+)`")
    }
}
