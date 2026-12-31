package co.datapipelines.application.configuration

/**
 * The closed production allowlist of 19 reviewed version-1 settings for `GET status` `running_values` (#1430).
 * All other shipped settings fail closed to `masked` without invoking any reader.
 */
object ProductionRunningValues {
    const val ACTIVITY_KEY = "datapipelines.ui.actively-developed-days"

    const val RECONCILE_SECONDS = "datapipelines.configuration.reconcile-seconds"
    const val EXPIRY_SECONDS = "datapipelines.configuration.expiry-seconds"
    const val POLL_SECONDS = "datapipelines.configuration.poll-seconds"
    const val RETENTION_SECONDS = "datapipelines.configuration.retention-seconds"

    const val MAX_PARALLEL_NODES = "datapipelines.executor.max-parallel-nodes"
    const val MAX_CONCURRENT_PER_USER = "datapipelines.executor.max-concurrent-executions-per-user"
    const val MAX_CONCURRENT_PER_INSTANCE = "datapipelines.executor.max-concurrent-executions-per-instance"
    const val NODE_QUERY_TIMEOUT_SECONDS = "datapipelines.executor.node-query-timeout-seconds"
    const val EXECUTION_TIMEOUT_SECONDS = "datapipelines.executor.execution-timeout-seconds"
    const val NODE_TIMEOUT_SECONDS = "datapipelines.executor.node-timeout-seconds"
    const val NODE_TIMEOUT_MAX_SECONDS = "datapipelines.executor.node-timeout-max-seconds"
    const val NODE_QUERY_TIMEOUT_MAX_SECONDS = "datapipelines.executor.node-query-timeout-max-seconds"
    const val CANCEL_GRACE_SECONDS = "datapipelines.executor.cancel-grace-seconds"
    const val SOURCE_FETCH_SIZE = "datapipelines.executor.source-fetch-size"
    const val PROGRESS_WRITE_INTERVAL_SECONDS = "datapipelines.executor.progress-write-interval-seconds"
    const val PROGRESS_SAMPLE_INTERVAL_SECONDS = "datapipelines.executor.progress-sample-interval-seconds"
    const val HEARTBEAT_SECONDS = "datapipelines.executor.heartbeat-seconds"
    const val LIFECYCLE_WRITE_TIMEOUT_SECONDS = "datapipelines.executor.lifecycle-write-timeout-seconds"

    /** One reviewed production approval before its web-side reader is bound. */
    data class Spec(
        val key: String,
        val identity: ReviewedSettingIdentity,
        val decision: RunningValueDecision,
        val reason: String,
        val originProof: OriginProof,
    )

    private val DEPLOYMENT_SECONDS_INT =
        ReviewedSettingIdentity(1, SettingType.INTEGER, "seconds", SettingOwner.DEPLOYMENT, ChangeVia.DEPLOYMENT)
    private val DEPLOYMENT_SECONDS_DURATION =
        ReviewedSettingIdentity(1, SettingType.DURATION, "seconds", SettingOwner.DEPLOYMENT, ChangeVia.DEPLOYMENT)
    private val DEPLOYMENT_UNITLESS_INT =
        ReviewedSettingIdentity(1, SettingType.INTEGER, null, SettingOwner.DEPLOYMENT, ChangeVia.DEPLOYMENT)

    val SPECS: List<Spec> =
        listOf(
            Spec(
                key = ACTIVITY_KEY,
                identity = ReviewedSettingIdentity(1, SettingType.INTEGER, "days", SettingOwner.DATABASE, ChangeVia.CONFIGURATION),
                decision = RunningValueDecision.VALUE,
                reason = "Non-secret managed UI activity window read back from the serving boot's applied database observation",
                originProof = OriginProof.MANAGED_PROVENANCE,
            ),
            configTimer(RECONCILE_SECONDS, "Non-secret configuration reconciliation cadence in seconds from active scheduler"),
            configTimer(EXPIRY_SECONDS, "Non-secret configuration observation expiry window in seconds from active timings"),
            configTimer(POLL_SECONDS, "Non-secret configuration editor poll interval in seconds matching status.poll_seconds"),
            configTimer(RETENTION_SECONDS, "Non-secret configuration observation retention window in seconds from active timings"),
            executorInt(MAX_PARALLEL_NODES, "Non-secret per-execution parallel node concurrency policy from ExecutorConfig"),
            executorInt(MAX_CONCURRENT_PER_USER, "Non-secret per-user concurrent execution policy from ExecutorConfig"),
            executorInt(
                MAX_CONCURRENT_PER_INSTANCE,
                "Non-secret per-instance concurrent execution policy from ExecutorConfig (accounts for deprecated global alias)",
            ),
            executorDuration(NODE_QUERY_TIMEOUT_SECONDS, "Non-secret default node SQL query timeout in seconds from ExecutorConfig"),
            executorDuration(EXECUTION_TIMEOUT_SECONDS, "Non-secret execution wall-clock timeout in seconds from ExecutorConfig"),
            executorDuration(NODE_TIMEOUT_SECONDS, "Non-secret per-node wall-clock timeout in seconds from ExecutorConfig"),
            executorDuration(NODE_TIMEOUT_MAX_SECONDS, "Non-secret maximum node wall-clock timeout ceiling in seconds from ExecutorConfig"),
            executorDuration(
                NODE_QUERY_TIMEOUT_MAX_SECONDS,
                "Non-secret maximum node SQL query timeout ceiling in seconds from ExecutorConfig",
            ),
            executorDuration(CANCEL_GRACE_SECONDS, "Non-secret cancellation grace period in seconds from ExecutorConfig"),
            executorInt(SOURCE_FETCH_SIZE, "Non-secret JDBC source cursor fetch size from ExecutorConfig"),
            executorDuration(
                PROGRESS_WRITE_INTERVAL_SECONDS,
                "Non-secret progress write throttle interval in seconds from ExecutorConfig",
            ),
            executorDuration(
                PROGRESS_SAMPLE_INTERVAL_SECONDS,
                "Non-secret progress sample throttle interval in seconds from ExecutorConfig",
            ),
            executorDuration(HEARTBEAT_SECONDS, "Non-secret execution heartbeat interval in seconds from ExecutorConfig"),
            executorDuration(
                LIFECYCLE_WRITE_TIMEOUT_SECONDS,
                "Non-secret lifecycle write timeout in seconds from ExecutorConfig",
            ),
        )

    val KEYS: Set<String> = SPECS.mapTo(linkedSetOf()) { it.key }

    val DEPLOYMENT_KEYS: Set<String> =
        SPECS.filter { it.identity.owner == SettingOwner.DEPLOYMENT }.mapTo(linkedSetOf()) { it.key }

    /** Binds the 18 web-side deployment readers to the closed 19-key production allowlist. */
    fun bind(deploymentReaders: Map<String, RunningValueReader>): RunningValueRegistry {
        val missing = DEPLOYMENT_KEYS - deploymentReaders.keys
        val extra = deploymentReaders.keys - DEPLOYMENT_KEYS
        require(missing.isEmpty() && extra.isEmpty()) {
            "deployment readers mismatch: missing=${missing.sorted()}, extra=${extra.sorted()}"
        }
        return RunningValueRegistry(
            SPECS.map { spec ->
                RunningValueApproval(
                    key = spec.key,
                    identity = spec.identity,
                    decision = spec.decision,
                    reason = spec.reason,
                    originProof = spec.originProof,
                    reader = deploymentReaders[spec.key],
                )
            },
        )
    }

    /**
     * Build-time admission check for tests only. Never invoked during catalog loading, bean creation or activation.
     * Verifies every production managed adapter has an explicit display review and every approval matches [catalog].
     */
    fun verifyAdmission(
        catalog: SettingsCatalog,
        adapters: SettingsAdapterRegistry,
        registry: RunningValueRegistry,
    ): List<String> {
        val problems = mutableListOf<String>()
        adapters.settingIds.sorted().forEach { id ->
            if (registry.find(id) == null) {
                problems += "production managed adapter '$id' lacks an explicit display review in RunningValueRegistry"
            }
        }
        registry.entries.sortedBy { it.key }.forEach { approval ->
            val installed = catalog.find(approval.key)
            when {
                installed == null -> problems += "approved running value '${approval.key}' is absent from the packaged catalog"
                RunningValueRegistry.isVetoed(installed) -> problems += "approved running value '${approval.key}' is vetoed by policy"
                !approval.identity.matches(installed) -> problems += "approved running value '${approval.key}' drifted from catalog"
            }
        }
        return problems
    }

    private fun configTimer(
        key: String,
        reason: String,
    ): Spec = Spec(key, DEPLOYMENT_SECONDS_INT, RunningValueDecision.VALUE, reason, OriginProof.STARTUP_BINDING)

    private fun executorInt(
        key: String,
        reason: String,
    ): Spec = Spec(key, DEPLOYMENT_UNITLESS_INT, RunningValueDecision.VALUE, reason, OriginProof.STARTUP_BINDING)

    private fun executorDuration(
        key: String,
        reason: String,
    ): Spec = Spec(key, DEPLOYMENT_SECONDS_DURATION, RunningValueDecision.VALUE, reason, OriginProof.STARTUP_BINDING)
}
