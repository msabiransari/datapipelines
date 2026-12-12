package co.datapipelines.locale.packaged

import co.datapipelines.locale.SitePresentation
import co.datapipelines.locale.SitePresentations
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import kotlin.io.path.toPath

/** The typed display as a consumer of the built JAR gets it, in a JVM whose defaults belong to neither site. */
class PackagedPresentationTest {
    @Test
    fun `the presentation comes out of the built archive`() {
        val archive = Path.of(checkNotNull(System.getProperty("locale.archive")) { "locale.archive is unset" }).toRealPath()
        for (type in listOf(SitePresentation::class, SitePresentations::class)) {
            val origin =
                type.java.protectionDomain.codeSource.location
                    .toURI()
            withClue(type) { origin.toPath().toRealPath() shouldBe archive }
        }
    }

    @Test
    fun `every type displays as its golden, character for character`() {
        assertSoftly {
            for (golden in PresentationGoldens.all) withClue("$golden on $runtime") { golden.actual() shouldBe golden.expected() }
        }
    }

    @Test
    fun `each site reads in its own direction and language`() {
        val sites = listOf(PresentationGoldens.ENGLISH, PresentationGoldens.ARABIC).map { PresentationGoldens.presentation(it) }
        sites.map { it.direction } shouldBe listOf("ltr", "rtl")
        sites.map { it.settings.locale.toLanguageTag() } shouldBe listOf("en-US", "ar-AE")
    }

    @Test
    fun `eight threads, alternating between the languages, get the goldens and leave the JVM's defaults alone`() {
        val before = defaults()
        before shouldBe listOf("ar-EG", "ar-EG", "ar-EG", "Pacific/Kiritimati")

        val groups = PresentationGoldens.all.groupBy { it.tag to it.field.type }
        val tags = listOf(PresentationGoldens.ENGLISH, PresentationGoldens.ARABIC)
        groups.keys shouldBe tags.flatMap { tag -> LogicalType.entries.map { tag to it } }.toSet()
        // Operation n of every group, the two languages in turn, before operation n + 1 of any.
        val calls =
            (0 until OPERATIONS).flatMap { operation ->
                LogicalType.entries.flatMap { type -> tags.map { tag -> groups.getValue(tag to type).let { it[operation % it.size] } } }
            }
        val start = CyclicBarrier(THREADS)
        val pool = Executors.newFixedThreadPool(THREADS)
        try {
            val workers =
                calls.chunked(calls.size / THREADS).map { chunk ->
                    Callable {
                        start.await()
                        chunk.map { it to it.actual() }
                    }
                }
            workers.size shouldBe THREADS
            val results = pool.invokeAll(workers).flatMap { it.get() }
            results.groupingBy { (golden) -> golden.tag to golden.field.type }.eachCount() shouldBe groups.mapValues { OPERATIONS }
            results
                .filter { (golden, actual) -> actual != golden.expected() }
                .distinct()
                .shouldBeEmpty()
            println("${results.size} concurrent operations, $OPERATIONS for each of ${groups.size} pairs of language and type")
        } finally {
            pool.shutdownNow()
        }

        defaults() shouldBe before
    }

    private fun defaults(): List<String> =
        listOf(Locale.getDefault(), Locale.getDefault(Locale.Category.DISPLAY), Locale.getDefault(Locale.Category.FORMAT))
            .map { it.toLanguageTag() } + TimeZone.getDefault().id

    private companion object {
        const val THREADS = 8
        const val OPERATIONS = 1_000

        val runtime =
            listOf("java.vendor", "java.runtime.version", "java.locale.providers").joinToString { "$it=${System.getProperty(it)}" }

        @BeforeAll
        @JvmStatic
        fun `say which runtime made the output`() = println("Goldens: ${PresentationGoldens.all.size} on $runtime")
    }
}
