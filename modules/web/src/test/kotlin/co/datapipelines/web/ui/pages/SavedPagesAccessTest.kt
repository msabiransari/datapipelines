package co.datapipelines.web.ui.pages

import co.datapipelines.application.lens.LensedView
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pipeline.ReadLens
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

class SavedPagesAccessTest {
    @Test
    fun `only a collection reveals an unavailable inventory and denied reads issue no metadata queries`() {
        val access = mockk<PrivatePageAccess>()
        val sql = mockk<NamedParameterJdbcTemplate>()
        val reader = SavedPages(sql, access, mockk(), mockk(), mockk(), mockk())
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
