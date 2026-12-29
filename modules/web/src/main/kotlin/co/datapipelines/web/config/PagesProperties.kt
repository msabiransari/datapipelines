package co.datapipelines.web.config

import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.RenderRequest
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessTarget
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.core.env.Environment
import java.nio.file.Path
import java.util.UUID

/** Private design and sample budgets. Each byte limit applies to a different representation. */
@ConfigurationProperties(prefix = "datapipelines.pages")
data class PagesProperties(
    val maxComponents: Long = LimitSetting.MAX_COMPONENTS.ceiling,
    val maxBindings: Long = LimitSetting.MAX_BINDINGS.ceiling,
    val maxRows: Long = LimitSetting.MAX_ROWS.ceiling,
    val maxDesignBytes: Long = LimitSetting.MAX_DESIGN_BYTES.ceiling,
    val maxProjectedBytes: Long = LimitSetting.MAX_PROJECTED_BYTES.ceiling,
    val maxResponseBytes: Long = RenderRequest.MAX_RESPONSE_BYTES,
    val deadlineMs: Long = MAX_DEADLINE_MS,
    val connectionLimit: Long = MAX_CONNECTION_LIMIT,
    val installationId: String? = null,
    val witnessTarget: String? = null,
    val enrollmentFile: String? = null,
) {
    fun enrollment(): EnrollmentPins? {
        val pins = listOf(installationId, witnessTarget, enrollmentFile)
        if (pins.all { it.isNullOrBlank() }) return null
        require(pins.none { it.isNullOrBlank() })
        val id = UUID.fromString(installationId)
        require(id.toString() == installationId)
        val target = WitnessCoordinates.protectedTarget(WitnessCoordinates.document(checkNotNull(witnessTarget).toByteArray()))
        val file = Path.of(checkNotNull(enrollmentFile))
        require(file.isAbsolute && file.parent != null && file.normalize() == file && file.toString() == enrollmentFile)
        return EnrollmentPins(id, target, file)
    }

    override fun toString(): String = "PagesProperties"

    internal fun designLimits() =
        DesignLimits(
            maxComponents = maxComponents,
            maxBindings = maxBindings,
            maxRows = maxRows,
            maxDesignBytes = maxDesignBytes,
            maxProjectedBytes = maxProjectedBytes,
        )

    companion object {
        private const val MAX_DEADLINE_MS = 3000L
        const val MAX_CONNECTION_LIMIT = 24L
        private val ceilings =
            LimitSetting.entries.associate { it.key to it.ceiling } +
                mapOf(
                    "max-response-bytes" to RenderRequest.MAX_RESPONSE_BYTES,
                    "deadline-ms" to MAX_DEADLINE_MS,
                    "connection-limit" to MAX_CONNECTION_LIMIT,
                )

        /** App validates the raw keys before migration, including values that cannot bind to Long. */
        fun violations(environment: Environment): List<String> =
            ceilings.mapNotNull { (suffix, ceiling) ->
                val key = "datapipelines.pages.$suffix"
                val raw = environment.getProperty(key) ?: return@mapNotNull null
                val value = raw.toLongOrNull()
                if (value == null || value !in 1..ceiling) "$key must be an integer in 1..$ceiling." else null
            }
    }
}

/** Typed deployment coordinates. Only the operator can publish the enrollment file. */
class EnrollmentPins(
    val installation: UUID,
    val target: WitnessTarget,
    val file: Path,
)
