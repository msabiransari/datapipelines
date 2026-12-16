package co.datapipelines.web.config

import co.datapipelines.executor.ResultSharingProvider
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/**
 * #1288: one execution's result is never served to another by the shipped application. The decision is one server-side
 * port, and this pins both halves of "off": what the application wires, and that the main sources hold no other answer
 * a later change could wire by accident. The positive implementation lives in the integration tests alone.
 */
class ResultSharingOffGuardTest {
    @Test
    fun `the application wires the provider that grants nothing`() {
        (EngineConfiguration().resultSharingProvider() === ResultSharingProvider.NONE) shouldBe true
    }

    @Test
    fun `no main source implements the sharing decision besides the one that grants nothing`() {
        val sources =
            File(repositoryRoot(), "modules")
                .walkTopDown()
                .onEnter { it.name != "build" }
                .filter { it.extension in setOf("kt", "java") && "/src/main/" in it.invariantSeparatorsPath }
                .toList()
        sources.size shouldBeGreaterThan SCANNED_AT_LEAST

        val implementing = sources.flatMap { file -> IMPLEMENTS.findAll(file.readText()).map { file.name to it.value } }

        withClue("a sharing decision may only be implemented as ResultSharingProvider.NONE in this build") {
            implementing shouldContainExactly listOf("ResultSharing.kt" to "object : ResultSharingProvider {")
        }
    }

    private fun repositoryRoot(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    private companion object {
        const val SCANNED_AT_LEAST = 500

        /**
         * The port as a supertype: after a spaced colon (ktlint keeps the space there and refuses it before a parameter's
         * type) or a comma, and followed by a body, another supertype or a delegate.
         */
        val IMPLEMENTS =
            Regex("""(?:object|class)[^={}]*(?:\s:|,)\s*(?:[\w.]+\.)?ResultSharingProvider\s*(?:\{|,|by\b|$)""", RegexOption.MULTILINE)
    }
}
