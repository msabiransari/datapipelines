package co.datapipelines.application.configuration

import co.datapipelines.application.SharedPostgres
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.TransactionSystemException
import co.datapipelines.application.configuration.ConfigurationReason as Reason
import co.datapipelines.application.configuration.ConfigurationRefusalCode as Code

/** The host's repair and rotation, and what a failing store leaves behind, over the real store of this module. */
class ConfigurationHostCommandsTest {
    private val fixture = CommandFixture()

    private fun invalid(
        expression: String,
        column: String = "values_json",
    ) = fixture.revise(column, expression)

    @Test
    fun `a repair mends a head that no save or export accepts`() {
        fixture.build().start()
        invalid("jsonb_set(values_json, '{$DAYS}', '\"$CANARY\"')")
        val build = fixture.build()
        val base = fixture.head()
        fixture.unchanged {
            build.host.export(fixture.request(OPERATOR)).shouldRefuse(Code.UNAVAILABLE, Reason.INVALID_VALUE, DAYS)
            build.repair(base, edit(0)).shouldRefuse(Code.INVALID, Reason.INVALID_VALUE, DAYS)
            build.repair(base, edit("x", key = NOTE)).shouldRefuse(Code.INVALID, Reason.INVALID_VALUE, DAYS)
            build.repair(base, restore(1)).shouldRefuse(Code.INVALID, Reason.MALFORMED_PROPOSAL)
            build.repair(base, "{".toByteArray()).shouldRefuse(Code.INVALID, Reason.MALFORMED_PROPOSAL)
            build.rotate(base).shouldRefuse(Code.UNAVAILABLE, Reason.INVALID_VALUE, DAYS)
        }
        build.repair(base, reset()).payload()["revision"].longValue() shouldBe 2
        val history =
            build.server
                .history(fixture.request(), limit = 1)
                .payload()["items"]
                .single()
        history["changes"].single()["before"].isNull shouldBe true
        history["actor"].textValue() shouldBe "host:Operator One"
        fixture.durable().last() shouldNotContain CANARY
        build.host
            .export(fixture.request(OPERATOR))
            .payload()["values"][DAYS]
            .intValue() shouldBe 14
    }

    @Test
    fun `a repair restores a lost target but not a lost baseline`() {
        fixture.build().start()
        invalid("values_json - '$DAYS'")
        val build = fixture.build()
        build.server
            .preview(fixture.request(), fixture.head().tag(), edit(7))
            .shouldRefuse(Code.UNAVAILABLE, Reason.MISSING_MANAGED_VALUE, DAYS)
        build.repair(fixture.head(), edit(7)).payload()
        invalid("origins_json - '$DAYS'", column = "origins_json")
        fixture.unchanged {
            build.repair(fixture.head(), reset()).shouldRefuse(Code.UNAVAILABLE, Reason.INVALID_STATE, DAYS)
        }
    }

    @Test
    fun `a rotation carries the head into one new generation`() {
        val build = fixture.build().start()
        build.save(fixture.head(), edit(7)).payload()
        val old = fixture.head()
        fixture.generation = SECOND
        fixture
            .build()
            .rotate(old, id("0b1"))
            .payload()["new_generation"]
            .textValue() shouldBe SECOND.toString()
        fixture.head() shouldBe ConfigurationHead(SECOND, 1)

        val next = fixture.build().start()
        next.save(fixture.head(), reset()).payload()
        fixture.unchanged {
            val again = fixture.build()
            again.rotate(old, id("0b1")).payload()["head_revision"].longValue() shouldBe 1
            val conflicts =
                listOf(
                    again.rotate(old, id("0b1"), caller = ConfigurationCaller.Host("Another")),
                    again.rotate(old, id("0b1"), reason = "Another"),
                    again.rotate(old, id("0b1"), backup = "another"),
                    again.rotate(old.copy(revision = 1), id("0b1")),
                )
            conflicts.forEach { it.shouldRefuse(Code.COMMAND_CONFLICT, Reason.COMMAND_CONFLICT) }
            again.rotate(old, id("0b2")).shouldRefuse(Code.STALE, Reason.STALE)
            again.save(old, edit(9)).shouldRefuse(Code.STALE, Reason.STALE)
            again.repair(old, edit(9)).shouldRefuse(Code.STALE, Reason.STALE)
        }
        val detail = next.server.historyDetail(fixture.request(), 1).payload()
        detail["values"][DAYS].intValue() shouldBe 7
        detail["origins"][DAYS]["value"].intValue() shouldBe 14
        detail["changes"].shouldBeEmpty()

        fixture.generation = id("003")
        fixture.build().rotate(fixture.head(), id("0b3")).payload()
        fixture.build().rotate(old, id("0b1")).shouldRefuse(Code.STALE, Reason.STALE)
    }

    @Test
    fun `a lost audit row takes the whole command with it`() {
        val build = fixture.build().start()
        fixture.unchanged {
            fixture.failingAudit("success") {
                build.save(fixture.head(), edit(7)).shouldRefuse(Code.UNAVAILABLE, Reason.AUDIT_FAILED)
            }
        }
        fixture.failures().single() shouldBe listOf("save", ADMIN.actor, "audit_failed", "1", "[]", CORRELATION.toString())
        build.storageFailures.size shouldBe 1

        fixture
            .failingAudit("failure") { build.save(fixture.head(), edit(CANARY)) }
            .shouldRefuse(Code.INVALID, Reason.INVALID_VALUE, DAYS)
        fixture.failures().size shouldBe 1
        build.storageFailures.size shouldBe 2
        build.signals.shouldBeEmpty()
    }

    @Test
    fun `a refused commit is recorded once it is known to have failed`() {
        val build = fixture.build().start()
        fixture.unchanged {
            fixture.failingAudit("success", deferred = true) {
                build.save(fixture.head(), edit(7)).shouldRefuse(Code.UNAVAILABLE, Reason.COMMIT_FAILED)
            }
        }
        fixture.failures().map { it[2] } shouldContainExactly listOf("unavailable")
    }

    @Test
    fun `a commit whose answer was lost stands, and a retry finds it`() {
        fixture.build().start()
        val lost = fixture.build(transactions = { LostAnswer(it, commits = true) })
        val base = fixture.head()
        lost.save(base, edit(7), id("0b1")).shouldRefuse(Code.UNAVAILABLE, Reason.COMMIT_FAILED)
        fixture.head().revision shouldBe 2
        fixture.failures().shouldBeEmpty()
        lost.save(base, edit(7), id("0b1")).payload()["replayed"].booleanValue() shouldBe true
    }

    @Test
    fun `a commit still in doubt records no failure`() {
        fixture.build().start()
        lateinit var manager: LostAnswer
        val hanging = fixture.build(transactions = { LostAnswer(it, commits = false).also { made -> manager = made } })
        val base = fixture.head()
        try {
            hanging.save(base, edit(7), id("0b1")).shouldRefuse(Code.UNAVAILABLE, Reason.COMMIT_FAILED)
        } finally {
            manager.release()
        }
        fixture.failures().shouldBeEmpty()
        hanging.storageFailures.size shouldBe 2
        fixture.head() shouldBe base
        hanging.save(base, edit(7), id("0b1")).payload()["replayed"].booleanValue() shouldBe false
    }

    /** Loses the answer of the first commit, whether the database got it or not. */
    private class LostAnswer(
        private val delegate: PlatformTransactionManager,
        private val commits: Boolean,
    ) : PlatformTransactionManager by delegate {
        private var held: TransactionStatus? = null
        private var lost = false

        override fun commit(status: TransactionStatus) {
            if (lost) return delegate.commit(status)
            lost = true
            if (commits) delegate.commit(status) else held = status
            throw TransactionSystemException(CANARY)
        }

        fun release() = delegate.rollback(checkNotNull(held))
    }

    @Test
    fun `a failing notifier changes nothing about a committed save`() {
        val build = fixture.build().start()
        build.failSignal = true
        build.save(fixture.head(), edit(7)).payload()["replayed"].booleanValue() shouldBe false
        build.signals shouldBe listOf(fixture.head())
        build.provider
            .capture()
            ?.target
            ?.id shouldBe fixture.head()
        fixture.counts() shouldBe listOf(2, 1, 2)
    }

    @Test
    fun `a damaged history answers with a closed reason`() {
        val build = fixture.build(CommandFixture.releases(3)).start()
        val owner = SharedPostgres.ownerJdbc
        owner.update("DELETE FROM public.system_config_settings WHERE key = ? AND version = 2", DAYS) shouldBe 1
        build.server.values(fixture.request()).shouldRefuse(Code.UNAVAILABLE, Reason.VERSION_GAP, DAYS)
        build.repair(fixture.head(), reset()).shouldRefuse(Code.UNAVAILABLE, Reason.VERSION_GAP, DAYS)
    }

    @Test
    fun `a repair is judged by the engine without a store`() {
        val engine = EngineFixture()
        val head = engine.boot()
        val broken = checkNotNull(engine.store.state).withValues(head) { it - WINDOW }

        fun repair(vararg edits: ConfigurationEdit) = engine.engine.prepareRepair(broken, head.id, edits.toList())
        (repair(ConfigurationEdit.Reset(WINDOW)) as ConfigurationOutcome.Prepared)
            .snapshot.target.values
            .keys shouldBe head.values.keys
        (repair(ConfigurationEdit.Reset(LIMIT)) as ConfigurationOutcome.Refused).reason shouldBe Reason.NO_CHANGE
        engine.store.writes.size shouldBe 1
    }

    private fun ConfigurationState.withValues(
        head: ConfigurationRevision,
        change: (Map<String, JsonNode?>) -> Map<String, JsonNode?>,
    ): ConfigurationState {
        val revision =
            ConfigurationRevision(
                head.id,
                head.savedAt,
                head.installedCatalog,
                change(head.values),
                head.origins,
                head.minimumReaderVersion,
            )
        return ConfigurationState(false, head.id.generation, head.id.revision, NOW, true, revision)
    }
}
