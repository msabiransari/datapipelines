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

    fun date(canonical: String): DisplayText = display(canonical) { date.format(LocalDate.parse(it, WIRE_DATE)) }

    fun time(canonical: String): DisplayText = display(canonical) { time.format(LocalTime.parse(it, WIRE_TIME)) }

    fun instant(canonical: String): DisplayText =
        display(canonical) { dateTime.format(LocalDateTime.parse(it, WIRE_INSTANT).atOffset(ZoneOffset.UTC).atZoneSameInstant(zone)) }

    private fun display(
        canonical: String,
        write: (String) -> String,
    ): DisplayText =
        try {
            DisplayText(write(canonical), datetime = canonical)
        } catch (ignored: DateTimeException) {
            // Its message quotes the row's value, so it is not the cause of this one.
            throw PresentationValueMismatch("The value is not a canonical date, time or instant")
        }

    // Not an extension of the formatter: in one, `locale` would be the formatter's own, the JVM's default.
    private fun localized(formatter: DateTimeFormatter): DateTimeFormatter =
        formatter.withLocale(locale).withChronology(IsoChronology.INSTANCE).withDecimalStyle(DecimalStyle.of(locale))

    private companion object {
        // What the wire writes (type-system.md §3.5): nothing else is read, and no impossible date is adjusted.
        val WIRE_DATE: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
        val WIRE_TIME = wire("HH:mm:ss.SSSSSS")
        val WIRE_INSTANT = wire("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'")

        fun wire(pattern: String): DateTimeFormatter =
            DateTimeFormatter.ofPattern(pattern, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    }
}
