package co.datapipelines.components

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test

/** The B §8 passive subset with pinned jsoup 1.23.2: one validated tree, re-serialized, never the parser's. */
class PassiveHtmlTest {
    private fun refusal(html: String): PassiveHtmlRefusal? = (PassiveHtml.validate(html) as? PassiveHtmlResult.Invalid)?.refusal

    @Test
    fun `allowed markup and safe links survive, live and inert`() {
        val source =
            "<p>Read <a href=\"/faq\" title=\"FAQ\">the <em>FAQ</em></a> &amp; " +
                "<a href=\"https://example.test/x?y=1\">more</a></p>"
        val valid = PassiveHtml.validate(source)
        val html = valid.shouldBeInstanceOf<PassiveHtmlResult.Valid>().html
        html.live shouldBe source
        html.inert shouldBe "<p>Read <a>the <em>FAQ</em></a> &amp; <a>more</a></p>"
    }

    @Test
    fun `active markup, events, styles, unsafe links and comments are refused`() {
        refusal("<script>alert(1)</script>") shouldBe PassiveHtmlRefusal.ELEMENT
        refusal("<p onclick=\"x()\">x</p>") shouldBe PassiveHtmlRefusal.ATTRIBUTE
        refusal("<p style=\"color:red\">x</p>") shouldBe PassiveHtmlRefusal.ATTRIBUTE
        refusal("<a href=\"javascript:alert(1)\">x</a>") shouldBe PassiveHtmlRefusal.LINK
        refusal("<a href=\"http://example.test\">x</a>") shouldBe PassiveHtmlRefusal.LINK
        refusal("<a href=\"https://user@example.test\">x</a>") shouldBe PassiveHtmlRefusal.LINK
        refusal("<a href=\"//example.test\">x</a>") shouldBe PassiveHtmlRefusal.LINK
        refusal("<a href=\"/a/../b\">x</a>") shouldBe PassiveHtmlRefusal.LINK
        refusal("<a hx-get=\"/x\">x</a>") shouldBe PassiveHtmlRefusal.ATTRIBUTE
        refusal("<!-- x --><p>y</p>") shouldBe PassiveHtmlRefusal.COMMENT
        refusal("<svg><a href=\"/x\">x</a></svg>") shouldBe PassiveHtmlRefusal.ELEMENT
        refusal("<img src=\"/x.png\">") shouldBe PassiveHtmlRefusal.ELEMENT
    }

    @Test
    fun `the size, node and depth bounds hold at their edges`() {
        refusal("a".repeat(PassiveHtml.MAX_BYTES)) shouldBe null
        refusal("a".repeat(PassiveHtml.MAX_BYTES + 1)) shouldBe PassiveHtmlRefusal.TOO_LARGE
        refusal("<span>x</span>".repeat(PassiveHtml.MAX_NODES / 2)) shouldBe null
        refusal("<span>x</span>".repeat(PassiveHtml.MAX_NODES / 2) + "y") shouldBe PassiveHtmlRefusal.TOO_MANY_NODES
        refusal("<span>".repeat(PassiveHtml.MAX_DEPTH) + "x") shouldBe null
        refusal("<span>".repeat(PassiveHtml.MAX_DEPTH + 1) + "x") shouldBe PassiveHtmlRefusal.TOO_DEEP
    }

    @Test
    fun `text is escaped once on serialization`() {
        val html = (PassiveHtml.validate("<p>&lt;b&gt;bold&lt;/b&gt; \${x}</p>") as PassiveHtmlResult.Valid).html
        html.live shouldBe "<p>&lt;b&gt;bold&lt;/b&gt; \${x}</p>"
    }
}
