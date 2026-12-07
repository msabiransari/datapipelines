package co.datapipelines.templates

import co.datapipelines.pipeline.TemplateRef
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1135 r3 F2 — the bind-only rule over a selector's whole pinned closure, through the production
 * [TemplateDryRendererImpl.interpolatedParametersInClosure]: a library macro that tests `end_user_id` in a conditional,
 * or interpolates it, is found — one and two imports deep, whether or not a sample would reach that branch — and a
 * library that only BINDS it is clean. The root-only scan, the reviewed tip's rule, misses every library case.
 */
class ClosureInterpolationScanTest {
    private val guarded = setOf("end_user_id")

    private fun scan(vararg versions: TemplateVersion): List<String> {
        val registry = InMemoryTemplateRegistry(versions.toList())
        val engines = mockk<WorkspaceTemplateEngines> { every { registryFor(any()) } returns registry }
        return TemplateDryRendererImpl(engines).interpolatedParametersInClosure(UUID.randomUUID(), TemplateRef(PICKER, 1), guarded, guarded)
    }

    private fun picker(imports: List<TemplateImport>) =
        TemplateFixtures.version(PICKER, body = "SELECT id AS value FROM kids WHERE <@w.where/> ORDER BY 1", imports = imports)

    private fun library(
        id: String,
        body: String,
        imports: List<TemplateImport> = emptyList(),
    ) = TemplateFixtures.version(id, body = body, isLibrary = true, imports = imports)

    private val where = TemplateImport(LIBRARY, 1, "w")

    @Test
    fun `a library's conditional on end_user_id is found - in a branch no sample reaches`() {
        val conditional = library(LIBRARY, "<#macro where><#if region?? && end_user_id??>parent = :end_user_id<#else>1 = 1</#if></#macro>")
        scan(picker(listOf(where)), conditional) shouldBe listOf("end_user_id")
        // The reviewed tip's root-only scan: the picker's own body carries no use.
        InterpolatedParameterScanner.scan(picker(listOf(where)).body, guarded, guarded) shouldBe emptyList()
    }

    @Test
    fun `a library's interpolation of end_user_id is found, separately from the conditional`() {
        val interpolates = library(LIBRARY, "<#macro where>parent = '\${end_user_id}'</#macro>")
        scan(picker(listOf(where)), interpolates) shouldBe listOf("end_user_id")
    }

    @Test
    fun `two imports deep - the use in the innermost library is found`() {
        val inner = library("acme/lib/inner.sql", "<#macro guard><#if end_user_id??>AND 1 = 1</#if></#macro>")
        val middle = library(LIBRARY, "<#macro where>1 = 1 <@i.guard/></#macro>", listOf(TemplateImport("acme/lib/inner.sql", 1, "i")))
        scan(picker(listOf(where)), middle, inner) shouldBe listOf("end_user_id")
    }

    @Test
    fun `a library that only binds the name is clean - the legal indirect reader`() {
        val binds = library(LIBRARY, "<#macro where>parent = :end_user_id</#macro>")
        scan(picker(listOf(where)), binds) shouldBe emptyList()
    }

    private companion object {
        const val PICKER = "acme/picker.sql"
        const val LIBRARY = "acme/lib/where.sql"
    }
}
