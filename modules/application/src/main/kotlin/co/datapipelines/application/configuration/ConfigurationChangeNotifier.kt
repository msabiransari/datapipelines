package co.datapipelines.application.configuration

import java.util.UUID

/**
 * Tells other processes that a newer target was committed. Called once after the commit with the identity alone. The hint may
 * be lost: a reader finds the new head in the database, so a failed delivery never reverses the commit.
 */
fun interface ConfigurationChangeNotifier {
    fun committed(
        generation: UUID,
        revision: Long,
    )

    companion object {
        /** For a build that has no transport to other processes. */
        val NONE = ConfigurationChangeNotifier { _, _ -> }
    }
}
