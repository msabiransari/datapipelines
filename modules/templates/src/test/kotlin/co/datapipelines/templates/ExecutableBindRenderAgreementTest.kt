package co.datapipelines.templates

import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1135 r4 F1 — the static verdict against what the selector actually renders. Every case pins its verdict by hand (the
 * outcome is known from the template's meaning, not from the analysis), then the real [TemplateEngine] renders each
 * concrete path and the translation's reader ([DialectBindLexer.scan], the reader `SelectorBinds` translates with) reads
 * the rendered statement: its ordered bind slots are pinned per path, and the verdict must agree with them —
 *
 * - BINDS: at least one path's complete statement binds the name;
 * - DOES_NOT_BIND: every path's statement is complete and none binds it;
 * - UNDECIDED: the concrete paths disagree (or one ends inside a quote), so no single answer is true of the template.
 *
 * The cases are the ones the r3 review measured wrong: an author's assigned or captured fragment, compressed output, a
 * statically disabled arm, two correlated uses of one condition under both of its values, and text no analysis can
 * constrain.
 */
class ExecutableBindRenderAgreementTest {
    private val name = "end_user_id"

    /** One template and its concrete paths: the render context of each, and the bind slots its statement must carry. */
    private data class Case(
        val label: String,
        val body: String,
        val expected: BindReading,
        val paths: List<Pair<Map<String, Any?>, List<String>?>>,
        val libraries: List<TemplateVersion> = emptyList(),
    )

    private val spell = library("acme/lib/spell.sql", "<#macro bind NAME>:\${NAME}</#macro><#macro open>'</#macro>")

    private val cases =
        listOf(
            Case(
                "an assigned fragment that binds the name",
                "<#assign f = \"AND p = :end_user_id\">SELECT r AS value FROM t WHERE 1 = 1 \${f} ORDER BY 1",
                BindReading.BINDS,
                listOf(emptyMap<String, Any?>() to listOf(name)),
            ),
            Case(
                "an assigned colon spelling the bind with the text after it",
                "<#assign c = \":\">SELECT r AS value FROM t WHERE p = \${c}end_user_id ORDER BY 1",
                BindReading.BINDS,
                listOf(emptyMap<String, Any?>() to listOf(name)),
            ),
            Case(
                "an assigned fragment that binds another name is decided",
                "<#assign f = \"AND r = :region\">SELECT r AS value FROM t WHERE 1 = 1 \${f} ORDER BY 1",
                BindReading.DOES_NOT_BIND,
                listOf(emptyMap<String, Any?>() to listOf("region")),
            ),
            Case(
                "a captured fragment that binds the name",
                "<#assign f>AND p = :end_user_id</#assign>SELECT r AS value FROM t WHERE 1 = 1 \${f} ORDER BY 1",
                BindReading.BINDS,
                listOf(emptyMap<String, Any?>() to listOf(name)),
            ),
            Case(
                "compressed output: the leading whitespace is removed, so the colon and the name join",
                "SELECT r AS value FROM t WHERE p = :<#compress>   end_user_id</#compress> ORDER BY 1",
                BindReading.BINDS,
                listOf(emptyMap<String, Any?>() to listOf(name)),
            ),
            Case(
                "compressed output: a whitespace-only block is removed, so the line comment runs on",
                "SELECT r AS value FROM t -- note<#compress>\n\n</#compress>WHERE p = :end_user_id ORDER BY 1",
                BindReading.DOES_NOT_BIND,
                listOf(emptyMap<String, Any?>() to emptyList()),
            ),
            Case(
                "compressed output: a collapsed run keeps its line break, so the comment ends",
                "<#compress>SELECT r AS value FROM t -- note  \n\n   WHERE p = :end_user_id ORDER BY 1</#compress>",
                BindReading.BINDS,
                listOf(emptyMap<String, Any?>() to listOf(name)),
            ),
            Case(
                "a statically disabled arm never renders",
                "SELECT r AS value FROM t <#if false>WHERE p = :end_user_id</#if> ORDER BY 1",
                BindReading.DOES_NOT_BIND,
                listOf(emptyMap<String, Any?>() to emptyList()),
            ),
            Case(
                "an arm disabled by an assigned flag never renders",
                "<#assign on = false>SELECT r AS value FROM t <#if on>WHERE p = :end_user_id</#if> ORDER BY 1",
                BindReading.DOES_NOT_BIND,
                listOf(emptyMap<String, Any?>() to emptyList()),
            ),
            Case(
                "a statically enabled arm always renders",
                "SELECT r AS value FROM t <#if true>WHERE p = :end_user_id<#else>WHERE 1 = 1</#if> ORDER BY 1",
                BindReading.BINDS,
                listOf(emptyMap<String, Any?>() to listOf(name)),
            ),
            Case(
                "two correlated uses balance their quotes under both values",
                "SELECT <#if named>'</#if>42<#if named>'</#if> AS value ORDER BY 1",
                BindReading.DOES_NOT_BIND,
                listOf(mapOf<String, Any?>("named" to false) to emptyList(), mapOf<String, Any?>("named" to true) to emptyList()),
            ),
            Case(
                "two correlated uses open and close one comment around another bind",
                "SELECT r AS value FROM t <#if named>/*</#if> WHERE p = :region <#if named>*/</#if> ORDER BY 1",
                BindReading.DOES_NOT_BIND,
                listOf(mapOf<String, Any?>("named" to false) to listOf("region"), mapOf<String, Any?>("named" to true) to emptyList()),
            ),
            Case(
                "two correlated uses spell the name on one value and a quoted literal on the other",
                "SELECT r AS value FROM t WHERE p = <#if named>:end_<#else>'x</#if><#if named>user_id<#else>'</#if> ORDER BY 1",
                BindReading.BINDS,
                listOf(mapOf<String, Any?>("named" to true) to listOf(name), mapOf<String, Any?>("named" to false) to emptyList()),
            ),
            Case(
                "an independent condition on the request: the reader arm is reachable",
                "SELECT r AS value FROM t <#if region??>WHERE p = :end_user_id</#if> ORDER BY 1",
                BindReading.BINDS,
                listOf(mapOf<String, Any?>("region" to "north") to listOf(name), emptyMap<String, Any?>() to emptyList()),
            ),
            Case(
                "genuinely unconstrained text where a value goes",
                "SELECT r AS value FROM t WHERE p = \${clause} ORDER BY 1",
                BindReading.UNDECIDED,
                listOf(
                    mapOf<String, Any?>("clause" to ":end_user_id") to listOf(name),
                    mapOf<String, Any?>("clause" to "1") to emptyList(),
                ),
            ),
            Case(
                "genuinely unconstrained text where a name goes",
                "SELECT \${column} AS value FROM t ORDER BY 1",
                BindReading.UNDECIDED,
                listOf(
                    mapOf<String, Any?>("column" to ":end_user_id") to listOf(name),
                    mapOf<String, Any?>("column" to "r") to emptyList(),
                ),
            ),
            Case(
                "a macro argument spells the bind across the import boundary",
                "SELECT r AS value FROM t WHERE p = <@spell.bind NAME=\"end_user_id\"/> ORDER BY 1",
                BindReading.BINDS,
                listOf(emptyMap<String, Any?>() to listOf(name)),
                listOf(spell),
            ),
            Case(
                "a macro opens a quote across the import boundary, so the caller's bind is text",
                "SELECT r AS value FROM t WHERE p = <@spell.open/>:end_user_id' AND r = :region ORDER BY 1",
                BindReading.DOES_NOT_BIND,
                listOf(emptyMap<String, Any?>() to listOf("region")),
                listOf(spell),
            ),
            Case(
                "positional arguments keep a quoted comma and pass the bind name separately",
                "SELECT 1 AS value FROM t WHERE <@predicate.where \"a,b\", \"end_user_id\"/> ORDER BY 1",
                BindReading.BINDS,
                listOf(emptyMap<String, Any?>() to listOf(name)),
                listOf(
                    library("acme/lib/predicate.sql", "<#macro where LABEL NAME>label = '\${LABEL}' AND p = :\${NAME}</#macro>"),
                ),
            ),
            Case(
                "compound assignment extends a fragment and the known boolean condition emits it",
                "<#assign fragment = \"WHERE p = :end_\"><#assign fragment += \"user_id\">" +
                    "SELECT 1 AS value FROM t <#if !(1 != 1) && (true || false)>\${fragment}</#if> ORDER BY 1",
                BindReading.BINDS,
                listOf(emptyMap<String, Any?>() to listOf(name)),
            ),
            Case(
                "a known switch case breaks before the only identity bind",
                "SELECT 1 AS value FROM t <#switch 1><#case 1>WHERE r = :region<#break>" +
                    "<#case 2>WHERE p = :end_user_id</#switch> ORDER BY 1",
                BindReading.DOES_NOT_BIND,
                listOf(emptyMap<String, Any?>() to listOf("region")),
            ),
            Case(
                "a known switch with no matching case runs the default",
                "SELECT 1 AS value FROM t <#switch 3><#case 1>WHERE r = :region<#break>" +
                    "<#default>WHERE p = :end_user_id</#switch> ORDER BY 1",
                BindReading.BINDS,
                listOf(emptyMap<String, Any?>() to listOf(name)),
            ),
            Case(
                "a known switch with no matching case or default emits nothing",
                "SELECT 1 AS value FROM t <#switch 3><#case 1>WHERE p = :end_user_id</#switch> ORDER BY 1",
                BindReading.DOES_NOT_BIND,
                listOf(emptyMap<String, Any?>() to emptyList()),
            ),
        )

    @Test
    fun `each case's verdict is the one its meaning gives`() {
        val wrong =
            cases.mapNotNull { case ->
                val got = reading(case)
                if (got == case.expected) null else "${case.label}: expected <${case.expected}> but was <$got>"
            }
        withClue(wrong.joinToString("\n")) { wrong shouldBe emptyList<String>() }
    }

    @Test
    fun `the real renderer and the translation's reader agree with each verdict on every concrete path`() {
        cases.forEach { case ->
            val reads =
                case.paths.map { (context, slots) ->
                    val sql = render(case, context)
                    val scan = DialectBindLexer.scan(sql, Dialect.POSTGRES)
                    withClue("${case.label} $context -> $sql") {
                        (if (scan.complete) scan.binds.map { it.name } else null) shouldBe slots
                        scan.placeholders shouldBe emptyList()
                    }
                    if (scan.complete) name in scan.binds.map { it.name } else null
                }
            withClue("${case.label}: concrete reads $reads") {
                when (case.expected) {
                    BindReading.BINDS -> reads.contains(true) shouldBe true
                    BindReading.DOES_NOT_BIND -> reads.all { it == false } shouldBe true
                    BindReading.UNDECIDED -> (reads.toSet().size > 1 || null in reads) shouldBe true
                }
            }
        }
    }

    private fun registry(case: Case) =
        InMemoryTemplateRegistry(
            listOf(
                TemplateFixtures.version(
                    "acme/picker.sql",
                    body = case.body,
                    imports = case.libraries.map { TemplateImport(it.id, it.version, it.id.substringAfterLast('/').substringBefore('.')) },
                ),
            ) + case.libraries,
        )

    private fun reading(case: Case): BindReading {
        val engines = mockk<WorkspaceTemplateEngines> { every { registryFor(any()) } returns registry(case) }
        return TemplateDryRendererImpl(engines).bindReading(UUID.randomUUID(), TemplateRef("acme/picker.sql", 1), name)
    }

    private fun render(
        case: Case,
        context: Map<String, Any?>,
    ): String = TemplateEngine(registry(case), 50, 5_000, 1_000_000).use { it.render(TemplateRef("acme/picker.sql", 1), context) }

    private fun library(
        id: String,
        body: String,
    ) = TemplateFixtures.version(id, body = body, isLibrary = true)
}
