package co.datapipelines.pages.store

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class ObserverScenarios(
    private val recovery: RecoveryRig,
) {
    private val rig = recovery.rig
    private val coordinator = rig.permits
    private val source = rig.contentSource

    fun terminate() {
        rig.enroll()
        val child = recovery.custodian
        val signalled = CountDownLatch(1)
        val committed = CountDownLatch(1)
        child.afterObserverCommit = {
            committed.countDown()
            check(signalled.await(30, TimeUnit.SECONDS))
            child.awaitExitDuringReply()
        }
        child.start()
        check(committed.await(30, TimeUnit.SECONDS)) { child.log }
        child.awaitActive()
        listOf(source, rig.metadataSource).sumOf { id ->
            coordinator.read(id).activeGrants.count { it.incarnationId.startsWith(CommandBroker.OBSERVER) }
        } shouldBe 1
        signalled.countDown()
        child.stop()
        listOf(source, rig.metadataSource).forEach { id ->
            coordinator.read(id).activeGrants.count { it.incarnationId.startsWith(CommandBroker.OBSERVER) } shouldBe 0
        }
        listOf(rig::admin, MatrixMetadataDb::adminConnection).forEach { connect ->
            connect().use {
                it.single("SELECT count(*) FROM pg_stat_activity WHERE application_name SIMILAR TO 'dp-pages-(wal|cli)-%'") shouldBe "0"
            }
        }
    }

    fun uncertainReply() {
        rig.enroll()
        val child = recovery.custodian
        child.afterObserverCommit = { throw StoreRefusal(StoreFailure.UNAVAILABLE) }
        recovery.receiver(child.socket).use { receiver ->
            val deadline = OperationDeadline(Duration.ofSeconds(30))
            receiver.prepare(recovery.archive, deadline)
            receiver.start()
            child.await("attached sender") { MatrixMetadataDb.adminConnection().use { child.slot(it)?.active == true } }
            shouldThrow<StoreRefusal> { receiver.cycle(recovery.archive, deadline) }
            coordinator.read(rig.metadataSource).activeGrants.none { it.kind == PermitKind.CLI } shouldBe true
        }
    }

    fun rollback() {
        rig.enroll()
        val sources = listOf(source, rig.metadataSource).sorted()
        val first = sources.first()
        val last = sources.last()
        val broker = CommandBroker(coordinator, DrainProbe(mapOf("DP_PAGES_DRAIN_PROBE_HOST" to "localhost")))
        val targets = sources.map { mapOf("target" to checkNotNull(coordinator.read(it).reservation).allowedAliases.first()) }
        val held = coordinator.acquireCli(last, UUID.randomUUID(), "operator")
        val observer = coordinator.acquireCli(last, UUID.randomUUID(), "${CommandBroker.OBSERVER}busy")
        val message =
            mapOf(
                "action" to "acquire-command",
                "operation_id" to UUID.randomUUID().toString(),
                "incarnation_id" to "backup",
                "kind" to PermitKind.STREAMED_BASE.name,
                "targets" to targets,
            )
        broker.handle(message)["status"] shouldBe "busy"
        coordinator.read(first).activeGrants shouldBe emptyList()
        coordinator.read(last).activeGrants.toSet() shouldBe setOf(held, observer)
    }

    fun restart() {
        rig.enroll()
        val pg = MatrixContentDb.container
        val probe =
            DrainProbe(
                mapOf(
                    "DP_PAGES_DRAIN_PROBE_HOST" to pg.host,
                    "DP_PAGES_DRAIN_PROBE_PORT" to pg.firstMappedPort.toString(),
                    "DP_PAGES_DRAIN_PROBE_DB" to pg.databaseName,
                    "DP_PAGES_DRAIN_PROBE_USER" to pg.username,
                    "DP_PAGES_DRAIN_PROBE_PASSWORD" to pg.password,
                ),
            )
        val first = successor(probe)
        val orphan = orphan(first)
        val other = coordinator.acquireCli(source, UUID.randomUUID(), "cli-other")
        val charged = setOf(first, orphan, other)
        rig.admin().use { db ->
            db.createStatement().use { it.execute("SET application_name = 'dp-pages-cli-${orphan.operationId}'") }
            db.single("SELECT count(*) FROM pg_stat_activity WHERE application_name = 'dp-pages-wal-${first.operationId}'") shouldBe "0"
            shouldThrow<StoreRefusal> { successor(probe) }.envelope() shouldBe """{"code":"page.unavailable"}"""
            active() shouldBe charged
        }
        shouldThrow<StoreRefusal> { successor(DrainProbe(emptyMap())) }.envelope() shouldBe """{"code":"page.unavailable"}"""
        active() shouldBe charged
        val second = successor(probe)
        active() shouldBe setOf(second, other)
        coordinator.release(source, other.grantId) shouldBe true
        orphan(second)
        orphan(second)
        val third = successor(probe)
        active() shouldBe setOf(third)
        verifyConcurrentObserver(third, probe)
        val operators = List(2) { coordinator.acquireCli(source, UUID.randomUUID(), "operator-$it") }
        active() shouldBe operators.toSet() + third
    }

    private fun verifyConcurrentObserver(
        third: PermitGrant,
        probe: DrainProbe,
    ) {
        var late: PermitGrant? = null
        shouldThrow<StoreRefusal> {
            coordinator.acquireReceiver(
                source,
                UUID.randomUUID(),
                "host",
                "racing",
                predecessorTerminated = {
                    late = orphan(it)
                    true
                },
                verifySenderDrained = { probe.drained(it, DrainProbe.RECEIVER_TAG) },
            )
        }
        active() shouldBe setOf(third, checkNotNull(late))
        coordinator.release(source, checkNotNull(late).grantId) shouldBe true
    }

    private fun active() = coordinator.read(source).activeGrants.toSet()

    private fun orphan(receiver: PermitGrant): PermitGrant {
        val op = UUID.randomUUID()
        return coordinator.acquireCli(source, op, "${CommandBroker.OBSERVER}${receiver.operationId}-$op")
    }

    private fun successor(probe: DrainProbe): PermitGrant {
        val start = UUID.randomUUID()
        val runtime =
            object : ReceiverRuntime {
                override fun current() = ReceiverStart("host", start.toString())

                override fun ended(
                    prior: PermitGrant,
                    current: ReceiverStart,
                ) = prior.containerId != current.containerId
            }
        return ReceiverGrants(coordinator, runtime, probe).grant(mapOf("system_identifier" to source, "start_uuid" to start.toString()))
    }
}
