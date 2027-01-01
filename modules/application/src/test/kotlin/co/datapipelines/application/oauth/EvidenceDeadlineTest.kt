package co.datapipelines.application.oauth

import co.datapipelines.authorization.VerifiedUpstreamIdentity
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant

class EvidenceDeadlineTest {
    private val now = Instant.parse("2026-12-26T10:00:00Z")
    private val late = now.plusSeconds(3600)

    @Test
    fun `each source ends the evidence when it is the earliest, and at that instant it is over`() {
        val end = now.plusSeconds(60)
        val sources =
            mapOf(
                "authentication" to EvidenceDeadline(identity(end.minusSeconds(300), late), late, late),
                "token" to EvidenceDeadline(identity(now, end), late, late),
                "attempt or intent" to EvidenceDeadline(identity(now, late), end, late),
                "a second end" to EvidenceDeadline(identity(now, late), late, end),
                "an end beside none" to EvidenceDeadline(identity(now, late), null, end),
            )
        sources.forEach { (source, deadline) ->
            withClue(source) {
                deadline.end shouldBe end
                deadline.usableAt(end.minusNanos(1)) shouldBe true
                deadline.usableAt(end) shouldBe false
                deadline.usableAt(end.plusNanos(1)) shouldBe false
            }
        }
    }

    @Test
    fun `without another end it is the authentication's own five minutes`() {
        EvidenceDeadline(identity(now, late)).end shouldBe now.plusSeconds(300)
    }

    private fun identity(
        authenticated: Instant,
        tokenEnds: Instant,
    ) = VerifiedUpstreamIdentity(
        issuer = "https://id.example.test",
        subject = "subject",
        authenticatedAt = authenticated,
        verifiedEmail = null,
        assertionExpiresAt = tokenEnds,
    )
}
