package co.datapipelines.application.configuration

/**
 * Prepares one immutable view of a validated target. The view is published with the target through the one reference of the
 * provider, so no reader ever sees the values of one revision beside the view of another.
 */
interface ConfigurationParticipant {
    /** The name a reader passes to [ConfigurationSnapshot.view]. */
    val id: String

    /** Builds the view and changes nothing a reader can see. A failure keeps the whole former target in use. */
    fun prepare(candidate: ConfigurationSnapshot): Any
}
