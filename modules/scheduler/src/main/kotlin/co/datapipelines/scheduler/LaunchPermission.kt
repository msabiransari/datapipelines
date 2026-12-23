package co.datapipelines.scheduler

/**
 * Whether one launch may go ahead now. The deployment answers for what this module does not know, such as a value the run needs
 * and the process may not serve at the moment. It is asked before capacity and before the claim, so a run held back stays
 * `queued`; the lateness window still ends it.
 */
fun interface LaunchPermission {
    fun permits(run: Admission): Boolean

    companion object {
        val ALWAYS = LaunchPermission { true }
    }
}
