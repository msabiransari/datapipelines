package co.datapipelines.application.transition

import co.datapipelines.application.SharedPostgres
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionOutcome
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import java.util.function.Supplier

/** What a domain adapter writes when it activates a graph: through Spring's own transaction manager or not at all. */
internal open class ProbeGraphStore(
    jdbc: NamedParameterJdbcTemplate,
) {
    private val jdbc: NamedParameterJdbcTemplate = jdbc

    @Transactional("metadataTransactionManager")
    open fun activate() {
        write(jdbc)
    }

    companion object {
        fun write(jdbc: NamedParameterJdbcTemplate) {
            jdbc.update(
                "INSERT INTO applier_probe (pid, xid) VALUES (pg_backend_pid(), pg_current_xact_id()::xid::text)",
                emptyMap<String, Any>(),
            )
        }
    }
}

/**
 * #1286 D2: the worker finalizes on its own pool. Its adapters know only the request-side DataSource, yet their work is
 * one transaction with the fence and the transition row, and the request pool lends nothing during a tick.
 */
internal object WorkerTransactionScenarios {
    fun nothingSurvivesARefusal() {
        val outcomes: Map<String, Pair<String, (TransitionFixture) -> Unit>> =
            mapOf(
                "unavailable" to ("pending" to { f -> f.applier.mode = "unavailable" }),
                "throws" to ("pending" to { f -> f.applier.mode = "throws" }),
                "changed" to ("failed" to { f -> f.applier.mode = "changed" }),
                "reopen refused" to ("failed" to { f -> f.applier.reopenByAction[TransitionAction.CONTEXT_SWITCH] = foreign() }),
                "provision refused" to ("failed" to { f -> f.applier.provision.set(foreign()) }),
            )
        for (proxied in listOf(false, true)) {
            for ((case, expected) in outcomes) {
                withProbe(proxied) { f, _ ->
                    withClue("$case, through ${if (proxied) "a transactional bean" else "the template"}") {
                        expected.second(f)
                        tickOnce(f)
                        f.count("write_transitions", "state = '${expected.first}'") shouldBe 1
                        f.count("applier_probe") shouldBe 0
                        f.fence(TransitionFixture.sessionFence())["closed"] shouldBe true
                    }
                }
            }
        }
    }

    fun everythingCommitsTogether() {
        for (proxied in listOf(false, true)) {
            withProbe(proxied) { f, seen ->
                f.eligibility.onRecheck = {
                    seen +=
                        f.jdbc.queryForObject(
                            "SELECT pg_backend_pid() || '/' || pg_current_xact_id()::xid::text",
                            emptyMap<String, Any>(),
                            String::class.java,
                        )!!
                }
                tickOnce(f)
                f.count("write_transitions", "state = 'completed'") shouldBe 1
                f.fence(TransitionFixture.sessionFence())["closed"] shouldBe false
                val written =
                    SharedPostgres.ownerJdbc.queryForObject("SELECT pid || '/' || xid FROM applier_probe", String::class.java)
                seen shouldBe listOf(written)
                // One writing (sub)transaction: the savepoint's id stamps the adapter's row, the reopened fence and the
                // completed transition alike, so they can only commit together.
                SharedPostgres.ownerJdbc
                    .queryForList(
                        "SELECT xmin::text FROM applier_probe UNION ALL SELECT xmin::text FROM write_transitions " +
                            "UNION ALL SELECT xmin::text FROM write_fences WHERE fence_key = ?",
                        String::class.java,
                        f.digests.fenceKey(TransitionFixture.sessionFence()).bytes(),
                    ).let {
                        it.size shouldBe 3
                        it.toSet().size shouldBe 1
                    }
            }
        }
    }

    private fun foreign(): Set<FenceTarget> = setOf(TransitionFixture.sessionFence(UUID.randomUUID()))

    /** Finalizes the one pending switch on the worker; its decision is already committed at the writer. */
    private fun tickOnce(f: TransitionFixture) {
        f.dataSource.leases.set(0)
        val tick = f.runtime.tick()
        tick.committed shouldBe 1
        tick.failed shouldBe 0
        f.dataSource.leases.get() shouldBe 0
    }

    private fun withProbe(
        proxied: Boolean,
        block: (TransitionFixture, MutableList<String>) -> Unit,
    ) {
        val owner = SharedPostgres.ownerJdbc
        owner.execute("CREATE TABLE applier_probe (pid integer NOT NULL, xid text NOT NULL)")
        owner.execute("GRANT SELECT, INSERT ON applier_probe TO PUBLIC")
        try {
            onCleanFixture({ TransitionFixture(workerDataSource = SharedPostgres.dataSource()) }) { f ->
                graphContext(f).use { context ->
                    val graph = context.getBean(ProbeGraphStore::class.java)
                    f.applier.onApply = { if (proxied) graph.activate() else ProbeGraphStore.write(f.jdbc) }
                    f.admit("w-1")
                    f.transitions.begin(f.switchCommand(), f.browser()).shouldBeInstanceOf<TransitionOutcome.Pending>()
                    f.writer.commit(f.lastDecision("w-1"))
                    f.expediteAll()
                    block(f, mutableListOf())
                }
            }
        } finally {
            owner.execute("DROP TABLE applier_probe")
        }
    }

    private fun graphContext(f: TransitionFixture) =
        AnnotationConfigApplicationContext().apply {
            register(TransitionFixture.TxConfig::class.java)
            registerBean("metadataTransactionManager", PlatformTransactionManager::class.java, Supplier { f.txManager })
            registerBean(ProbeGraphStore::class.java, Supplier { ProbeGraphStore(f.jdbc) })
            refresh()
        }
}
