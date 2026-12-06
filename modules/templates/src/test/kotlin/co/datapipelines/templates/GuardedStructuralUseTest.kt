package co.datapipelines.templates

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * #1135 r4 F2 — the bind-only rule for a GUARDED name (the end user's id; a calculator's output key) over every
 * structural use the engine supports, one assertion per path: a switch's selector, a case's expression, a condition over
 * an alias assigned from the guarded value, a macro default that carries it into a condition, and a list it drives. The
 * legal controls keep shadowing, the ordinary rule for a declared parameter (a test on it stays legal, 042 B1) and a
 * prepared bind. The key is generic: the rule is the scanner's, not the end user's.
 */
class GuardedStructuralUseTest {
    private val guarded = setOf("watched")

    private fun scan(
        body: String,
        declared: Set<String> = emptySet(),
    ) = InterpolatedParameterScanner.scan(body, declared, guarded)

    @Test
    fun `a switch on the guarded value is reported`() {
        scan("<#switch watched!0><#case 1>SELECT 1<#break><#default>SELECT 2</#switch>") shouldBe listOf("watched")
    }

    @Test
    fun `a case expression that reads the guarded value is reported`() {
        scan("<#assign mode = 1><#switch mode><#case watched!0>SELECT 1<#break><#default>SELECT 2</#switch>") shouldBe listOf("watched")
    }

    @Test
    fun `an if over an alias assigned from the guarded value is reported`() {
        scan("<#assign option = watched!0><#if option == 1>SELECT 1<#else>SELECT 2</#if>") shouldBe listOf("watched")
    }

    @Test
    fun `an elseif over a transitive alias is reported`() {
        scan("<#assign a = watched??><#assign b = a><#if 1 == 2>SELECT 0<#elseif b>SELECT 1</#if>") shouldBe listOf("watched")
    }

    @Test
    fun `a switch over an alias is reported`() {
        scan("<#assign o = watched!\"\"><#switch o><#case \"x\">SELECT 1<#break><#default>SELECT 2</#switch>") shouldBe listOf("watched")
    }

    @Test
    fun `a macro default that carries the guarded value into a condition is reported`() {
        scan("<#macro m flag=watched??><#if flag>SELECT 1<#else>SELECT 2</#if></#macro><@m/>") shouldBe listOf("watched")
    }

    @Test
    fun `a macro default carried through a local alias into a condition is reported`() {
        scan("<#macro m v=watched!\"\"><#local w = v><#if w?has_content>SELECT 1</#if></#macro><@m/>") shouldBe listOf("watched")
    }

    @Test
    fun `a list the guarded value drives is reported`() {
        scan("<#list (watched!\"\")?split(\",\") as x>SELECT 1</#list>") shouldBe listOf("watched")
    }

    @Test
    fun `controls - shadowing, the ordinary declared rule and a prepared bind stay legal`() {
        val legal =
            mapOf(
                // Passed positionally: a call-site argument KEY spelled like the guarded name is refused by the existing
                // call-argument rule (an over-refusal that costs a rename), which this control does not exercise.
                "<#macro m watched><#if watched>SELECT 1</#if></#macro><@m true/>" to emptySet(),
                "<#list [1, 2] as watched><#if watched == 1>SELECT 1</#if></#list>" to emptySet(),
                "<#assign r = region!\"\"><#if r?has_content>SELECT 1</#if>" to setOf("region"),
                "<#switch region!\"\"><#case \"a\">SELECT 1<#break><#default>SELECT 2</#switch>" to setOf("region"),
                "<#macro m v=region!\"\"><#if v?has_content>SELECT 1</#if></#macro><@m/>" to setOf("region"),
                "<#assign o = 1><#if o == 1>SELECT 1</#if>" to emptySet(),
                "SELECT 1 AS value WHERE p = :watched ORDER BY 1" to emptySet(),
            )
        legal.forEach { (body, declared) -> withClue(body) { scan(body, declared) shouldBe emptyList() } }
    }

    @Test
    fun `controls - the direct test and the interpolation stay reported`() {
        scan("<#if watched??>SELECT 1<#else>SELECT 2</#if>") shouldBe listOf("watched")
        scan("SELECT \${watched}") shouldBe listOf("watched")
    }
}
