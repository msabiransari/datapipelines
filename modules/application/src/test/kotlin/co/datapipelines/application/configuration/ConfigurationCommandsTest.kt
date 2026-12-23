package co.datapipelines.application.configuration

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID
import co.datapipelines.application.configuration.ConfigurationReason as Reason
import co.datapipelines.application.configuration.ConfigurationRefusalCode as Code

/** Saves, previews, receipts and history of the service, over a store in memory. */
class ConfigurationCommandsTest {
    private val rows = CommandMemory()
    private val fixture = CommandFixture(rows)

    @Test
    fun `a process without the matching authority learns nothing and changes nothing`() {
        val build = fixture.build().start()
        val head = fixture.head()
        val session = fixture.request()
        val operator = fixture.request(OPERATOR)
        val host = HostCommand(head, id("0b1"), "reason")

        fun calls(
            service: ConfigurationCommands,
            request: ConfigurationRequest,
        ) = listOf(
            service.catalog(request),
            service.values(request),
            service.history(request),
            service.historyDetail(request, 1),
            service.preview(request, head.tag(), edit(7)),
            service.save(request, head.tag(), id("0b1").toString(), edit(7)),
        )

        fun hostCalls(
            service: ConfigurationCommands,
            request: ConfigurationRequest,
        ) = listOf(service.export(request), service.reset(request, host, edit(7)), service.rotate(request, host, "backup"))
        fixture.unchanged {
            val absent = build.service(access = null)
            val refused =
                calls(absent, session) + hostCalls(absent, operator) + calls(build.server, operator) + hostCalls(build.server, operator) +
                    hostCalls(build.server, session) + calls(build.host, session) + hostCalls(build.host, session)
            build.live = { false }
            assertSoftly {
                (refused + calls(build.server, session)).forEach {
                    it.shouldRefuse(Code.DENIED, Reason.DENIED)
                    it.refusal().head shouldBe null
                }
            }
        }
        val rows = fixture.failures()
        rows.map { it[2] }.toSet() shouldBe setOf("denied")
        rows.map { it[0] }.toSet() shouldBe setOf("save", "repair", "rotate")
        rows.map { it[3] to it[4] }.toSet() shouldBe setOf(null to "[]")
        build.signals.shouldBeEmpty()
    }

    @Test
    fun `preview and save judge the same request alike, and a preview writes nothing`() {
        val build = fixture.build().start()
        val head = fixture.head()
        val stale = ConfigurationHead(head.generation, 2)
        val foreign = ConfigurationHead(SECOND, 1)
        val cases =
            listOf(
                Case(emptyList(), edit(7), Code.PRECONDITION_REQUIRED, Reason.PRECONDITION_REQUIRED),
                Case(listOf("*"), edit(7), Code.INVALID, Reason.MALFORMED_TAG),
                Case(listOf("W/${head.tag().single()}"), edit(7), Code.INVALID, Reason.MALFORMED_TAG),
                Case(head.tag(), "{}".toByteArray(), Code.INVALID, Reason.MALFORMED_PROPOSAL),
                Case(stale.tag(), edit(7), Code.STALE, Reason.STALE),
                Case(foreign.tag(), edit(7), Code.STALE, Reason.STALE),
                Case(head.tag(), proposal(), Code.INVALID, Reason.EMPTY_BATCH),
                Case(head.tag(), edit(14), Code.INVALID, Reason.NO_CHANGE),
                Case(head.tag(), edit(7, key = "test.unknown"), Code.INVALID, Reason.UNKNOWN_KEY),
                Case(head.tag(), edit("x", key = NOTE), Code.READ_ONLY, Reason.READ_ONLY, NOTE),
                Case(head.tag(), edit(null), Code.INVALID, Reason.MISSING_MANAGED_VALUE, DAYS),
                Case(head.tag(), edit("7"), Code.INVALID, Reason.INVALID_VALUE, DAYS),
                Case(head.tag(), restore(9), Code.REVISION_MISSING, Reason.REVISION_MISSING, DAYS),
            )
        fixture.unchanged {
            cases.forEach { case ->
                withClue("${case.reason} ${case.tag}") {
                    val before = fixture.failures().size
                    build.server.preview(fixture.request(), case.tag, case.proposal).shouldRefuse(case.code, case.reason, case.key)
                    fixture.failures().size shouldBe before
                    build.server
                        .save(fixture.request(), case.tag, UUID.randomUUID().toString(), case.proposal)
                        .shouldRefuse(case.code, case.reason, case.key)
                    fixture.failures().size shouldBe before + 1
                }
            }
            listOf(null, "", "not-a-uuid", id("0b1").toString() + " ").forEach {
                build.server.save(fixture.request(), head.tag(), it, edit(7)).shouldRefuse(Code.INVALID, Reason.MALFORMED_OPERATION_ID)
            }
            build.preview(head, edit(7)).payload()["revision"].longValue() shouldBe 1
        }
        build.signals.shouldBeEmpty()
    }

    private class Case(
        val tag: List<String>,
        val proposal: ByteArray,
        val code: Code,
        val reason: Reason,
        val key: String? = null,
    )

    @Test
    fun `a value outside its limits is refused and the head stands`() {
        val build = fixture.build().start()
        val huge = "9".repeat(40).toBigInteger()
        assertSoftly {
            listOf(0, 36_501, Int.MAX_VALUE, Long.MAX_VALUE, huge, 1.5, "7", true, listOf(7)).forEach { value ->
                withClue(value) {
                    fixture.unchanged {
                        build.preview(fixture.head(), edit(value)).shouldRefuse(Code.INVALID, Reason.INVALID_VALUE, DAYS)
                        build.save(fixture.head(), edit(value)).shouldRefuse(Code.INVALID, Reason.INVALID_VALUE, DAYS)
                    }
                }
            }
        }
        listOf(1, 36_500).forEach { value ->
            build
                .save(fixture.head(), edit(value))
                .payload()["changed_keys"]
                .single()
                .textValue() shouldBe DAYS
            build.server
                .values(fixture.request())
                .payload()["values"][DAYS]
                .intValue() shouldBe value
        }
        fixture.head().revision shouldBe 3
    }

    @Test
    fun `a retry gives the first receipt however far the head has moved`() {
        val build = fixture.build().start()
        val base = fixture.head()
        val operation = id("0b1")
        val first = build.save(base, edit(7), operation).payload()
        build.save(fixture.head(), edit(9)).payload()
        val signals = build.signals.toList()
        fixture.unchanged {
            val replayed = build.save(base, edit(7), operation).payload()
            replayed["replayed"].booleanValue() shouldBe true
            replayed.toString() shouldBe first.toString().replace("\"replayed\":false", "\"replayed\":true")

            fun conflicts(answer: ConfigurationAnswer) = answer.shouldRefuse(Code.COMMAND_CONFLICT, Reason.COMMAND_CONFLICT)
            conflicts(build.save(base, edit(8), operation))
            conflicts(build.save(fixture.head(), edit(7), operation))
            conflicts(build.save(base, edit(7), operation, OTHER_ADMIN))
            conflicts(build.repair(base, edit(7), operation))
            conflicts(build.rotate(base, operation))
            // The accepted kind decides: 7.0 and 7e0 have the magnitude of 7 and are other requests.
            conflicts(build.save(base, numberToken("7.0"), operation))
            conflicts(build.save(base, numberToken("7e0"), operation))
            build.live = { false }
            build.save(base, edit(7), operation).shouldRefuse(Code.DENIED, Reason.DENIED)
        }
        build.signals shouldBe signals
        fixture.counts() shouldBe listOf(3, 2, 3)
        build.save(base, edit(7), id("0b9")).shouldRefuse(Code.DENIED, Reason.DENIED)
    }

    @Test
    fun `authority lost while the command runs stops the effect`() {
        val build = fixture.build().start()
        var asked = 0
        build.live = { ++asked == 1 }
        fixture.unchanged { build.save(fixture.head(), edit(7)).shouldRefuse(Code.DENIED, Reason.DENIED) }
        asked shouldBe 2
    }

    @Test
    fun `an installation that was never started has nothing to give`() {
        val build = fixture.build()
        val base = ConfigurationHead(FIRST, 1)
        fixture.unchanged {
            build.server.values(fixture.request()).shouldRefuse(Code.UNAVAILABLE, Reason.NOT_INITIALIZED)
            build.host.export(fixture.request(OPERATOR)).shouldRefuse(Code.UNAVAILABLE, Reason.NOT_INITIALIZED)
            build.repair(base, reset()).shouldRefuse(Code.UNAVAILABLE, Reason.NOT_INITIALIZED)
            build.repair(base, "{".toByteArray()).shouldRefuse(Code.INVALID, Reason.MALFORMED_PROPOSAL)
            build.rotate(base).shouldRefuse(Code.UNAVAILABLE, Reason.NOT_INITIALIZED)
        }
        fixture.failures().shouldBeEmpty()
        build.start()
        fixture.head() shouldBe base
        rows.loseSingleton()
        build.server.values(fixture.request()).shouldRefuse(Code.UNAVAILABLE, Reason.MISSING_SINGLETON)
    }

    @Test
    fun `history pages stay with the head they began at`() {
        val build = fixture.build().start()
        listOf(7, 8, 9).forEach { build.save(fixture.head(), edit(it)).payload() }
        val request = fixture.request()
        val first = build.server.history(request, limit = 2).payload()
        build.save(fixture.head(), edit(10)).payload()
        val second = build.server.history(request, limit = 2, cursor = first["next_cursor"].textValue()).payload()
        (first["items"] + second["items"]).map { it["revision"].longValue() } shouldBe listOf(4L, 3L, 2L, 1L)
        listOf(first, second).map { it["revision"].longValue() } shouldBe listOf(4L, 4L)
        second["next_cursor"].isNull shouldBe true

        listOf(0, -1, 101).forEach { build.server.history(request, limit = it).shouldRefuse(Code.INVALID, Reason.LIMIT_OUT_OF_RANGE) }
        listOf("", "x", HistoryCursor(ConfigurationHead(FIRST, 6), 2).encode()).forEach {
            build.server.history(request, cursor = it).shouldRefuse(Code.INVALID, Reason.MALFORMED_CURSOR)
        }
        val foreign = HistoryCursor(ConfigurationHead(SECOND, 3), 2).encode()
        build.server.history(request, cursor = foreign).shouldRefuse(Code.STALE, Reason.STALE)
        listOf(0L, -1L, 6L).forEach {
            build.server.historyDetail(request, it).shouldRefuse(Code.REVISION_MISSING, Reason.REVISION_MISSING)
        }
        build.server
            .historyDetail(request, 2)
            .payload()["values"][DAYS]
            .intValue() shouldBe 7
    }

    @Test
    fun `a restore takes the target of an earlier revision or nothing`() {
        val build = fixture.build().start()
        build.save(fixture.head(), edit(7)).payload()
        build.save(fixture.head(), edit(9)).payload()
        build.save(fixture.head(), restore(2)).payload()
        val item =
            build.server
                .history(fixture.request(), limit = 1)
                .payload()["items"]
                .single()["changes"]
                .single()
        listOf(item["action"].textValue(), item["before"]["value"], item["after"]["value"]).joinToString() shouldBe "restore, 9, 7"
        rows.damage(revision = 1) { it.revise(values = it.values - DAYS) }
        fixture.unchanged {
            build.save(fixture.head(), restore(1)).shouldRefuse(Code.INVALID, Reason.KEY_ABSENT_AT_REVISION, DAYS)
        }
    }

    @Test
    fun `a build whose history differs from the installed one changes nothing`() {
        val older = fixture.build().start()
        val base = fixture.head()
        fixture.build(CommandFixture.releases(3)).start()
        val head = fixture.head()
        val newer = fixture.build(CommandFixture.releases(4))
        for (build in listOf(older, newer)) {
            fixture.unchanged {
                val refused =
                    listOf(head, base).flatMap {
                        listOf(build.preview(it, edit(7)), build.save(it, edit(7)), build.repair(it, reset()), build.rotate(it))
                    }
                refused.forEach { it.shouldRefuse(Code.INCOMPATIBLE, Reason.INCOMPATIBLE) }
            }
            build.server
                .values(fixture.request())
                .payload()["values"][DAYS]
                .intValue() shouldBe 10
            build.host
                .export(fixture.request(OPERATOR))
                .payload()["revision"]
                .longValue() shouldBe head.revision
        }
        fixture.failures().map { it[2] }.toSet() shouldBe setOf("incompatible")
        val altered = fixture.build(CommandFixture.releases(3).replace("value: 10", "value: 11"))
        altered.host.export(fixture.request(OPERATOR)).shouldRefuse(Code.INCOMPATIBLE, Reason.INCOMPATIBLE)
    }
}
