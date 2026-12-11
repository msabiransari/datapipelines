package co.datapipelines.templates

import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1135 D3 (r3 F1) — the executable-bind verdict read by the production [TemplateDryRendererImpl] over its registry:
 * every rendered branch independently, macro and import output composed with the caller's lexical state across fragment
 * boundaries, dynamic values kept explicit, known readers winning in either import order, and closures within
 * [LibraryResolver]'s admitted bounds (above the old 64-version cut) decided.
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

    private fun readingOf(
        body: String,
        dialect: Dialect = Dialect.POSTGRES,
        vararg libraries: TemplateVersion,
        imports: List<TemplateImport> = libraries.map { TemplateImport(it.id, it.version, alias(it.id)) },
    ): BindReading = reading(InMemoryTemplateRegistry(listOf(picker(body, imports, dialect)) + libraries))

    private fun alias(id: String) = id.substringAfterLast('/').substringBefore('.')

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
    fun `direct - a bind in the text of the body is a reader, another bind alone is not`() {
        readingOf("SELECT id AS value FROM kids WHERE parent = :end_user_id ORDER BY 1") shouldBe BindReading.BINDS
        readingOf("SELECT id AS value FROM kids WHERE parent = :end_user ORDER BY 1") shouldBe BindReading.DOES_NOT_BIND
        readingOf("SELECT 1 WHERE x = :end_user_id_2 ORDER BY 1") shouldBe BindReading.DOES_NOT_BIND
    }

    @Test
    fun `branches - a bind in any path is a reader, the comment or quote of a sibling path never hides it`() {
        val readers =
            listOf(
                "SELECT 1 AS value <#if region??>WHERE parent = :end_user_id</#if> ORDER BY 1",
                "SELECT 1 AS value <#if region??>-- no filter\n<#else>WHERE parent = :end_user_id</#if> ORDER BY 1",
                "SELECT 1 AS value <#if r??>WHERE n = 'a<#else>WHERE p = :end_user_id AND n = 'b</#if>' ORDER BY 1",
                "SELECT 1 AS value <#if r??>/* x <#else>WHERE p = :end_user_id /* y</#if> */ ORDER BY 1",
                "SELECT 1 AS value <#switch r><#case 1>-- one\n<#break><#case 2>WHERE p = :end_user_id</#switch> ORDER BY 1",
                "SELECT 1 AS value <#list [1, 2] as x>OR parent = :end_user_id</#list> ORDER BY 1",
                "SELECT 1 AS value <#attempt>-- a\n<#recover>WHERE p = :end_user_id</#attempt> ORDER BY 1",
            )
        readers.forEach { body -> withClue(body) { readingOf(body) shouldBe BindReading.BINDS } }
    }

    @Test
    fun `branches - quoted literals and comments that balance on every path are decided, not undecided`() {
        val clean =
            listOf(
                "SELECT 1 AS value <#if r??>WHERE n = 'x<#else>WHERE n = 'y</#if>' ORDER BY 1",
                "SELECT 1 AS value <#if r??>WHERE n = 'a:b'<#else>WHERE n = ''</#if> ORDER BY 1",
                "SELECT 1 AS value <#if r??>-- don't :end_user_id\n<#else>WHERE n = 'it''s :end_user_id'</#if> ORDER BY 1",
                "SELECT 1 AS value WHERE n = '<#if r??>:end_user_id<#else>x</#if>' ORDER BY 1",
            )
        clean.forEach { body -> withClue(body) { readingOf(body) shouldBe BindReading.DOES_NOT_BIND } }
    }

    @Test
    fun `a name split across a directive boundary is one name, as the rendered statement reads it`() {
        readingOf("SELECT 1 AS value WHERE p = :end_<#if r??>user_id<#else>user_id</#if> ORDER BY 1") shouldBe BindReading.BINDS
        readingOf("SELECT 1 AS value WHERE p = :end_<#if r??>user_id<#else>other</#if> ORDER BY 1") shouldBe BindReading.BINDS
        readingOf("SELECT 1 AS value WHERE p = :end_<#if r??>user<#else>x</#if> ORDER BY 1") shouldBe BindReading.DOES_NOT_BIND
    }

    @Test
    fun `indirect - the output of a called macro composes with the lexical state of the caller`() {
        val lib =
            library(
                "acme/lib/frag.sql",
                "<#macro colon>:</#macro><#macro open>'</#macro><#macro mine>parent = :end_user_id</#macro>" +
                    "<#macro unused>parent = :end_user_id</#macro>top level :end_user_id is never output",
            )
        withClue("the macro opens a bind the caller completes") {
            readingOf("SELECT 1 AS value WHERE p = <@frag.colon/>end_user_id ORDER BY 1", libraries = arrayOf(lib)) shouldBe
                BindReading.BINDS
        }
        withClue("the macro opens a quote, so the caller's text is inside it") {
            readingOf("SELECT 1 AS value WHERE p = <@frag.open/>:end_user_id' ORDER BY 1", libraries = arrayOf(lib)) shouldBe
                BindReading.DOES_NOT_BIND
        }
        withClue("the caller opens a comment around the call") {
            readingOf("SELECT 1 AS value /* <@frag.mine/> */ ORDER BY 1", libraries = arrayOf(lib)) shouldBe BindReading.DOES_NOT_BIND
        }
        withClue("an uncalled macro and a library's top-level text are never output") {
            readingOf("SELECT 1 AS value ORDER BY 1", libraries = arrayOf(lib)) shouldBe BindReading.DOES_NOT_BIND
        }
        withClue("#nested runs the call's body in the caller's frame") {
            val wrap = library("acme/lib/wrap.sql", "<#macro w>WHERE <#nested> AND 1 = 1</#macro>")
            readingOf("SELECT 1 AS value <@wrap.w>p = :end_user_id</@wrap.w> ORDER BY 1", libraries = arrayOf(wrap)) shouldBe
                BindReading.BINDS
        }
    }

    @Test
    fun `indirect - a bind inside a macro of an imported library, two imports deep, is a reader`() {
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
    fun `the in_list macro spells its slices from a literal argument - decided, and never the name of the end user`() {
        val inList =
            library(
                "acme/lib/in_list.sql",
                "<#macro in_list COLUMN BIND COUNT CHUNK=500><#local SLICES = (COUNT / CHUNK)?ceiling>(\n" +
                    "  <#list 1..SLICES as K>\${COLUMN} IN (:\${BIND}__\${K})<#if K < SLICES> OR </#if></#list>\n)</#macro>",
            )
        val selector = "SELECT r AS value FROM t WHERE <@in_list.in_list COLUMN=\"r\" BIND=\"regions\" COUNT=regions_count/> ORDER BY 1"
        readingOf(selector, libraries = arrayOf(inList)) shouldBe BindReading.DOES_NOT_BIND
        readingOf(selector.replace("ORDER BY 1", "AND p = :end_user_id ORDER BY 1"), libraries = arrayOf(inList)) shouldBe BindReading.BINDS
        val spelled = library("acme/lib/spell.sql", "<#macro bind NAME>:\${NAME}</#macro>")
        readingOf("SELECT 1 AS value WHERE p = <@spell.bind NAME=\"end_user_id\"/> ORDER BY 1", libraries = arrayOf(spelled)) shouldBe
            BindReading.BINDS
    }

    @Test
    fun `undecidable output stays undecided - a value that could spell the bind, a mention, an unresolved or recursive call`() {
        val recursive = library("acme/lib/rec.sql", "<#macro r><@r/></#macro>")
        val bodies =
            listOf(
                "SELECT 1 AS value <#if end_user_id??>WHERE 1 = 1</#if> ORDER BY 1",
                "SELECT 1 AS value WHERE p = :\${suffix} ORDER BY 1",
                "SELECT 1 AS value WHERE p = :end_\${suffix} ORDER BY 1",
                "SELECT 1 AS value <@nowhere.m/> ORDER BY 1",
                "SELECT 'unterminated AS value ORDER BY 1",
            )
        bodies.forEach { body -> withClue(body) { readingOf(body) shouldBe BindReading.UNDECIDED } }
        readingOf("SELECT 1 AS value <@rec.r/> ORDER BY 1", libraries = arrayOf(recursive)) shouldBe BindReading.UNDECIDED
        withClue("r4 F1: an unknown value can open a quote or form a bind wherever it lands - it is never structure alone") {
            readingOf("SELECT \${column} AS value FROM t ORDER BY 1") shouldBe BindReading.UNDECIDED
        }
        withClue("r4 F1: a value the walk knows is its text - a literal that spells the bind, a captured body") {
            readingOf("SELECT 1 AS value WHERE p = \${\":end_user_id\"} ORDER BY 1") shouldBe BindReading.BINDS
            readingOf("<#assign q>WHERE p = :end_user_id</#assign>SELECT 1 AS value \${q} ORDER BY 1") shouldBe BindReading.BINDS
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

    /**
     * The oracle for the operator inventory's r6 findings (`docs/dashboards.md` §5.7, PickerInventoryProcedureTest): a
     * picker template met again below itself, directly or back through a library, and Oracle text whose `q'(` or `Q'{`
     * literal never closes, are undecided here; the inventory must therefore never clear them.
     */
    @Test
    fun `inventory oracle - a picker template imported back into itself, or an unclosed Oracle q-quote, is undecided`() {
        val body = "SELECT 1 AS value ORDER BY 1"
        val self = TemplateImport("acme/picker.sql", 1, "p")
        reading(InMemoryTemplateRegistry(listOf(picker(body, listOf(self))))) shouldBe BindReading.UNDECIDED
        val loop = library("acme/lib/loop.sql", "<#macro m>1</#macro>", listOf(self))
        readingOf(body, Dialect.POSTGRES, loop) shouldBe BindReading.UNDECIDED
        listOf("SELECT q'(hello' AS value FROM dual", "SELECT Q'{hello' AS value FROM dual").forEach { oracle ->
            withClue(oracle) { readingOf(oracle, Dialect.ORACLE) shouldBe BindReading.UNDECIDED }
        }
        withClue("controls: the same picker without the re-entry, and closed Oracle text, are decided") {
            readingOf(body) shouldBe BindReading.DOES_NOT_BIND
            readingOf(body, Dialect.POSTGRES, library("acme/lib/loop.sql", "<#macro m>1</#macro>")) shouldBe BindReading.DOES_NOT_BIND
            readingOf("SELECT q'(hello)' AS value FROM dual", Dialect.ORACLE) shouldBe BindReading.DOES_NOT_BIND
        }
    }

    @Test
    fun `a known reader wins over an unresolved independent import in either order`() {
        val gone = TemplateImport("acme/lib/gone.sql", 1, "g")
        val reader = library("acme/lib/reader.sql", "<#macro w>p = :end_user_id</#macro>")
        val readerImport = TemplateImport(reader.id, 1, "rd")
        listOf(listOf(gone, readerImport), listOf(readerImport, gone)).forEach { imports ->
            withClue("imports $imports") {
                val direct = picker("SELECT 1 AS value WHERE p = :end_user_id ORDER BY 1", imports)
                reading(InMemoryTemplateRegistry(listOf(direct, reader))) shouldBe BindReading.BINDS
                val viaLibrary = picker("SELECT 1 AS value WHERE <@rd.w/> ORDER BY 1", imports)
                reading(InMemoryTemplateRegistry(listOf(viaLibrary, reader))) shouldBe BindReading.BINDS
                val clean = picker("SELECT 1 AS value ORDER BY 1", imports)
                reading(InMemoryTemplateRegistry(listOf(clean, reader))) shouldBe BindReading.UNDECIDED
            }
        }
    }

    @Test
    fun `a valid closure above the old 64-version cut is decided under the admitted bounds`() {
        val libraries = (0 until 70).map { index -> library("acme/lib/l$index.sql", "<#macro m>AND $index = $index</#macro>") }
        val imports = libraries.map { TemplateImport(it.id, 1, alias(it.id)) }
        val calls = libraries.joinToString(" ") { "<@${alias(it.id)}.m/>" }
        val clean = picker("SELECT 1 AS value WHERE 1 = 1 $calls ORDER BY 1", imports)
        reading(InMemoryTemplateRegistry(listOf(clean) + libraries)) shouldBe BindReading.DOES_NOT_BIND
        val last = library("acme/lib/l69.sql", "<#macro m>AND p = :end_user_id</#macro>")
        reading(InMemoryTemplateRegistry(listOf(clean) + libraries.dropLast(1) + last)) shouldBe BindReading.BINDS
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
        bodies.forEach { body -> withClue(body) { readingOf(body) shouldBe BindReading.DOES_NOT_BIND } }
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
            Dialect.MSSQL to "SELECT 1 AS [x]]:end_user_id] ORDER BY 1",
            Dialect.ORACLE to "SELECT q'[ :end_user_id ]' AS value FROM dual ORDER BY 1",
            Dialect.POSTGRES to "SELECT 1 AS value /* a /* :end_user_id */ still a comment */ ORDER BY 1",
        ).forEach { (dialect, body) -> withClue("$dialect $body") { readingOf(body, dialect) shouldBe BindReading.DOES_NOT_BIND } }
        // The same hash text is a bind where '#' starts no comment.
        readingOf("SELECT 1 AS value #\nWHERE p = :end_user_id ORDER BY 1") shouldBe BindReading.BINDS
    }

    @Test
    fun `one meaning - for a statement without directives the verdict is exactly the reading of the translation`() {
        val statements =
            listOf(
                "SELECT :end_user_id",
                "SELECT ':end_user_id'",
                "SELECT 1 -- :end_user_id",
                "SELECT 1 # :end_user_id\n",
                "SELECT E'\\' :end_user_id'",
                "SELECT 'a\\' :end_user_id'",
                "SELECT \$t\$ :end_user_id \$t\$",
                "SELECT [a:end_user_id]",
                "SELECT q'{ :end_user_id }'",
                "SELECT /* /* */ :end_user_id */",
                "SELECT a::end_user_id",
                "SELECT \"a\" :end_user_id",
            )
        Dialect.entries.forEach { dialect ->
            statements.forEach { sql ->
                withClue("$dialect $sql") {
                    val translated = DialectBindLexer.binds(sql, dialect)
                    val expected =
                        when {
                            translated == null -> BindReading.UNDECIDED
                            name in translated -> BindReading.BINDS
                            else -> BindReading.DOES_NOT_BIND
                        }
                    readingOf(sql, dialect) shouldBe expected
                }
            }
        }
    }

    @Test
    fun `the snapshot of a request pins what it read - an edit after the first read reaches the next snapshot only`() {
        val registry = InMemoryTemplateRegistry(listOf(picker("SELECT 1 AS value ORDER BY 1")))
        val engines = mockk<WorkspaceTemplateEngines> { every { registryFor(any()) } returns registry }
        val renderer = TemplateDryRendererImpl(engines)
        val workspace = UUID.randomUUID()
        val inFlight = renderer.session(workspace)
        inFlight.bindReading(TemplateRef("acme/picker.sql", 1), name) shouldBe BindReading.DOES_NOT_BIND
        registry.put(picker("SELECT 1 AS value WHERE p = :end_user_id ORDER BY 1"))
        inFlight.bindReading(TemplateRef("acme/picker.sql", 1), name) shouldBe BindReading.DOES_NOT_BIND
        inFlight.lookup("acme/picker.sql", 1)?.body shouldBe "SELECT 1 AS value ORDER BY 1"
        renderer.session(workspace).bindReading(TemplateRef("acme/picker.sql", 1), name) shouldBe BindReading.BINDS
        TemplateEngine(registry, 50, 5_000, 1_000_000).use { engine ->
            val ref = TemplateRef("acme/picker.sql", 1)
            val observed = mutableListOf<Pair<TemplateRef, String>>()
            engine.renderFrom(inFlight, ref, emptyMap(), maxOutputChars = 100) { pin, hash ->
                observed.add(pin to hash)
            } shouldBe "SELECT 1 AS value ORDER BY 1"
            observed.toSet() shouldBe setOf(ref to requireNotNull(inFlight.lookup(ref.id, ref.version)).bodyHash)
            shouldThrow<TemplateRenderException> {
                engine.renderFrom(inFlight, ref, emptyMap(), maxOutputChars = 8)
            }.message shouldContain "8-character cap"
            engine.render(ref, emptyMap()) shouldBe "SELECT 1 AS value WHERE p = :end_user_id ORDER BY 1"
        }
    }
}
