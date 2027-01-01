package co.datapipelines.application.pages

import co.datapipelines.pages.MeasurementDeployment
import co.datapipelines.pages.PageRenderer
import co.datapipelines.pages.StaticSelection
import co.datapipelines.pages.StaticSizeKey
import co.datapipelines.pages.StaticSizes
import java.sql.Connection

/** Recheck settled exposure and deployment eligibility in the participant transaction. */
interface MeasurementAdmission {
    fun capture(route: StaticSizeKey): StaticSelection?

    fun current(
        db: Connection,
        route: StaticSizeKey,
    ): StaticSelection?

    /** Own the continuity and workspace fences for publication, with no customer-side effect. */
    fun publish(
        key: StaticSizeKey,
        write: (Connection) -> Boolean,
    ): Boolean
}

/** P7 supplies scheduling, deployment admission, deadlines and retry. Pending measurements never render on discovery. */
class CanonicalSizeWorker(
    private val admission: MeasurementAdmission,
    private val deployment: MeasurementDeployment,
    private val renderer: PageRenderer,
) {
    /** Capture and release the snapshot before measuring. Re-open a short fenced writer for publication. */
    fun refresh(requested: StaticSizeKey): Boolean {
        val captured = admission.capture(requested) ?: return false
        val key = captured.key(deployment)
        if (key != requested) return false
        val measured = captured.measure(renderer, deployment)
        return admission.publish(key) { db ->
            StaticSizes(db).publish(key, deployment, measured, admission::current)
        }
    }
}
