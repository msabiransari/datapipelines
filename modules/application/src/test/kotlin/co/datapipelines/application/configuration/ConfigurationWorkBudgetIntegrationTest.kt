package co.datapipelines.application.configuration

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.configurationstore.BoundedConfigurationStore
import co.datapipelines.application.configurationstore.ConfigurationWorkBudget
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessException
import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ConfigurationWorkBudgetIntegrationTest {
    private val fixture = CommandFixture(CommandTables())
    private val dataSource = SharedPostgres.dataSource()
    private val transactions = DataSourceTransactionManager(dataSource)
    private val build = fixture.build().start()

    /** How much of the budget is gone when each statement starts. */
    private var spent = Duration.ZERO
    private val budget = ConfigurationWorkBudget(dataSource, transactions) { spent.toNanos() }

    @Test
    fun `each statement gets the time that is left for its work and its locks`() {
        val seen = mutableListOf<List<String?>>()
        budget.run { jdbc ->
            listOf(Duration.ZERO, Duration.ofMillis(1_500), Duration.ofMillis(4_000)).forEach {
                spent = it
                seen +=
                    listOf("lock_timeout", "statement_timeout").map { limit ->
                        jdbc.queryForObject("SELECT current_setting(?)", String::class.java, limit)
                    }
            }
        }
        seen shouldContainExactly listOf(listOf("5s", "5s"), listOf("3500ms", "3500ms"), listOf("1s", "1s"))
    }

    @Test
    fun `a spent budget runs nothing more and undoes the work before it`() {
        spent = Duration.ZERO
        shouldThrow<QueryTimeoutException> {
            budget.run { jdbc ->
                jdbc.update("UPDATE public.system_config_state SET head_revision = head_revision")
                spent = ConfigurationWorkBudget.BUDGET
                jdbc.update("UPDATE public.system_config_state SET head_revision = head_revision")
            }
        }
        fixture.head().revision shouldBe 1
    }

    @Test
    fun `the limits end with the transaction`() {
        budget.run { it.queryForObject("SELECT 1", Int::class.java) }
        TransactionTemplate(transactions).execute {
            JdbcTemplate(dataSource)
                .queryForObject("SELECT current_setting('lock_timeout')", String::class.java)
        } shouldBe "0"
    }

    @Test
    fun `a held singleton ends the read within the budget and the next one succeeds`() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder =
            thread {
                TransactionTemplate(transactions).executeWithoutResult {
                    JdbcTemplate(dataSource)
                        .queryForList("SELECT 1 FROM public.system_config_state FOR UPDATE")
                    held.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
            }
        held.await(10, TimeUnit.SECONDS) shouldBe true
        val store = BoundedConfigurationStore(dataSource, transactions)
        val from = System.nanoTime()
        try {
            shouldThrow<DataAccessException> { store.withLockedState { it.readState() } }
        } finally {
            release.countDown()
        }
        Duration.ofNanos(System.nanoTime() - from).toMillis() shouldBeLessThan
            ConfigurationWorkBudget.BUDGET.plus(ConfigurationWorkBudget.SOCKET_GRACE).toMillis()
        holder.join()
        store.withLockedState { it.readState()?.head?.id } shouldBe
            build.provider
                .capture()
                ?.target
                ?.id
    }
}
