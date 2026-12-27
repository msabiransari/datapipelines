package co.datapipelines.web.config

import org.springframework.core.env.Environment
import java.net.URI
import java.net.URISyntaxException

/**
 * Whether management sign-in requires an authenticator in this deployment (configuration.md §3.4, #1417).
 *
 * The one function that decides it. `app`'s `ConfigValidator` refuses a boot on [refusal], and
 * [ManagementMfaConfiguration] hands the same answer to the running application, so the two cannot disagree.
 * It reads configuration only: no request header, `Host` or client address reaches it, and the answer is
 * fixed for the life of the process.
 *
 * Fails closed: everything except a proven local case is [required].
 */
class ManagementMfaDecision private constructor(
    /** False only in the local case, and only when the setting does not ask for MFA. */
    val required: Boolean,
    /** Why this configuration must not start, or null. A refused configuration is always [required]. */
    val refusal: String?,
    /** The base URL's host and nothing else of it, or null when it is not a loopback URL. */
    val loopbackHost: String?,
) {
    companion object {
        /** configuration.md §3.4: `true`, `false`, or empty for the derived default. */
        const val KEY = "datapipelines.auth.mfa.required"
        const val ENV = "DATAPIPELINES_AUTH_MFA_REQUIRED"

        private const val BASE_URL_KEY = "datapipelines.auth.base-url"

        private const val CONDITIONS =
            "${DeploymentEnv.ENV_KEY} is '${DeploymentEnv.DEFAULT_ENV}', ${DeploymentEnv.POSTURE_KEY} is " +
                "'${DeploymentEnv.DEVELOPMENT}' and $BASE_URL_KEY is a loopback URL (host localhost, 127.0.0.0/8 or ::1)"

        /** Judges raw configuration text. [legacyEnv] is the deprecated spelling of [env] ([DeploymentEnv.LEGACY_ENV_KEY]). */
        fun of(
            env: String?,
            legacyEnv: String?,
            posture: String?,
            baseUrl: String?,
            setting: String?,
        ): ManagementMfaDecision {
            val host = loopbackHost(baseUrl)
            val effectiveEnv = DeploymentEnv.resolveEnv(env, legacyEnv)
            val localCase =
                effectiveEnv == DeploymentEnv.DEFAULT_ENV &&
                    DeploymentEnv.resolvePosture(posture, effectiveEnv) == DeploymentEnv.DEVELOPMENT &&
                    host != null
            val declared = setting?.trim().orEmpty()
            return when {
                declared.isEmpty() -> ManagementMfaDecision(!localCase, null, host)
                declared == "true" -> ManagementMfaDecision(true, null, host)
                declared != "false" -> ManagementMfaDecision(true, "$KEY must be true, false or empty (set $ENV); §7.", host)
                localCase -> ManagementMfaDecision(false, null, host)
                else -> ManagementMfaDecision(true, "$KEY=false is accepted only when $CONDITIONS; unset $ENV or set it to true; §7.", host)
            }
        }

        /** [of], reading the four values from the running application's configuration. */
        fun from(environment: Environment): ManagementMfaDecision =
            of(
                env = environment.getProperty(DeploymentEnv.ENV_KEY),
                legacyEnv = environment.getProperty(DeploymentEnv.LEGACY_ENV_KEY),
                posture = environment.getProperty(DeploymentEnv.POSTURE_KEY),
                baseUrl = environment.getProperty(BASE_URL_KEY),
                setting = environment.getProperty(KEY),
            )

        /** An IPv4 literal in 127.0.0.0/8: four plain decimal octets, so no name such as `127.example.com` matches. */
        private val LOOPBACK_IPV4 = Regex("""127(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}""")

        /**
         * The host of [baseUrl] when it is `localhost`, an IPv4 literal in 127.0.0.0/8 or `::1`; otherwise null.
         * An unset or unparsable URL, one that is not http(s) and one carrying user info are never loopback.
         * No name is resolved.
         */
        private fun loopbackHost(baseUrl: String?): String? {
            val uri =
                try {
                    URI(baseUrl?.trim().orEmpty())
                } catch (_: URISyntaxException) {
                    return null
                }
            val web = uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)
            if (!web || uri.rawUserInfo != null) return null
            return uri.host?.takeIf { it == "localhost" || it == "[::1]" || LOOPBACK_IPV4.matches(it) }
        }
    }
}
