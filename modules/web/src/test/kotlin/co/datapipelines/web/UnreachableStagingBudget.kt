package co.datapipelines.web

import co.datapipelines.staging.H2StagingProperties

/**
 * A staging memory budget this test JVM cannot reach (#1192), for a web test that runs real H2 staging and is not about
 * the budget.
 *
 * The product compares the used heap of the WHOLE JVM with the budget (staging.md §8.2), so under the default 1024 MB
 * such a test fails on whatever the classes before it in the same JVM keep alive. Used heap never exceeds the maximum
 * heap, so a budget above the maximum cannot be exceeded. The refusal itself is tested in the `staging` and `dag` modules.
 *
 * The budget is read twice on the way: by the staging engine ([properties]) and by the node runner after each staged write
 * (`stagingMaxMemoryMb` of the execution). A test gives BOTH of them [MEGABYTES].
 */
internal object UnreachableStagingBudget {
    private const val BYTES_PER_MB = 1024L * 1024L

    /** The JVM's maximum heap in megabytes, plus one. */
    val MEGABYTES: Long = Runtime.getRuntime().maxMemory() / BYTES_PER_MB + 1

    fun properties(): H2StagingProperties = H2StagingProperties(maxMemoryMb = MEGABYTES)
}
