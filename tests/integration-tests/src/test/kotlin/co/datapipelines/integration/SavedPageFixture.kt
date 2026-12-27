package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.PageReleaseService
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.SelectionDecision
import org.springframework.context.ApplicationContext
import java.util.UUID
import javax.sql.DataSource

/** One materialized object per grant. A missing route variable cannot stand in for a successful read. */
internal class SavedPageFixture(
    private val dataSource: DataSource,
    private val writer: DesignWriter,
    private val compilation: DesignCompilation,
    private val compatibility: DesignCompatibility,
) {
    constructor(context: ApplicationContext) : this(
        context.getBean("dataSource", DataSource::class.java),
        context.getBean(DesignWriter::class.java),
        context.getBean(DesignCompilation::class.java),
        context.getBean(DesignCompatibility::class.java),
    )

    fun seed(
        workspace: String,
        actor: String,
    ): SavedRoutes {
        val address = DesignAddress(UUID.fromString(workspace), DesignKind.PAGE, UUID.randomUUID())
        return SavedRoutes(address, release(address, UUID.fromString(actor)))
    }

    fun draft(
        workspace: UUID,
        actor: UUID,
        released: SavedRoutes? = null,
    ): SavedRoutes {
        val address = released?.address ?: DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID())
        val version = if (released == null) 1 else 2
        val slug = "walk-${address.id}"
        val source = PagesAuthorityFixtures.staticPage("/$slug").toString(Charsets.UTF_8).replace("About", slug)
        val body = if (released == null) source else source.replace("Welcome", "Updated")
        val commands = DesignCommands(writer, compilation, compatibility, true, ProtectedSelectionPort { SelectionDecision.Allowed })
        commands.save(DesignEdit(address, actor, null), body.toByteArray(Charsets.UTF_8))
        val digest =
            dataSource.connection.use {
                requireNotNull(PostgresDesignRepository(it, compatibility, false).find(address, version)).digest
            }
        return SavedRoutes(address, digest, version)
    }

    /** P2 release is a fixture boundary. Everything from the HTTP read on uses the stock beans. */
    private fun release(
        address: DesignAddress,
        actor: UUID,
    ): String {
        val commands = DesignCommands(writer, compilation, compatibility, true, ProtectedSelectionPort { SelectionDecision.Allowed })
        val slug = "walk-${address.id}"
        val canonical = PagesAuthorityFixtures.staticPage("/$slug").toString(Charsets.UTF_8)
        val distinct = canonical.replace("About", slug).toByteArray(Charsets.UTF_8)
        val first = commands.save(DesignEdit(address, actor, null), distinct)
        val digest =
            dataSource.connection.use {
                requireNotNull(PostgresDesignRepository(it, compatibility, false).find(address, 1)).digest
            }
        PageReleaseService(commands).release(address.workspaceId, address.id, ExpectedDesign(1, digest, first.revision), actor)
        return digest
    }
}

internal data class SavedRoutes(
    val address: DesignAddress,
    val digest: String,
    val version: Int = 1,
) {
    val name = "walk-${address.id}"
    val root = "/pages-admin/${address.workspaceId}/pages"
    val detail = "$root/${address.id}"
    val query = "?version=$version&hash=$digest"
    val sample = "$detail/sample$query"
    val tree = "/api/system/v1/workspaces/${address.workspaceId}/pages/tree"

    fun absent(): SavedRoutes = copy(address = address.copy(id = UUID.randomUUID()))

    fun path(pattern: String): String? =
        when (pattern) {
            "/pages-admin/{workspaceId}/pages" -> root
            "/pages-admin/{workspaceId}/pages/{id}" -> detail
            "/pages-admin/{workspaceId}/pages/{id}/sample" -> sample
            "/api/system/v1/workspaces/{workspaceId}/pages/tree" -> tree
            "/api/system/v1/workspaces/{workspaceId}/pages/tree/search" -> "$tree/search?q=$name"
            else -> null
        }
}
