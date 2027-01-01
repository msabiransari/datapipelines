package co.datapipelines.web.ui.pages

import co.datapipelines.application.lens.LensedView
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.SampleResult
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class SavedPagesAccessTest {
    @Test
    fun `a hold after render discards the buffered document and preserves the earlier address denial`(
        @TempDir directory: Path,
    ) {
        val workspace = UUID.randomUUID()
        val page = DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID())
        val selector = SampleSelection(1, "a".repeat(64))
        val installation = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        Files.createFile(directory.resolve("writer.lock"))
        val history = DirectoryWitness(directory, installation)
        history.provision(1L, "admission".toByteArray())
        val peer = WorkspaceAuthority(history)
        val continuity = WorkspaceContinuity(installation.installation, peer::observe, { emptyMap() })
        val approved = continuity.pin(workspace)
        val queries = mockk<SavedPages>()
        val projection = PrivateDisclosure(queries, continuity)
        val bytes = mockk<SampleResult.Document>()
        every { queries.audience(workspace, page.id, 1) } returns ReadLens.Everything
        every { queries.sample(page, selector, 1L) } returns bytes
        every { queries.verifyDisclosure(page, selector, 1L) } returns Unit
        every { queries.checkTime(1L) } returns Unit
        projection.sample(page, selector, 1L) shouldBe bytes
        every { queries.verifyDisclosure(page, selector, 1L) } answers {
            peer.close(peer.observe(approved.scope))
        }
        shouldThrow<SampleRefusal> { projection.sample(page, selector, 1L) }.status shouldBe 409
        val closed = history.read().head
        every { queries.audience(workspace, null, null) } returns ReadLens.Everything
        val refusal = shouldThrow<DatapipelinesException> { projection.choices(workspace, null) }
        refusal.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        every { queries.audience(workspace, page.id, 1) } throws SampleRefusal(404)
        shouldThrow<SampleRefusal> { projection.sample(page, selector, 1L) }.status shouldBe 404
        history.read().head shouldBe closed
        verify(exactly = 2) { queries.sample(any(), any(), any()) }
        verify(exactly = 1) { queries.checkTime(any()) }
        verify(exactly = 0) { queries.choices(any(), any()) }
    }

    @Test
    fun `only an authoring deployment includes drafts in unrestricted choices`() {
        val workspace = UUID.randomUUID()
        val access = mockk<PrivatePageAccess>()
        every { access.view(workspace) } returns LensedView(ReadLens.NOTHING, ReadLens.NOTHING, pages = ReadLens.Everything)
        for (authoring in listOf(false, true)) {
            val sql = mockk<NamedParameterJdbcTemplate>()
            val statement = io.mockk.slot<String>()
            every {
                sql.query(capture(statement), any<Map<String, Any>>(), any<org.springframework.jdbc.core.RowMapper<SavedChoice>>())
            } returns emptyList()
            val reader = SavedPages(sql, access, mockk(), mockk(), mockk(), mockk(), authoring)
            reader.choices(workspace, null)
            val expected = if (authoring) "v.status <> 'DISCARDED'" else "v.status = 'RELEASED'"
            statement.captured.contains(expected) shouldBe true
        }
    }

    @Test
    fun `only a collection reveals an unavailable inventory and denied reads issue no metadata queries`() {
        val access = mockk<PrivatePageAccess>()
        val sql = mockk<NamedParameterJdbcTemplate>()
        val reader = SavedPages(sql, access, mockk(), mockk(), mockk(), mockk(), authoring = true)
        val workspace = UUID.randomUUID()
        val page = DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID())
        val pinned = SampleSelection(1, "a".repeat(64))
        every { access.view(workspace) } returns LensedView(ReadLens.NOTHING, ReadLens.NOTHING, pages = null)
        shouldThrow<SampleRefusal> { reader.choices(workspace, null) }.status shouldBe 503
        shouldThrow<SampleRefusal> { reader.choices(workspace, page.id) }.status shouldBe 404
        shouldThrow<SampleRefusal> { reader.sample(page, pinned, System.nanoTime()) }.status shouldBe 404
        shouldThrow<SampleRefusal> { reader.verifyDisclosure(page, pinned, System.nanoTime()) }.status shouldBe 404
        every { access.view(workspace) } returns LensedView(ReadLens.NOTHING, ReadLens.NOTHING, pages = ReadLens.NOTHING)
        reader.choices(workspace, null) shouldBe emptyList<SavedChoice>()
        verify { sql wasNot Called }
    }
}
