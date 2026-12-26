package co.datapipelines.application.configuration

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.Base64

/** The spellings a command accepts, and the closed codes a surface maps. None of it needs a store. */
class ConfigurationCommandFormsTest {
    private val head = ConfigurationHead(FIRST, 3)

    @Test
    fun `a tag is one strong quoted identity`() {
        ConfigurationTag.format(head) shouldBe "\"$FIRST:3\""
        (ConfigurationTag.parse(head.tag()) as TagReading.Exact).base shouldBe head
        reasonOf(emptyList()) shouldBe ConfigurationReason.PRECONDITION_REQUIRED
        val largest = ConfigurationHead(FIRST, Long.MAX_VALUE)
        (ConfigurationTag.parse(largest.tag()) as TagReading.Exact).base shouldBe largest
        val malformed =
            listOf(
                "",
                "*",
                "$FIRST:3",
                "W/\"$FIRST:3\"",
                "\"$FIRST:3\", \"$FIRST:4\"",
                " \"$FIRST:3\"",
                "\"$FIRST:3\"\n",
                "\"$FIRST:0\"",
                "\"$FIRST:03\"",
                "\"$FIRST:-3\"",
                "\"$FIRST:+3\"",
                "\"$FIRST:9223372036854775808\"",
                "\"$FIRST\"",
                "\"${id("0ab").toString().uppercase()}:3\"",
                "\"1-2-3-4-5:3\"",
            )
        assertSoftly {
            malformed.forEach { withClue(it) { reasonOf(listOf(it)) shouldBe ConfigurationReason.MALFORMED_TAG } }
            reasonOf(head.tag() + head.tag()) shouldBe ConfigurationReason.MALFORMED_TAG
        }
    }

    private fun reasonOf(fieldValues: List<String>) = (ConfigurationTag.parse(fieldValues) as TagReading.Refused).reason

    @Test
    fun `an identifier has one spelling`() {
        ConfigurationTag.uuid(FIRST.toString()) shouldBe FIRST
        listOf("", "1-2-3-4-5", id("0ab").toString().uppercase(), "$FIRST ", "{$FIRST}", FIRST.toString().replace("-", ""))
            .forEach { withClue(it) { ConfigurationTag.uuid(it).shouldBeNull() } }
    }

    @Test
    fun `a proposal holds exactly the documented fields`() {
        val accepted =
            """{"changes":[{"key":"b","action":"restore","from_revision":2},{"key":"a","action":"set","value":null},
                {"key":"c","action":"reset"}]}"""
        val edits = checkNotNull(ConfigurationProposal.read(accepted.toByteArray()))
        edits.map { it.key to it.action } shouldBe listOf("b" to "restore", "a" to "set", "c" to "reset")
        ConfigurationProposal.normalized(edits).wire() shouldBe
            CommandDocuments.JSON.readTree(
                """
                [{"key":"a","action":"set","value":null},
                 {"key":"b","action":"restore","from_revision":2},
                 {"key":"c","action":"reset"}]
                """.trimIndent(),
            )
        ConfigurationProposal.read("""{"changes":[]}""".toByteArray()) shouldBe emptyList()
    }

    @Test
    fun `any other document is refused whole`() {
        fun change(fields: String) = """{"changes":[{"key":"a","action":"reset"},{$fields}]}"""
        val refused =
            listOf(
                "",
                " ",
                "null",
                "[]",
                "{}",
                "{",
                """{"changes":{}}""",
                """{"changes":null}""",
                """{"changes":[],"reason":"x"}""",
                """{"changes":[]} x""",
                """{"changes":[]}{"changes":[]}""",
                """{"changes":[],"changes":[]}""",
                """{"changes":[1]}""",
                change(""),
                change(""" "key":"b" """),
                change(""" "key":1,"action":"reset" """),
                change(""" "key":"b","action":"drop" """),
                change(""" "key":"b","action":"set" """),
                change(""" "key":"b","action":"set","value":1,"value":2 """),
                change(""" "key":"b","action":"set","value":1,"from_revision":1 """),
                change(""" "key":"b","action":"reset","value":1 """),
                change(""" "key":"b","action":"restore" """),
                change(""" "key":"b","action":"restore","from_revision":0 """),
                change(""" "key":"b","action":"restore","from_revision":1.5 """),
                change(""" "key":"b","action":"restore","from_revision":"1" """),
                change(""" "key":"b","action":"restore","from_revision":9223372036854775808 """),
                change(""" "key":"b","action":"set","value":"\u0000" """),
                change(""" "key":"b","action":"set","value":"\ud800" """),
            )
        assertSoftly { refused.forEach { withClue(it) { ConfigurationProposal.read(it.toByteArray()).shouldBeNull() } } }
        ConfigurationProposal.read(byteArrayOf(0x22, 0xC3.toByte(), 0x28, 0x22)).shouldBeNull()
    }

    @Test
    fun `the size limit counts every byte of a proposal`() {
        val document = String(reset())
        val largest = document.padEnd(ConfigurationProposal.MAX_BYTES).toByteArray()
        checkNotNull(ConfigurationProposal.read(largest)).size shouldBe 1
        ConfigurationProposal.read(largest + ' '.code.toByte()).shouldBeNull()
    }

    @Test
    fun `a cursor is read back only in the form it was written`() {
        val cursor = HistoryCursor(head, 2)
        HistoryCursor.decode(cursor.encode()) shouldBe cursor

        fun encoded(text: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())
        val refused =
            listOf(
                "",
                "%",
                "a".repeat(200),
                cursor.encode() + "=",
                encoded("1"),
                encoded("2:$FIRST:3:2"),
                encoded("1:$FIRST:3:1"),
                encoded("1:$FIRST:3:4"),
                encoded("1:$FIRST:3:x"),
                encoded("1:$FIRST:x:2"),
                encoded("1:nobody:3:2"),
                encoded("1:$FIRST:03:2"),
                encoded("1:$FIRST:3:2:1"),
            )
        assertSoftly { refused.forEach { withClue(it) { HistoryCursor.decode(it).shouldBeNull() } } }
    }

    @Test
    fun `host text is bounded, printable and counted in code points`() {
        val wide = "\uD83D\uDE00"
        HostText.accepts(wide.repeat(HostText.MAX_OPERATOR), HostText.MAX_OPERATOR) shouldBe true
        assertSoftly {
            listOf("", "  ", "a\nb", "a\u0000", "a\u007F", "a\u2028", "a\u2029", "\uD83D", "a".repeat(HostText.MAX_OPERATOR + 1))
                .forEach { withClue(it) { HostText.accepts(it, HostText.MAX_OPERATOR) shouldBe false } }
        }
        shouldThrow<IllegalArgumentException> { ConfigurationCaller.Host("\n") }.message shouldBe "invalid_operator"
        shouldThrow<IllegalArgumentException> { HostCommand(head, FIRST, "") }.message shouldBe "invalid_reason"
    }

    @Test
    fun `no operator name reads as a system actor or a principal`() {
        listOf("system:upgrade", FIRST.toString(), "host:Operator One").forEach { ConfigurationCaller.Host(it).actor shouldBe "host:$it" }
    }

    @Test
    fun `every reason has one code, and one word of the audit vocabulary`() {
        val coded = ConfigurationReason.entries.groupBy({ it.code }, { it })
        coded.keys shouldBe ConfigurationRefusalCode.entries.toSet()
        coded.getValue(ConfigurationRefusalCode.INCOMPATIBLE).map { it.wire } shouldBe listOf("reader_floor_incompatible", "incompatible")
        val statuses = ConfigurationRefusalCode.entries.associate { it.wire to it.status }
        statuses shouldBe
            mapOf(
                "denied" to null,
                "precondition_required" to 428,
                "invalid" to 400,
                "revision_missing" to 404,
                "read_only" to 403,
                "stale" to 412,
                "command_conflict" to 409,
                "incompatible" to 409,
                "unavailable" to 503,
            )
        ConfigurationReason.entries.map { ConfigurationRefusal(it.code, it, CORRELATION).auditReason }.toSet() shouldBe
            setOf("denied", "stale", "conflict", "incompatible", "audit_failed", "unavailable", "invalid")
        ConfigurationRefusal(ConfigurationRefusalCode.STALE, ConfigurationReason.STALE, CORRELATION).details().wire() shouldBe
            CommandDocuments.JSON.readTree("""{"reason":"stale","fields":[]}""")
    }

    @Test
    fun `an authority admits its own callers and operations only`() {
        val hostOperations = setOf(ConfigurationOperation.EXPORT, ConfigurationOperation.RESET, ConfigurationOperation.ROTATE)
        val live = InteractiveConfigurationAccess { it == ADMIN.principalId }
        val open = ConfigurationOperation.entries.toSet()
        open.filter { live.admits(ADMIN, it) }.toSet() shouldBe open - hostOperations
        open.filter { live.admits(OTHER_ADMIN, it) || live.admits(OPERATOR, it) } shouldBe emptyList()
        open.filter { HostConfigurationAccess.admits(OPERATOR, it) }.toSet() shouldBe hostOperations
        open.filter { HostConfigurationAccess.admits(ADMIN, it) } shouldBe emptyList()
    }
}
