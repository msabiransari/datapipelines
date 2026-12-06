package co.datapipelines.templates

import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1135 D3 — the executable-bind verdict: direct, indirect (an imported macro), conditional, quoted or commented only,
 * named by an expression, and unresolved; read by the production [TemplateDryRendererImpl] over its registry.
 */
class ExecutableBindAnalysisTest {
    private val name = "end_user_id"

    private fun reading(
        registry: InMemoryTemplateRegistry,
        id: String = "acme/picker.sql",
    ): BindReading {
        val engines = mockk<WorkspaceTemplateEngines> { every { registryFor(any()) } returns registry }
        return TemplateDryRendererImpl(engines).bindReading(UUID.randomUUID(), TemplateRef(id, 1), name)
    }

    private fun picker(
        body: String,
        imports: List<TemplateImport> = emptyList(),
        dialect: Dialect = Dialect.POSTGRES,
    ) = TemplateFixtures.version("acme/picker.sql", body = body, imports = imports, dialect = dialect)

    private fun library(
        id: String,
        body: String,
        imports: List<TemplateImport> = emptyList(),
    ) = TemplateFixtures.version(id, body = body, isLibrary = true, imports = imports)

    @Test
    fun `direct - a bind in the body's text is a reader, another bind alone is not`() {
        reading(InMemoryTemplateRegistry(listOf(picker("SELECT id AS value FROM kids WHERE parent = :end_user_id ORDER BY 1")))) shouldBe
            BindReading.BINDS
        reading(InMemoryTemplateRegistry(listOf(picker("SELECT id AS value FROM kids WHERE parent = :end_user ORDER BY 1")))) shouldBe
            BindReading.DOES_NOT_BIND
        reading(InMemoryTemplateRegistry(listOf(picker("SELECT 1 WHERE x = :end_user_id_2 ORDER BY 1")))) shouldBe
            BindReading.DOES_NOT_BIND
    }

    @Test
    fun `indirect - a bind inside an imported library's macro, two imports deep, is a reader`() {
        val deep = library("acme/lib/deep.sql", "<#macro mine>parent = :end_user_id</#macro>")
        val middle =
            library(
                "acme/lib/middle.sql",
                "<#macro where><@d.mine/></#macro>",
                imports = listOf(TemplateImport("acme/lib/deep.sql", 1, "d")),
            )
        val root =
            picker("SELECT id AS value FROM kids WHERE <@m.where/> ORDER BY 1", listOf(TemplateImport("acme/lib/middle.sql", 1, "m")))
        reading(InMemoryTemplateRegistry(listOf(root, middle, deep))) shouldBe BindReading.BINDS
    }

    @Test
    fun `conditional - a bind in any branch is a reader, the else branch included`() {
        val bodies =
            listOf(
                "SELECT 1 AS value <#if region??>WHERE parent = :end_user_id</#if> ORDER BY 1",
                "SELECT 1 AS value <#if region??>WHERE r = :region<#else>WHERE parent = :end_user_id</#if> ORDER BY 1",
                "SELECT 1 AS value <#list [1, 2] as x>OR parent = :end_user_id</#list> ORDER BY 1",
            )
        bodies.forEach { body -> withClue(body) { reading(InMemoryTemplateRegistry(listOf(picker(body)))) shouldBe BindReading.BINDS } }
    }

    @Test
    fun `quoted or commented only - never a reader`() {
        val bodies =
            listOf(
                "SELECT ':end_user_id' AS value ORDER BY 1",
                "SELECT \"x:end_user_id\" AS value ORDER BY 1",
                "SELECT 1 AS value -- parent = :end_user_id\nORDER BY 1",
                "SELECT 1 AS value /* parent = :end_user_id */ ORDER BY 1",
                "SELECT 1 AS value <#-- parent = :end_user_id --> ORDER BY 1",
                "SELECT \$\$ :end_user_id \$\$ AS value ORDER BY 1",
                "SELECT x::end_user_id AS value ORDER BY 1",
            )
        bodies.forEach { body ->
            withClue(body) { reading(InMemoryTemplateRegistry(listOf(picker(body)))) shouldBe BindReading.DOES_NOT_BIND }
        }
    }

    @Test
    fun `unresolved - a missing pin, a missing import, a non-library import or a cycle is undecided`() {
        reading(InMemoryTemplateRegistry(emptyList())) shouldBe BindReading.UNDECIDED
        val missingImport = picker("SELECT 1 AS value ORDER BY 1", listOf(TemplateImport("acme/lib/gone.sql", 1, "g")))
        reading(InMemoryTemplateRegistry(listOf(missingImport))) shouldBe BindReading.UNDECIDED
        val notLibrary = TemplateFixtures.version("acme/lib/plain.sql", body = "SELECT 2")
        val importsPlain = picker("SELECT 1 AS value ORDER BY 1", listOf(TemplateImport("acme/lib/plain.sql", 1, "p")))
        reading(InMemoryTemplateRegistry(listOf(importsPlain, notLibrary))) shouldBe BindReading.UNDECIDED
        val a = library("acme/lib/a.sql", "<#macro x>1</#macro>", listOf(TemplateImport("acme/lib/b.sql", 1, "b")))
        val b = library("acme/lib/b.sql", "<#macro y>2</#macro>", listOf(TemplateImport("acme/lib/a.sql", 1, "a")))
        val cyclic = picker("SELECT 1 AS value ORDER BY 1", listOf(TemplateImport("acme/lib/a.sql", 1, "a")))
        reading(InMemoryTemplateRegistry(listOf(cyclic, a, b))) shouldBe BindReading.UNDECIDED
    }

    @Test
    fun `a known reader stays a reader beside an unresolved import`() {
        val root = picker("SELECT 1 AS value WHERE p = :end_user_id ORDER BY 1", listOf(TemplateImport("acme/lib/gone.sql", 1, "g")))
        reading(InMemoryTemplateRegistry(listOf(root))) shouldBe BindReading.BINDS
    }

    @Test
    fun `an expression that names the key, or a body that ends inside a quote, is undecided`() {
        val bodies =
            listOf(
                "SELECT 1 AS value <#if end_user_id??>WHERE 1 = 1</#if> ORDER BY 1",
                "SELECT 1 AS value WHERE p = \${\":end_user_id\"} ORDER BY 1",
                "SELECT 'unterminated AS value ORDER BY 1",
            )
        bodies.forEach { body -> withClue(body) { reading(InMemoryTemplateRegistry(listOf(picker(body)))) shouldBe BindReading.UNDECIDED } }
    }

    @Test
    fun `a template that is not SQL is undecided`() {
        val html = TemplateFixtures.version("acme/picker.sql", body = "<p>:end_user_id</p>", type = TemplateType.HTML, dialect = null)
        reading(InMemoryTemplateRegistry(listOf(html))) shouldBe BindReading.UNDECIDED
    }

    @Test
    fun `the dialect decides - MySQL hash comments, SQL Server brackets, Oracle q-quotes, Postgres nested comments`() {
        mapOf(
            Dialect.MYSQL to "SELECT 1 AS value # :end_user_id\nORDER BY 1",
            Dialect.MSSQL to "SELECT 1 AS [x:end_user_id] ORDER BY 1",
            Dialect.ORACLE to "SELECT q'[ :end_user_id ]' AS value FROM dual ORDER BY 1",
            Dialect.POSTGRES to "SELECT 1 AS value /* a /* :end_user_id */ still a comment */ ORDER BY 1",
        ).forEach { (dialect, body) ->
            withClue("$dialect $body") {
                reading(InMemoryTemplateRegistry(listOf(picker(body, dialect = dialect)))) shouldBe BindReading.DOES_NOT_BIND
            }
        }
        // The same hash text is a bind where '#' starts no comment.
        reading(InMemoryTemplateRegistry(listOf(picker("SELECT 1 AS value #\nWHERE p = :end_user_id ORDER BY 1")))) shouldBe
            BindReading.BINDS
    }
}
