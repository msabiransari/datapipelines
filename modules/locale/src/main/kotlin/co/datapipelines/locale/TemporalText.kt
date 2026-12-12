package co.datapipelines.locale

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.time.format.FormatStyle
import java.time.format.ResolverStyle
import java.time.temporal.TemporalAccessor
import java.time.temporal.TemporalQuery
import java.util.Locale

/**
 * Writes dates and times the way [locale] does, beside the canonical text they came as. Only an instant is moved
 * into [zone]: a date keeps its day, and a time of day its hour.
 */
internal class TemporalText(
    private val locale: Locale,
    private val zone: ZoneId,
) {
    private val date = localized(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
    private val time = localized(DateTimeFormatter.ofLocalizedTime(FormatStyle.MEDIUM))
    private val dateTime = localized(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM))

    fun date(canonical: String): DisplayText = display(canonical, WIRE_DATE, LocalDate::from) { date.format(it) }

    fun time(canonical: String): DisplayText = display(canonical, WIRE_TIME, LocalTime::from) { time.format(it) }

    fun instant(canonical: String): DisplayText =
        display(canonical, WIRE_INSTANT, LocalDateTime::from) { dateTime.format(it.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone)) }

    /**
     * Reads [canonical], and writes it for a person. [wire] reads some years that it writes another way (`+02026`),
     * so a text is canonical only when [wire] writes the same one for what it [read].
     */
    private fun <T : TemporalAccessor> display(
        canonical: String,
        wire: DateTimeFormatter,
        read: TemporalQuery<T>,
        write: (T) -> String,
    ): DisplayText {
        val text =
            try {
                wire.parse(canonical, read).takeIf { wire.format(it) == canonical }?.let(write)
            } catch (ignored: DateTimeException) {
                null // Its message quotes the row's value, so it is not the cause of the error below.
            }
        return DisplayText(text ?: throw PresentationValueMismatch(NOT_CANONICAL), datetime = canonical)
    }

    // Not an extension of the formatter: in one, `locale` would be the formatter's own, the JVM's default.
    private fun localized(formatter: DateTimeFormatter): DateTimeFormatter =
        formatter.withLocale(locale).withChronology(IsoChronology.INSTANCE).withDecimalStyle(DecimalStyle.of(locale))

    private companion object {
        const val NOT_CANONICAL = "The value is not a canonical date, time or instant"

        // What the wire writes (type-system.md §3.5): nothing else is read, and no impossible date is adjusted.
        val WIRE_DATE: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
        val WIRE_TIME = wire("HH:mm:ss.SSSSSS")
        val WIRE_INSTANT = wire("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'")

        fun wire(pattern: String): DateTimeFormatter =
            DateTimeFormatter.ofPattern(pattern, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    }
}
