package co.datapipelines.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import org.springframework.mock.env.MockEnvironment

class PagesAdmissionStartupTest {
    private val modeKey = "DP_PAGES_ADMISSION_MODE"
    private val installation = "datapipelines.pages.installation-id"
    private val witness = "datapipelines.pages.witness-target"
    private val file = "datapipelines.pages.enrollment-file"
    private val valid =
        mapOf(
            installation to "c95530e2-eaf1-4bc3-89b9-30e213997b5b",
            witness to """{"kind":"directory","path":"/private-marker"}""",
            file to "/protected/marker",
        )
    private val malformed = mapOf(installation to "bad-id-marker", witness to "bad-target-marker", file to "relative-marker")
    private val markers = valid.values + malformed.values

    @TestFactory
    fun stock() =
        listOf(null, "stock").flatMap { mode ->
            val cases =
                mutableListOf(
                    stockCase(mode, "absent", emptyMap()),
                    stockCase(mode, "blank", valid.mapValues { "  " }),
                    stockCase(mode, "complete", valid),
                )
            for ((key, value) in valid) {
                cases += stockCase(mode, "single $key", mapOf(key to value))
                cases += stockCase(mode, "malformed $key", mapOf(key to malformed.getValue(key)))
                val pair = valid - key
                cases += stockCase(mode, "pair without $key", pair)
                for (other in pair.keys) {
                    cases += stockCase(mode, "pair without $key malformed $other", pair + (other to malformed.getValue(other)))
                }
            }
            for (key in listOf(installation, witness)) {
                listOf("", "   ", null).forEachIndexed { index, blank ->
                    val values = mapOf(key to valid.getValue(key)) + if (blank == null) emptyMap() else mapOf(file to blank)
                    cases += stockCase(mode, "single $key with file variant $index", values)
                }
            }
            cases += stockCase(mode, "blank installation", mapOf(witness to valid.getValue(witness), installation to " "))
            cases
        }

    @TestFactory
    fun enrolled() =
        listOf(dynamicTest("complete") { verify("enrolled", valid, emptySet()) }) +
            valid.keys.flatMap { key ->
                listOf(
                    dynamicTest("missing $key") { verify("enrolled", valid - key, setOf(key)) },
                    dynamicTest("malformed $key") { invalidPin(key, malformed.getValue(key)) },
                )
            }

    @TestFactory
    fun startup() =
        listOf(valid, malformed).mapIndexed { index, values ->
            dynamicTest("installation alone at startup $index") {
                val env = MockEnvironment().withProperty(installation, values.getValue(installation))
                val failure = assertThrows(IllegalStateException::class.java) { ConfigValidator(env).validateOnStartup() }
                val message = requireNotNull(failure.message)
                assertTrue(message.contains(modeKey) && message.contains(installation))
                assertFalse(markers.any(message::contains))
            }
        }

    @TestFactory
    fun closedCoordinates() =
        listOf(
            installation to valid.getValue(installation).uppercase(),
            witness to """{"kind":"directory","path":"/private-marker","credential_ref":"leak-marker"}""",
            witness to """{"kind":"postgres","host":"db","port":5432,"database":"test","schema":"private"}""",
            witness to """{"kind":"directory","path":"/private-marker","path":"/other"}""",
            file to "/protected/../marker",
            file to "/",
        ).mapIndexed { index, (key, input) ->
            dynamicTest("enrolled rejects malformed coordinates $index") { invalidPin(key, input) }
        }

    private fun invalidPin(
        key: String,
        input: String,
    ) {
        val env = MockEnvironment().withProperty(modeKey, "enrolled")
        (valid + (key to input)).forEach(env::setProperty)
        val violations = ConfigValidator.validate(ConfigValidator.snapshotFrom(env)).violations
        val refusal = violations.single { modeKey in it && "canonical" in it }
        assertFalse(violations.any { line -> markers.any(line::contains) })
        assertFalse(refusal.contains(input))
        assertTrue(refusal.contains("absolute enrollment path"))
    }

    private fun stockCase(
        mode: String?,
        name: String,
        values: Map<String, String>,
    ) = dynamicTest("$mode $name") {
        verify(mode, values, values.filterValues { it.isNotBlank() }.keys)
    }

    private fun verify(
        mode: String?,
        values: Map<String, String>,
        expected: Set<String>,
    ) {
        val env = MockEnvironment()
        mode?.let { env.setProperty(modeKey, it) }
        values.forEach(env::setProperty)
        val violations = ConfigValidator.validate(ConfigValidator.snapshotFrom(env)).violations
        assertFalse(violations.any { message -> markers.any(message::contains) })
        val relevant = violations.filter { message -> modeKey in message || valid.keys.any(message::contains) }
        assertEquals(if (expected.isEmpty()) 0 else 1, relevant.size)
        if (expected.isNotEmpty()) {
            val message = relevant.single()
            assertTrue(modeKey in message)
            assertEquals(expected, valid.keys.filterTo(mutableSetOf(), message::contains))
        }
    }
}
