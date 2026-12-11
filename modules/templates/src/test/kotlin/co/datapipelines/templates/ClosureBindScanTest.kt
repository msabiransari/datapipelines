package co.datapipelines.templates

import co.datapipelines.pipeline.TemplateRef
import io.kotest.matchers.collections.shouldContainExactly
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1245 — the binds of a whole pinned import closure, through the [TemplateDryRendererImpl] door the save and the import
 * gate use. The two facts a reader of one body alone cannot see — a macro's `:name` and a library's library — and the
 * three the walk must not get wrong: an exact pin, a workspace's own registry, and one read per version.
 */
class ClosureBindScanTest {
    private val workspaceId = UUID.randomUUID()

    @Test
    fun `binds are read through transitive imports, each version read once across every root`() {
        val reads = mutableListOf<String>()
        val shared = library("test/shared.sql", body = "<#macro s>:org_region</#macro>")
        val middle = library("test/middle.sql", imports = listOf(shared), body = "<#macro m><@s.s/> :org_tier</#macro>")
        val first = root("test/first.sql", listOf(middle, shared), "SELECT <@m.m/> AS a")
        val second = root("test/second.sql", listOf(shared), "SELECT :own AS b")

        scan(listOf(first, second), listOf(shared, middle, first, second), reads) shouldContainExactly
            listOf("own", "org_tier", "org_region")
        reads.sorted() shouldContainExactly listOf("test/first.sql@1", "test/middle.sql@1", "test/second.sql@1", "test/shared.sql@1")
    }

    @Test
    fun `the PINNED version is the one read`() {
        val v1 = library("test/lib.sql", body = "<#macro s>1</#macro>")
        val v2 = v1.copy(version = 2, body = "<#macro s>:org_region</#macro>")

        fun binds(pin: TemplateVersion) =
            root("test/q.sql", listOf(pin), "SELECT <@s.s/> AS a").let { scan(listOf(it), listOf(v1, v2, it)) }

        binds(v1) shouldContainExactly emptyList()
        binds(v2) shouldContainExactly listOf("org_region")
    }

    @Test
    fun `a cycle ends, and a pin that resolves to nothing contributes nothing`() {
        val a = library("test/a.sql", body = "<#macro x>:org_region</#macro>", pins = listOf("test/b.sql"))
        val b = library("test/b.sql", body = "<#macro x>:org_tier</#macro>", pins = listOf("test/a.sql", "test/absent.sql"))
        val q = root("test/q.sql", listOf(a), "SELECT 1")

        scan(listOf(q), listOf(a, b, q)) shouldContainExactly listOf("org_region", "org_tier")
    }

    @Test
    fun `an import that is not a library is not read - the resolver refuses it`() {
        val notLibrary = library("test/lib.sql", body = "SELECT :org_region").copy(isLibrary = false)
        val q = root("test/q.sql", listOf(notLibrary), "SELECT 1")

        scan(listOf(q), listOf(notLibrary, q)) shouldContainExactly emptyList()
    }

    @Test
    fun `two workspaces holding the same id and version read their own body`() {
        val q = root("test/q.sql", emptyList(), "SELECT 1").copy(imports = listOf(TemplateImport("test/lib.sql", 1, "s")))
        val here = InMemoryTemplateRegistry(listOf(q, library("test/lib.sql", body = "<#macro s>:org_region</#macro>")))
        val there = InMemoryTemplateRegistry(listOf(q, library("test/lib.sql", body = "<#macro s>1</#macro>")))
        val other = UUID.randomUUID()
        val renderer =
            TemplateDryRendererImpl(
                mockk {
                    every { registryFor(workspaceId) } returns here
                    every { registryFor(other) } returns there
                },
            )

        renderer.boundParametersInClosure(workspaceId, listOf(TemplateRef("test/q.sql", 1))) shouldContainExactly listOf("org_region")
        renderer.boundParametersInClosure(other, listOf(TemplateRef("test/q.sql", 1))) shouldContainExactly emptyList()
    }

    private fun scan(
        roots: List<TemplateVersion>,
        stored: List<TemplateVersion>,
        reads: MutableList<String> = mutableListOf(),
    ): List<String> {
        val inner = InMemoryTemplateRegistry(stored)
        val counting =
            object : TemplateRegistry by inner {
                override fun lookup(
                    id: String,
                    version: Int,
                ) = inner.lookup(id, version).also { reads += "$id@$version" }
            }
        val renderer = TemplateDryRendererImpl(mockk { every { registryFor(workspaceId) } returns counting })
        return renderer.boundParametersInClosure(workspaceId, roots.map { TemplateRef(it.id, it.version) })
    }

    private fun root(
        id: String,
        imports: List<TemplateVersion>,
        body: String,
    ) = TemplateFixtures.version(id, imports = imports.map { TemplateImport(it.id, it.version, alias(it.id)) }, body = body)

    private fun library(
        id: String,
        imports: List<TemplateVersion> = emptyList(),
        body: String,
        pins: List<String> = emptyList(),
    ) = TemplateFixtures.version(
        id,
        isLibrary = true,
        imports = imports.map { TemplateImport(it.id, it.version, alias(it.id)) } + pins.map { TemplateImport(it, 1, alias(it)) },
        body = body,
    )

    /** `test/shared.sql` → `s`: the alias the bodies above call their macros through. */
    private fun alias(id: String): String = id.substringAfter('/').take(1)
}
