package co.datapipelines.web.config

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignPinLookup
import co.datapipelines.application.pages.EditorShapeMappingService
import co.datapipelines.application.pages.EditorialRecordService
import co.datapipelines.application.pages.PagesDatasourceGrantFence
import co.datapipelines.application.pages.PagesWorkspaceLifecycleFence
import co.datapipelines.application.pages.PagesWriterInventory
import co.datapipelines.application.pages.SelectionService
import co.datapipelines.application.pages.SiteContentStoreService
import co.datapipelines.auth.WorkspaceLifecycleFence
import co.datapipelines.datasources.DatasourceGrantFence
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.RecordService
import co.datapipelines.pipeline.PipelinePageReferences
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

/**
 * Verifies live Spring mutation-adapter inventory assembly in [PagesAdmissionConfiguration.pagesWriterInventory]
 * (I:257, 1349-r5 R4-4(d), 1351-r2.8): bound strictly to actual installed adapter beans, refusing enrolled
 * startup when `EditorialRecordService` (or another required adapter) is absent or reports protocol version 2,
 * while leaving never-enrolled stock startup clean.
 */
class PagesWriterInventoryStartupTest {
    private val config = PagesAdmissionConfiguration()
    private val fleet: PagesCapabilities =
        PagesCapabilities.verifyBuild(
            requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() },
        )

    private fun <T : Any> providerOf(value: T?): ObjectProvider<T> =
        mockk<ObjectProvider<T>> {
            every { ifAvailable } returns value
        }

    private fun startup(enrolled: Boolean): PagesStartup {
        val props =
            if (enrolled) {
                mapOf(PagesStartup.MODE to "enrolled")
            } else {
                emptyMap()
            }
        val env = StandardEnvironment().apply { propertySources.addFirst(MapPropertySource("test", props)) }
        return PagesStartup(env)
    }

    private fun mockLifecycle(): WorkspaceLifecycleFence =
        mockk<PagesWorkspaceLifecycleFence> {
            every { adapterId } returns PagesWriterInventory.WORKSPACE_LIFECYCLE
            every { protocolVersion } returns 1
        }

    private fun mockGrants(): DatasourceGrantFence =
        mockk<PagesDatasourceGrantFence> {
            every { adapterId } returns PagesWriterInventory.DATASOURCE_GRANTS
            every { protocolVersion } returns 1
        }

    private fun mockPipelinePins(): PipelinePageReferences =
        mockk<DesignPinLookup> {
            every { adapterId } returns PagesWriterInventory.PIPELINE_LIFECYCLE
            every { protocolVersion } returns 1
        }

    private fun mockSelection(): SelectionService =
        mockk<SelectionService> {
            every { adapterId } returns PagesWriterInventory.DESIGN_SELECTION
            every { protocolVersion } returns 1
        }

    private fun mockContentStores(): SiteContentStoreService =
        mockk<SiteContentStoreService> {
            every { adapterId } returns PagesWriterInventory.SITE_CONTENT_STORE
            every { protocolVersion } returns 1
        }

    private fun mockMapping(): EditorShapeMappingService =
        mockk<EditorShapeMappingService> {
            every { adapterId } returns PagesWriterInventory.EDITOR_SHAPE_MAPPING
            every { protocolVersion } returns 1
        }

    private fun mockEditorial(version: Int = RecordService.WRITER_PROTOCOL_VERSION): EditorialRecordService =
        mockk<EditorialRecordService> {
            every { adapterId } returns PagesWriterInventory.EDITORIAL_RECORD_WRITER
            every { protocolVersion } returns version
        }

    @Test
    fun `never-enrolled stock boot succeeds without enrolled editorial adapters`() {
        val compat = DesignCompatibility(fleet)
        val inv =
            config.pagesWriterInventory(
                startup = startup(enrolled = false),
                compatibility = compat,
                lifecycleFence = providerOf(mockLifecycle()),
                grantFence = providerOf(mockGrants()),
                pipelinePins = providerOf(mockPipelinePins()),
                selectionService = providerOf(mockSelection()),
                editorShapeMappingService = providerOf(null),
                editorialRecordService = providerOf(null),
            )
        inv.adapters.containsKey(PagesWriterInventory.EDITORIAL_RECORD_WRITER) shouldBe false
        inv.adapters.size shouldBe 4
    }

    @Test
    fun `enrolled startup fails before serving when EditorialRecordService is omitted or reports protocol version 2`() {
        val compat = DesignCompatibility(fleet, contentStores = mockContentStores())
        // Omitted EditorialRecordService bean fails enrolled startup even though bare RecordService exists.
        val missingEx =
            shouldThrow<DatapipelinesException> {
                config.pagesWriterInventory(
                    startup = startup(enrolled = true),
                    compatibility = compat,
                    lifecycleFence = providerOf(mockLifecycle()),
                    grantFence = providerOf(mockGrants()),
                    pipelinePins = providerOf(mockPipelinePins()),
                    selectionService = providerOf(mockSelection()),
                    editorShapeMappingService = providerOf(mockMapping()),
                    editorialRecordService = providerOf(null),
                )
            }
        missingEx.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING

        // Wrong protocol version (2) on installed EditorialRecordService also fails enrolled startup.
        val wrongProtoEx =
            shouldThrow<DatapipelinesException> {
                config.pagesWriterInventory(
                    startup = startup(enrolled = true),
                    compatibility = compat,
                    lifecycleFence = providerOf(mockLifecycle()),
                    grantFence = providerOf(mockGrants()),
                    pipelinePins = providerOf(mockPipelinePins()),
                    selectionService = providerOf(mockSelection()),
                    editorShapeMappingService = providerOf(mockMapping()),
                    editorialRecordService = providerOf(mockEditorial(version = 2)),
                )
            }
        wrongProtoEx.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING

        // Omitted SiteContentStoreService also fails enrolled startup.
        shouldThrow<DatapipelinesException> {
            config.pagesWriterInventory(
                startup = startup(enrolled = true),
                compatibility = DesignCompatibility(fleet, contentStores = null),
                lifecycleFence = providerOf(mockLifecycle()),
                grantFence = providerOf(mockGrants()),
                pipelinePins = providerOf(mockPipelinePins()),
                selectionService = providerOf(mockSelection()),
                editorShapeMappingService = providerOf(mockMapping()),
                editorialRecordService = providerOf(mockEditorial()),
            )
        }.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING
    }

    @Test
    fun `enrolled startup succeeds when all seven live production mutation adapters report supported protocols`() {
        val compat = DesignCompatibility(fleet, contentStores = mockContentStores())
        val inv =
            config.pagesWriterInventory(
                startup = startup(enrolled = true),
                compatibility = compat,
                lifecycleFence = providerOf(mockLifecycle()),
                grantFence = providerOf(mockGrants()),
                pipelinePins = providerOf(mockPipelinePins()),
                selectionService = providerOf(mockSelection()),
                editorShapeMappingService = providerOf(mockMapping()),
                editorialRecordService = providerOf(mockEditorial(version = 1)),
            )
        inv.adapters.keys shouldBe PagesWriterInventory.REQUIRED.keys
        inv.verifyAllRequired(fleet)
    }
}
