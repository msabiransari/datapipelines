package co.datapipelines.styles

/**
 * The design tokens of each bundled [Theme] and of the status sheet: CSS custom property name to value. The packaged
 * sheets declare exactly these properties on `:root` and read every colour, space and font through them, so a theme
 * differs from another only here. `ThemeTokensTest` holds each sheet to its map.
 */
object ThemeTokens {
    private val shared: Map<String, String> =
        linkedMapOf(
            "--dp-space-1" to "0.25rem",
            "--dp-space-2" to "0.5rem",
            "--dp-space-3" to "1rem",
            "--dp-space-4" to "2rem",
            "--dp-radius" to "0.25rem",
            "--dp-measure" to "72rem",
            "--dp-font-body" to "system-ui,-apple-system,\"Segoe UI\",sans-serif",
            "--dp-font-mono" to "ui-monospace,monospace",
        )

    private val light: Map<String, String> =
        linkedMapOf(
            "--dp-scheme" to "light",
            "--dp-bg" to "#ffffff",
            "--dp-fg" to "#1b1f24",
            "--dp-muted" to "#57606a",
            "--dp-border" to "#d0d7de",
            "--dp-surface" to "#f6f8fa",
        )

    private val dark: Map<String, String> =
        linkedMapOf(
            "--dp-scheme" to "dark",
            "--dp-bg" to "#0f1419",
            "--dp-fg" to "#e6edf3",
            "--dp-muted" to "#9aa7b4",
            "--dp-border" to "#30363d",
            "--dp-surface" to "#161b22",
        )

    private val accents: Map<Pair<ThemePreset, ThemeAccent>, Pair<String, String>> =
        mapOf(
            (ThemePreset.LIGHT to ThemeAccent.OCEAN) to ("#0b6e99" to "#ffffff"),
            (ThemePreset.LIGHT to ThemeAccent.NEUTRAL) to ("#3d4752" to "#ffffff"),
            (ThemePreset.DARK to ThemeAccent.OCEAN) to ("#4fb3d9" to "#0f1419"),
            (ThemePreset.DARK to ThemeAccent.NEUTRAL) to ("#c9d1d9" to "#0f1419"),
        )

    /** The tokens of [theme]. */
    fun of(theme: Theme): Map<String, String> {
        val base = if (theme.preset == ThemePreset.LIGHT) light else dark
        val (accent, onAccent) = accents.getValue(theme.preset to theme.accent)
        return base + mapOf("--dp-accent" to accent, "--dp-accent-fg" to onAccent) + shared
    }

    /** The tokens of the status sheet: the light preset with the neutral accent. */
    val status: Map<String, String> get() = of(Theme(ThemePreset.LIGHT, ThemeAccent.NEUTRAL))
}
