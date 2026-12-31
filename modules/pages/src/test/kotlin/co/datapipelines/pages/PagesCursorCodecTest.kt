package co.datapipelines.pages

import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID

/** Unit verification for [PagesCursorCodec] binding, tampering, and canonical UUID checks (#1354). */
class PagesCursorCodecTest {
    private val workspaceId = UUID.fromString("13540000-0000-4000-8000-000000000101")
    private val actorId = UUID.fromString("13540000-0000-4000-8000-000000000102")
    private val afterId = UUID.fromString("13540000-0000-4000-8000-000000000103")

    private val binding =
        PagesCursorCodec.Binding(
            workspaceId = workspaceId,
            actorId = actorId,
            scope = "designs:page",
            filterFingerprint = "limit=20",
            revisionFingerprint = "id1:1,id2:2",
            visibilityFingerprint = "all:true",
        )

    @Test
    fun `cursor round-trips cleanly when every binding dimension matches`() {
        val encoded = PagesCursorCodec.encode(binding, afterId)
        PagesCursorCodec.decode(encoded, binding) shouldBe afterId
    }

    @Test
    fun `cursor refuses workspace, actor, scope, filter, revision, and visibility drift`() {
        val encoded = PagesCursorCodec.encode(binding, afterId)
        val drifted =
            listOf(
                binding.copy(workspaceId = UUID.randomUUID()),
                binding.copy(actorId = UUID.randomUUID()),
                binding.copy(scope = "designs:shape"),
                binding.copy(filterFingerprint = "limit=10"),
                binding.copy(revisionFingerprint = "id1:2,id2:2"),
                binding.copy(visibilityFingerprint = "lens:A"),
            )
        drifted.forEach { wrong ->
            shouldThrow<DatapipelinesException> { PagesCursorCodec.decode(encoded, wrong) }.code shouldBe
                PagesErrorCodes.PAGE_INVALID_REQUEST
        }
    }

    @Test
    fun `cursor refuses malformed base64 and non-canonical or invalid payloads`() {
        shouldThrow<DatapipelinesException> { PagesCursorCodec.decode("!!!not-base64!!!", binding) }.code shouldBe
            PagesErrorCodes.PAGE_INVALID_REQUEST
        val nonCanonical = Base64.getUrlEncoder().withoutPadding().encodeToString("not-witness-doc".toByteArray())
        shouldThrow<DatapipelinesException> { PagesCursorCodec.decode(nonCanonical, binding) }.code shouldBe
            PagesErrorCodes.PAGE_INVALID_REQUEST
    }
}
