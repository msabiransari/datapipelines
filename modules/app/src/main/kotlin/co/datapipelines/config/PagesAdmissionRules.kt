package co.datapipelines.config

import org.springframework.core.env.Environment

/** Enrollment pins are opaque before P3. Only their presence belongs in startup diagnostics. */
internal class PagesAdmissionRules(
    val mode: String? = null,
    private val present: Set<String> = emptySet(),
) {
    fun checkPagesAdmission(violations: MutableList<String>) {
        when (mode) {
            null, "stock" -> {
                if (present.isNotEmpty()) {
                    violations += "$MODE conflicts with configured enrollment pins: ${present.joinToString()}"
                }
            }

            "enrolled" -> {
                val missing = pins - present
                if (missing.isNotEmpty()) {
                    violations += "$MODE requires missing enrollment settings: ${missing.joinToString()}"
                }
            }

            else -> {
                violations += "$MODE must be stock or enrolled."
            }
        }
    }

    companion object {
        const val MODE = "DP_PAGES_ADMISSION_MODE"
        private val pins = listOf("installation-id", "witness-target", "enrollment-file").map { "datapipelines.pages.$it" }

        fun read(environment: Environment): PagesAdmissionRules {
            val present = pins.filterTo(mutableSetOf()) { !environment.getProperty(it).isNullOrBlank() }
            return PagesAdmissionRules(environment.getProperty(MODE), present)
        }
    }
}
