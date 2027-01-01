package co.datapipelines.config

import co.datapipelines.web.config.PagesProperties
import org.springframework.core.env.Environment

/** Always diagnose a stock conflict or missing pin before decoding any operator value. */
internal class PagesAdmissionRules(
    val mode: String? = null,
    private val present: Set<String> = emptySet(),
    private val invalid: Boolean = false,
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
                } else if (invalid) {
                    violations += "$MODE requires a canonical installation UUID, protected witness target and absolute enrollment path."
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
            val mode = environment.getProperty(MODE)
            val invalid =
                mode == "enrolled" && present.size == pins.size &&
                    runCatching {
                        PagesProperties(
                            installationId = environment.getProperty(pins[0]),
                            witnessTarget = environment.getProperty(pins[1]),
                            enrollmentFile = environment.getProperty(pins[2]),
                        ).enrollment()
                    }.isFailure
            return PagesAdmissionRules(mode, present, invalid)
        }
    }
}
