package co.datapipelines.styles

import java.security.MessageDigest
import java.util.Base64

/** A page design's theme preset (DP Pages behavior record §4 "Layout and theme"). [wire] is the stored value. */
enum class ThemePreset(
    val wire: String,
) {
    LIGHT("light"),
    DARK("dark"),
    ;

    companion object {
        /** The preset stored as [wire], or null for any other value. */
        fun fromWire(wire: String): ThemePreset? = entries.firstOrNull { it.wire == wire }
    }
}

/** A page design's accent. A design that omits the accent gets [DEFAULT]. */
enum class ThemeAccent(
    val wire: String,
) {
    OCEAN("ocean"),
    NEUTRAL("neutral"),
    ;

    companion object {
        /** The accent a design without one gets. */
        val DEFAULT: ThemeAccent = NEUTRAL

        /** The accent stored as [wire], or null for any other value. */
        fun fromWire(wire: String): ThemeAccent? = entries.firstOrNull { it.wire == wire }
    }
}

/** One of the four bundled themes. */
data class Theme(
    val preset: ThemePreset,
    val accent: ThemeAccent = ThemeAccent.DEFAULT,
)

/**
 * One packaged stylesheet: its exact UTF-8 [bytes] and the CSP hash source of those bytes. An inline `style` element
 * carries the sheet unmodified, so [hashSource] is what a sandboxed document's `style-src` admits for it.
 */
class PackagedSheet internal constructor(
    /** The resource name under the styles root, for example `theme-light-ocean.css`. */
    val name: String,
    private val content: ByteArray,
) {
    /** A copy of the exact packaged bytes. */
    val bytes: ByteArray get() = content.copyOf()

    /** The sheet as text; it is ASCII-safe CSS without markup. */
    val text: String = String(content, Charsets.UTF_8)

    /** Lower-case hexadecimal SHA-256 of [bytes], the immutable asset address. */
    val sha256Hex: String

    /** `'sha256-<base64>'`, the CSP hash source of [bytes]. */
    val hashSource: String

    init {
        val digest = MessageDigest.getInstance("SHA-256").digest(content)
        sha256Hex = digest.joinToString("") { "%02x".format(it) }
        hashSource = "'sha256-${Base64.getEncoder().encodeToString(digest)}'"
    }
}

/**
 * The five stylesheets DP Pages ships (#1347, behavior record §4 and §8): one per [Theme] and the status sheet for
 * bounded status and refusal documents. They are read once from this module's archive; nothing a design or a request
 * holds names a resource.
 */
object PagesStylesheets {
    /** The classpath directory of the packaged sheets. */
    const val ROOT: String = "/co/datapipelines/styles/pages/v1/"

    private const val STATUS = "status.css"

    private val themes: Map<Theme, PackagedSheet> =
        ThemePreset.entries
            .flatMap { preset -> ThemeAccent.entries.map { accent -> Theme(preset, accent) } }
            .associateWith { load("theme-${it.preset.wire}-${it.accent.wire}.css") }

    /** The sheet for bounded status, empty-sample and refusal documents. */
    val status: PackagedSheet = load(STATUS)

    /** The sheet of [theme]. */
    fun theme(theme: Theme): PackagedSheet = themes.getValue(theme)

    /** The four theme sheets in preset then accent order, then the status sheet. */
    val all: List<PackagedSheet> = themes.values.toList() + status

    /** The CSP hash sources of [all], in the same order. */
    val hashSources: List<String> = all.map { it.hashSource }

    private fun load(name: String): PackagedSheet {
        val stream =
            PagesStylesheets::class.java.getResourceAsStream(ROOT + name)
                ?: error("The packaged stylesheet $name is missing from the styles archive")
        return stream.use { PackagedSheet(name, it.readBytes()) }
    }
}
