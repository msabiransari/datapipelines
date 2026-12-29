package co.datapipelines.pages.store

import java.lang.management.ManagementFactory

/**
 * Most operator commands run here as the installed program, in a JVM of their own. That JVM gets this JVM's own Kover agent,
 * so the lines it executes count towards the module's coverage; the agent appends to the shared report under a file lock.
 * Empty when this JVM has no agent, as with `-Pkover.off`.
 */
internal object ChildCoverage {
    val options: List<String> =
        ManagementFactory.getRuntimeMXBean().inputArguments.filter { it.startsWith("-javaagent:") && "kover-jvm-agent" in it }
}
