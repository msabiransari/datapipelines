package co.datapipelines.authorization

import java.util.UUID

/**
 * Whether #1254 registered a managed onboarding for one client and audience. Only then may a verified person without a
 * usable account get a session at all, and that session carries nothing but the way into that onboarding (#1239 §A.2).
 */
fun interface ManagedOnboardingRegistration {
    fun isRegistered(
        clientId: UUID,
        audience: String,
    ): Boolean

    companion object {
        /** The default: nobody is onboarded, so an identity without a link is refused. */
        val NONE = ManagedOnboardingRegistration { _, _ -> false }
    }
}
