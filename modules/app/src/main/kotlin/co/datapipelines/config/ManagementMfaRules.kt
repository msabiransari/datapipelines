package co.datapipelines.config

import co.datapipelines.web.config.DeploymentEnv
import co.datapipelines.web.config.ManagementMfaDecision

/**
 * §3.4 / §7 (#1417) — `datapipelines.auth.mfa.required`. The decision itself is
 * [ManagementMfaDecision], which the running application reads too; this rule turns its refusal into a
 * startup violation and says once, at WARN, that sign-in runs without an authenticator.
 */
internal object ManagementMfaRules {
    fun decide(snapshot: ConfigSnapshot): ManagementMfaDecision =
        ManagementMfaDecision.of(
            env = snapshot.env,
            legacyEnv = snapshot.deploymentName,
            posture = snapshot.posture,
            baseUrl = snapshot.authBaseUrl,
            setting = snapshot.authMfaRequired,
        )

    fun checkManagementMfaRequired(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
        warnings: MutableList<String>,
    ) {
        val decision = decide(snapshot)
        decision.refusal?.let { violations += it }
        if (decision.required) return
        val env = DeploymentEnv.resolveEnv(snapshot.env, snapshot.deploymentName)
        // The host only: a base URL's path, query and user info never reach the log.
        warnings +=
            "event=config.mfa_not_required key=${ManagementMfaDecision.KEY} env=$env " +
            "posture=${DeploymentEnv.resolvePosture(snapshot.posture, env)} base_url_host=${decision.loopbackHost} " +
            "message=\"management sign-in does not ask for an authenticator on this local development app; " +
            "set ${ManagementMfaDecision.ENV}=true to require it (configuration.md §3.4)\""
    }
}
