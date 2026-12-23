package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAdmission
import co.datapipelines.application.configuration.ConfigurationAdmissionDecision
import co.datapipelines.scheduler.Admission
import co.datapipelines.scheduler.LaunchPermission

/** The part `/ready` gets from the managed settings, beside the lifecycle and the component probes. */
class ConfigurationReadiness(
    private val configuration: ConfigurationAdmissionDecision,
) {
    val admitted: Boolean get() = configuration.admission == ConfigurationAdmission.Normal
}

/** Says whether a scheduled run reads a managed setting while it is launched. No run of this build does. */
fun interface ManagedLaunch {
    fun needsManagedSettings(run: Admission): Boolean
}

/** Holds back the launches that need a managed setting while this process may not capture one. Every other launch goes on. */
class ManagedLaunches(
    private val configuration: ConfigurationAdmissionDecision,
    private val launches: List<ManagedLaunch>,
) : LaunchPermission {
    override fun permits(run: Admission): Boolean =
        configuration.admission == ConfigurationAdmission.Normal || launches.none { it.needsManagedSettings(run) }
}
