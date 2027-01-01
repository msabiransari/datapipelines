package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationAdmission
import co.datapipelines.application.configuration.ConfigurationAnswer
import co.datapipelines.application.configuration.ConfigurationCaller
import co.datapipelines.application.configuration.ConfigurationCoordinator
import co.datapipelines.application.configuration.ConfigurationObservations
import co.datapipelines.application.configuration.ConfigurationParticipant
import co.datapipelines.application.configuration.ConfigurationRequest
import co.datapipelines.application.configuration.ConfigurationSnapshot
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationStatus
import co.datapipelines.application.configuration.ConfigurationUnavailableException
import co.datapipelines.application.configuration.InteractiveConfigurationAccess
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configurationstore.ConfigurationConnections
import co.datapipelines.web.configuration.ActivitySetting
import co.datapipelines.web.configuration.ActivityWindow
import co.datapipelines.web.configuration.ConfigurationFence
import co.datapipelines.web.configuration.ConfigurationHintPublisher
import co.datapipelines.web.configuration.ConfigurationReconciliationJob
import co.datapipelines.web.configuration.ConfigurationRefreshProperties
import co.datapipelines.web.configuration.ManagedLaunch
import co.datapipelines.web.configuration.ServerConfigurationCommands
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.zaxxer.hikari.HikariDataSource
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.support.GenericApplicationContext
import org.springframework.scheduling.config.FixedDelayTask
import org.springframework.scheduling.config.ScheduledTaskHolder
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier
import javax.sql.DataSource

/** What the fleet's participant prepares: a view that says which revision it was made from. */
internal data class FleetView(
    val revision: Long,
    val window: Int?,
)

/**
 * The seams and the commands of one fleet child. Everything it stands in front of stays the production object: the consumer of
 * the activity setting, the hint publisher, the connections of the refresh and the fence.
 */
internal class FleetControls(
    private val start: List<String>,
) {
    /** The preparation of a target, between its validation and its publication. */
    private val participant = FleetGate("participant")

    /** The reads that a wake-up asked for, before each touches the primary. */
    private val reads = FleetGate("reads")

    /** A page that has captured its window and has not counted yet. */
    private val overview = FleetGate("overview")

    /** The body of a launch that the scheduler's gate let in. */
    private val launch = FleetGate("launch")

    /** The work of a latch, before its first step. */
    private val fence = FleetGate("fence")
    private val help = FleetHelpControls(start)
    private val gates = (listOf(participant, reads, overview, launch, fence) + help.gates).associateBy { it.name }
    private val connections = FleetConnections { if (Thread.currentThread().name == READ_THREAD) reads.pass() }

    private val captured = ConcurrentHashMap<String, ConfigurationSnapshot>()
    private val launches = AtomicInteger()
    private val droppedHints = AtomicInteger()
    private lateinit var context: GenericApplicationContext

    @Volatile
    private var firstRead: ObjectNode? = null

    @Volatile
    private var hintsDropped = "hints-dropped" in start

    @Volatile
    private var altered: Int? = null

    @Volatile
    private var inactive = "inactive" in start

    init {
        if ("hold-first" in start) participant.hold()
        if ("fail-first" in start) participant.fail(true)
        if ("hold-reads" in start) reads.hold()
    }

    fun install(context: GenericApplicationContext) {
        this.context = context
        val window = { context.getBeanProvider(ActivityWindow::class.java).ifAvailable }
        FleetCatalog.entries.firstOrNull { it.option in start }?.let { catalog ->
            val registry = catalog.registry(window)
            installCatalog(registry, catalog.load(registry))
        }
        help.catalog(context, window)?.let { (registry, catalog) -> installCatalog(registry, catalog) }
        context.registerBean("fleetParticipant", ConfigurationParticipant::class.java, Supplier { FleetParticipant() })
        context.registerBean(
            "fleetHints",
            ConfigurationHintPublisher::class.java,
            Supplier {
                val real = context.getBean("configurationHintPublisher", ConfigurationHintPublisher::class.java)
                ConfigurationHintPublisher { if (hintsDropped) droppedHints.incrementAndGet() else real.publish(it) }
            },
            { it.isPrimary = true },
        )
        context.registerBean("fleetLaunch", ManagedLaunch::class.java, Supplier { managedLaunch() })
        context.beanFactory.addBeanPostProcessor(
            object : BeanPostProcessor {
                override fun postProcessAfterInitialization(
                    bean: Any,
                    beanName: String,
                ): Any =
                    when (bean) {
                        is ConfigurationConnections -> connections.gate(bean)
                        is ConfigurationFence -> heldFence(bean) { fence.pass() }
                        else -> help.decorate(bean, beanName)
                    }
            },
        )
    }

    private fun installCatalog(
        registry: SettingsAdapterRegistry,
        loaded: SettingsCatalog,
    ) {
        context.registerBean("fleetCatalog", SettingsCatalog::class.java, Supplier { loaded }, { it.isPrimary = true })
        context.registerBean("fleetAdapters", SettingsAdapterRegistry::class.java, Supplier { registry }, { it.isPrimary = true })
        context.registerBean("fleetWindow", ActivityWindow::class.java, Supplier { FleetWindow() }, { it.isPrimary = true })
        // Built as early as any bean can be, so it is the first consumer of the start.
        context.registerBean(
            "fleetFirstRead",
            ConfigurationFirstRead::class.java,
            Supplier {
                val snapshot = context.getBean(ConfigurationCoordinator::class.java).capture()
                firstRead = describe(snapshot)
                ConfigurationFirstRead(snapshot.target.id, snapshot.bound(ActivitySetting.KEY))
            },
        )
    }

    fun run(command: List<String>): JsonNode =
        arranged(command) ?: help.command(command, context) ?: scheduled(command) ?: answered(command)

    /** The commands that only arrange this server, or null for one that asks it something. */
    private fun arranged(command: List<String>): JsonNode? =
        when (command.first()) {
            "gates" -> gates()
            "hold", "release", "fail", "pass" -> moved(command)
            "alter" -> done { altered = command[1].toIntOrNull() }
            "inactive" -> done { inactive = command[1].toBoolean() }
            "drop-hints" -> done { hintsDropped = command[1].toBoolean() }
            "exhaust" -> done { connections.exhaust() }
            "refill" -> done { connections.refill() }
            "consumers" -> consumers()
            else -> null
        }

    /** Moves one gate and answers with where they all stand. */
    private fun moved(command: List<String>): JsonNode {
        val gate = gates.getValue(command[1])
        when (command.first()) {
            "hold" -> gate.hold()
            "release" -> gate.release()
            "fail" -> gate.fail(true)
            else -> gate.fail(false)
        }
        return gates()
    }

    private fun answered(command: List<String>): JsonNode =
        when (command.first()) {
            "tick" -> done { bean<ConfigurationReconciliationJob>().reconcile() }
            "capture" -> capture(command[1]) { bean<ConfigurationCoordinator>().capture() }
            "reference" -> capture(command[1]) { bean<ConfigurationCoordinator>().reference() }
            "held" -> describe(captured.getValue(command[1]))
            "state" -> state()
            "status" -> bean<ConfigurationStatus>().read()
            "save" -> save(command)
            "preview" -> answer(commands().preview(request(), listOf(command[1]), command[2].toByteArray()))
            "admit" -> admit()
            "timed" -> timed(command[1])
            "connection" -> connection(command[1])
            "mappings" -> mappings()
            else -> error("unknown_fleet_command")
        }

    /** Reads the active consumer beans independently so tests can compare `running_values` against them. */
    private fun consumers(): JsonNode {
        val out = JSON.createObjectNode()
        val props = bean<ConfigurationRefreshProperties>()
        val expectedTask = "${ConfigurationReconciliationJob::class.java.name}.reconcile"
        val scheduledSeconds =
            context
                .getBeansOfType(ScheduledTaskHolder::class.java)
                .values
                .flatMap { it.scheduledTasks }
                .map { it.task }
                .filterIsInstance<FixedDelayTask>()
                .singleOrNull { task -> task.runnable.toString() == expectedTask }
                ?.intervalDuration
                ?.seconds
        out.put("activity_in_use", context.getBeanProvider(ActivityWindow::class.java).ifAvailable?.inUse())
        out.put("reconcile_scheduled_seconds", scheduledSeconds)
        out.put("expiry_timings_seconds", props.timings.expiry.seconds)
        out.put("poll_seconds", props.pollSeconds)
        out.put("retention_timings_seconds", props.timings.retention.seconds)
        val execType = Class.forName("co.datapipelines.executor.ExecutorConfig")
        context.getBeanProvider(execType).ifAvailable?.let { exec ->
            val getters =
                mapOf(
                    "max_parallel_nodes" to "getMaxParallelNodes",
                    "max_concurrent_per_user" to "getMaxConcurrentExecutionsPerUser",
                    "max_concurrent_per_instance" to "getMaxConcurrentExecutionsPerInstance",
                    "node_query_timeout_seconds" to "getNodeQueryTimeoutSeconds",
                    "execution_timeout_seconds" to "getExecutionTimeoutSeconds",
                    "node_timeout_seconds" to "getNodeTimeoutSeconds",
                    "node_timeout_max_seconds" to "getNodeTimeoutMaxSeconds",
                    "node_query_timeout_max_seconds" to "getNodeQueryTimeoutMaxSeconds",
                    "cancel_grace_seconds" to "getCancelGraceSeconds",
                    "source_fetch_size" to "getSourceFetchSize",
                    "progress_write_interval_seconds" to "getProgressWriteIntervalSeconds",
                    "progress_sample_interval_seconds" to "getProgressSampleIntervalSeconds",
                    "heartbeat_seconds" to "getHeartbeatSeconds",
                    "lifecycle_write_timeout_seconds" to "getLifecycleWriteTimeoutSeconds",
                )
            for ((field, method) in getters) {
                out.put(field, (execType.getMethod(method).invoke(exec) as Number).toLong())
            }
        }
        return out
    }

    /** The commands that reach the scheduler's service of this process, whose types are not on the test classpath; null for any other. */
    private fun scheduled(command: List<String>): JsonNode? =
        when (command.first()) {
            "record-run" -> recordedRun(command[1], command[2])
            else -> null
        }

    /**
     * Records one manual run of the schedule [schedule] of [workspace] as the run route does (#1365): the real
     * `ScheduleService.runNow` bean of this process, reached by name like [admit] reaches the gate. The route stands behind the
     * door, which refuses every request once this process is latched; this channel does not. Answers with the id of the new run.
     */
    private fun recordedRun(
        workspace: String,
        schedule: String,
    ): JsonNode {
        val service = context.getBean(Class.forName("co.datapipelines.scheduler.ScheduleService"))
        val runNow =
            service.javaClass.getMethod(
                "runNow",
                UUID::class.java,
                UUID::class.java,
                UUID::class.java,
                String::class.java,
            )
        val written = runNow.invoke(service, UUID.fromString(workspace), UUID.fromString(schedule), ADMIN, null)
        val run = written.javaClass.getMethod("getValue").invoke(written)
        val id = run.javaClass.getMethod("getId").invoke(run)
        return JSON.createObjectNode().put("id", id.toString())
    }

    /** Every registered MVC (verb, pattern) of this process, as the role walk discovers them, with a concrete path for each. */
    private fun mappings(): JsonNode =
        JSON.createArrayNode().apply {
            EntryDiscovery.handlerMethods(context).forEach { entry ->
                entry.verbs.forEach { verb ->
                    addObject()
                        .put("method", verb)
                        .put("pattern", entry.pattern)
                        .put("path", EntryDiscovery.concretePath(entry.pattern))
                        .put("public", entry.public)
                }
            }
        }

    /** One work of the refresh through its real bean, on the monotonic clock of this process. */
    private fun timed(work: String): JsonNode {
        val generation =
            requireNotNull(bean<ConfigurationSnapshotProvider>().capture())
                .target.id.generation
        val from = System.nanoTime()
        val failure =
            runCatching {
                when (work) {
                    "reconcile" -> bean<ConfigurationCoordinator>().reconcile()
                    "status" -> bean<ConfigurationStatus>().read()
                    "prune" -> bean<ConfigurationObservations>().prune(generation)
                    else -> error("unknown_fleet_work")
                }
            }.exceptionOrNull()
        val millis = Duration.ofNanos(System.nanoTime() - from).toMillis()
        return JSON.createObjectNode().put("millis", millis).put("failure", failure?.javaClass?.simpleName)
    }

    /**
     * A new connection of the metadata pool that Boot made, or of the refresh's own, and the read limits the metadata pool was
     * given in its URL and as a driver property. Neither the URL nor a credential leaves the process.
     */
    private fun connection(pool: String): JsonNode {
        val metadata = context.getBean("dataSource", DataSource::class.java).unwrap(HikariDataSource::class.java)
        val opened = firstConnection(if (pool == "primary") metadata else connections.pool())
        val inUrl =
            metadata.jdbcUrl
                .substringAfter('?', "")
                .split('&')
                .lastOrNull { it.startsWith("$SOCKET=") }
        return JSON
            .valueToTree<ObjectNode>(opened)
            .put("url_limit", inUrl?.substringAfter('='))
            .put("property_limit", metadata.dataSourceProperties.getProperty(SOCKET))
    }

    private fun done(change: () -> Unit): JsonNode = JSON.createObjectNode().put("done", true).also { change() }

    /** Asks no bean, so it also answers while the start is held. */
    private fun gates(): ObjectNode {
        val answer = JSON.createObjectNode()
        gates.values.forEach { answer.put(it.name, it.holding) }
        answer.set<JsonNode>("first_read", firstRead)
        return answer.put("dropped_hints", droppedHints.get()).put("launches", launches.get())
    }

    private fun state(): JsonNode {
        val admission = bean<ConfigurationCoordinator>().admission
        val reason = (admission as? ConfigurationAdmission.Degraded)?.reason ?: (admission as? ConfigurationAdmission.Latched)?.reason
        val answer = JSON.createObjectNode().put("admission", admission.javaClass.simpleName.lowercase()).put("reason", reason?.wire)
        answer.setAll<ObjectNode>(describe(requireNotNull(bean<ConfigurationSnapshotProvider>().capture())))
        answer.put("in_use", context.getBeanProvider(ActivityWindow::class.java).ifAvailable?.inUse())
        val scheduler = scheduler()
        for (property in listOf("isOpen", "isFenced")) {
            answer.put(property, scheduler.javaClass.getMethod(property).invoke(scheduler) as Boolean)
        }
        return answer
    }

    private fun capture(
        name: String,
        source: () -> ConfigurationSnapshot,
    ): JsonNode =
        try {
            describe(source().also { captured[name] = it })
        } catch (refused: ConfigurationUnavailableException) {
            JSON.createObjectNode().put("refused", refused.reason.wire)
        }

    /** The value and the prepared view of one capture. They must always name the same revision. */
    private fun describe(snapshot: ConfigurationSnapshot): ObjectNode {
        val view = snapshot.view(VIEW) as? FleetView
        val answer =
            JSON.createObjectNode().put(
                "generation",
                snapshot.target.id.generation
                    .toString(),
            )
        answer.put("revision", snapshot.target.id.revision).put("window", snapshot.bound(ActivitySetting.KEY) as Int?)
        return answer.put("view_revision", view?.revision).put("view_window", view?.window)
    }

    private fun save(command: List<String>): JsonNode =
        answer(commands().save(request(), listOf(command[1]), command[2], command[3].toByteArray()))

    private fun answer(result: ConfigurationAnswer): JsonNode =
        when (result) {
            is ConfigurationAnswer.Given -> result.payload
            is ConfigurationAnswer.Refused -> JSON.createObjectNode().put("refused", result.refusal.reason.wire)
        }

    private fun commands() = bean<ServerConfigurationCommands>().over(InteractiveConfigurationAccess { it == ADMIN })

    private fun request() = ConfigurationRequest(ConfigurationCaller.Session(ADMIN), UUID.randomUUID())

    /** One launch through the scheduler's own gate. Its body counts itself, and can be held inside the gate. */
    private fun admit(): JsonNode {
        val body = {
            launches.incrementAndGet()
            launch.pass()
            true
        }
        val scheduler = scheduler()
        val admitted = scheduler.javaClass.getMethod("admit", Function0::class.java).invoke(scheduler, body)
        return gates().put("admitted", admitted == true)
    }

    private fun scheduler(): Any = context.getBean(Class.forName("co.datapipelines.scheduler.SchedulerAdmission"))

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    /** A run whose parameters name [MANAGED_RUN] reads a managed setting. The scheduler's types are not on the test classpath. */
    private fun managedLaunch(): ManagedLaunch {
        val type = ManagedLaunch::class.java
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when (method.name) {
                "needsManagedSettings" -> MANAGED_RUN in args.first().toString()
                "equals" -> proxy === args.first()
                "hashCode" -> System.identityHashCode(proxy)
                else -> "fleet-launch"
            }
        } as ManagedLaunch
    }

    private inner class FleetParticipant : ConfigurationParticipant {
        override val id = VIEW

        override fun prepare(candidate: ConfigurationSnapshot): Any {
            participant.pass()
            return FleetView(candidate.target.id.revision, candidate.bound(ActivitySetting.KEY) as Int?)
        }
    }

    /** The real consumer, which a test can make serve another value than the one published, or nothing. */
    private inner class FleetWindow : ActivityWindow {
        private val real by lazy { context.getBean("activityWindow", ActivityWindow::class.java) }

        override fun activeDays(): Int = (altered ?: real.activeDays()).also { overview.pass() }

        override fun inUse(): Int? = if (inactive) null else altered ?: real.inUse()
    }

    companion object {
        /** The workspace admin whom [FleetInstallation] seeds. */
        val ADMIN: UUID = UUID.fromString("00000000-0000-4000-8000-000000001363")
        const val MANAGED_RUN = "fleet_managed_run"
        private const val VIEW = "fleet"
        private const val READ_THREAD = "dp-configuration"
        private const val SOCKET = "socketTimeout"
        private val JSON = ObjectMapper()
    }
}
