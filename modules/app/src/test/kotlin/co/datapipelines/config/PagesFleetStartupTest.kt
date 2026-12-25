package co.datapipelines.config

import co.datapipelines.web.config.PagesStartup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.writeBytes

class PagesFleetStartupTest {
    private val valid = """{"catalogIds":["list@1"],"schemas":{"page":[1,1]},"writers":{"page":[1,1]}}"""
    private val digest = sha(valid)

    @Test
    fun verifiedIntersection(
        @TempDir directory: Path,
    ) {
        val file = directory.resolve("fleet.json")
        file.writeBytes(valid.toByteArray())
        val environment = environment(file, digest)
        val startup = PagesStartup(environment)
        assertEquals(null, startup.violation())
        file.writeBytes((valid + " ").toByteArray())
        assertEquals(null, startup.violation())
        refuses(environment, PagesStartup.SHA)
        refuses(MockEnvironment().withProperty(PagesStartup.FILE, file.toString()), PagesStartup.SHA)
        refuses(MockEnvironment().withProperty(PagesStartup.SHA, digest), PagesStartup.FILE)
        refuses(environment(file, "INVALID"), PagesStartup.SHA)
        refuses(environment(Path.of("relative"), digest), PagesStartup.FILE)
        refuses(environment(directory.resolve("missing"), digest), PagesStartup.FILE)
    }

    @Test
    fun invalidOrOverstatedMount(
        @TempDir directory: Path,
    ) {
        val file = directory.resolve("fleet.json")
        val corrupt =
            listOf(
                valid.replace("list@1", "invented@1"),
                valid.replace("list@1", "list@1\",\"heading@1"),
                valid.replace("list@1", "list@1\",\"list@1"),
                valid.replace("list@1", "list"),
                valid.replaceFirst("[1,1]", "[1,3]"),
                valid.replace("\"writers\":", "\"writers\":{},\"writers\":"),
                valid.replace("\"page\":", "\"page\":[1,1],\"page\":"),
                valid.replaceFirst("{", "{\"extra\":0,"),
                valid + "{}",
            ) + listOf("[0,1]", "[1.5,2]", "[2,1]", "[1]", "[1,2,3]", "[1,2147483648]").map { valid.replace("[1,1]", it) }
        for (body in corrupt) {
            file.writeBytes(body.toByteArray())
            refuses(environment(file, sha(body)), PagesStartup.FILE)
        }
    }

    private fun environment(
        file: Path,
        digest: String,
    ) = MockEnvironment().withProperty(PagesStartup.FILE, file.toString()).withProperty(PagesStartup.SHA, digest)

    private fun refuses(
        environment: MockEnvironment,
        setting: String,
    ) {
        val failure = assertThrows(IllegalStateException::class.java) { ConfigValidator(environment).validateOnStartup() }
        assertTrue(failure.message.orEmpty().contains(setting), failure.message)
    }

    private fun sha(body: String): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body.toByteArray()))
}
