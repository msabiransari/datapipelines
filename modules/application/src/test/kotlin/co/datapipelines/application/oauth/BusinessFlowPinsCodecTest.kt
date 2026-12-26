package co.datapipelines.application.oauth

import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.RegistrySide
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** The stored pins of a Business flow survive the round trip whole and refuse anything they do not know. */
class BusinessFlowPinsCodecTest {
    private val id = { UUID.randomUUID() }

    private val authority = BusinessAuthorityPins(id(), 1, id(), 2, 3, id(), 4, id(), 5, 6, 7, id(), 8)

    private val person =
        BusinessFlowPins(
            entry = EntryPins(RegistrySide.BUSINESS, id(), 1, id(), 2, id(), 3, id(), 4, id(), 5),
            linkRevision = 6,
            authority = authority,
            eligibleUntil = Instant.parse("2026-12-26T10:00:00Z"),
        )

    @Test
    fun `every kind of pin reads back exactly as written`() {
        val service =
            BusinessFlowPins(
                authority = authority.copy(membershipId = null, membershipRevision = null),
                serviceMappingRevision = 3,
                clientKeyRevision = 4,
            )
        listOf(person, service, BusinessFlowPins()).forEach { BusinessFlowPinsCodec.decode(BusinessFlowPinsCodec.encode(it)) shouldBe it }
        BusinessFlowPinsCodec.encode(service) shouldNotContain "membership"
    }

    @Test
    fun `another version, an unknown field and a missing or mistyped pin are all refused`() {
        val json = BusinessFlowPinsCodec.encode(person)
        listOf(
            json.replace("\"v\":1", "\"v\":2"),
            json.replaceFirst("{", "{\"note\":1,"),
            json.replace("\"role_generation\":6,", ""),
            json.replace("\"link_revision\":6", "\"link_revision\":\"6\""),
            "[]",
        ).forEach {
            (it == json) shouldBe false
            shouldThrow<IllegalArgumentException> { BusinessFlowPinsCodec.decode(it) }
        }
    }
}
