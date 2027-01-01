package co.datapipelines.pages.store

import co.datapipelines.pages.PagesCapabilities
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class EnrollmentFleetTest {
    private val common = """{"catalogIds":["text@1"],"schemas":{"page":[2,3]},"writers":{"page":[3,4]}}"""
    private val first = """{"catalogIds":["list@1","text@1"],"schemas":{"page":[1,3],"shape":[2,2]},"writers":{"page":[3,5]}}"""
    private val second = """{"catalogIds":["text@1"],"schemas":{"page":[2,5],"shape":[3,4]},"writers":{"page":[1,4]}}"""

    @Test
    fun `the serving set supplies exactly the common ids and both overlapping ranges`() {
        val fleet = listOf(first, second).map { PagesCapabilities.decode(it.toByteArray()) }
        val proposed = PagesCapabilities.decode(common.toByteArray())
        EnrollmentFleet.verifyIntersection(proposed, fleet)
        EnrollmentFleet.verifyIntersection(proposed, fleet.reversed())
        shouldThrow<IllegalArgumentException> { EnrollmentFleet.verifyIntersection(proposed, emptyList()) }
        listOf(
            first,
            second,
            common.replace("2,3", "2,2"),
            common.replace("3,4", "2,4"),
            common.replace("\"text@1\"", ""),
        ).forEach {
            val mismatch = PagesCapabilities.decode(it.toByteArray())
            shouldThrow<IllegalArgumentException> { EnrollmentFleet.verifyIntersection(mismatch, fleet) }
        }
    }

    @Test
    fun `the configuration digest binds exact bytes even if the replacement parses identically`(
        @TempDir directory: Path,
    ) {
        val file = Files.writeString(directory.resolve("fleet.json"), common)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(common.toByteArray()))
        val environment =
            mapOf(
                "DP_PAGES_FLEET_CAPABILITIES_FILE" to file.toString(),
                "DP_PAGES_FLEET_CAPABILITIES_SHA256" to digest,
            )
        val checked = EnrollmentFleet.read(environment)
        val frame =
            ByteBuffer
                .allocate(12 + first.length + second.length)
                .putInt(2)
                .putInt(first.length)
                .put(first.toByteArray())
                .putInt(second.length)
                .put(second.toByteArray())
                .array()
        FleetAdmissionMain.verify(environment, frame.inputStream())
        shouldThrow<IllegalArgumentException> { FleetAdmissionMain.verify(environment, (frame + 0.toByte()).inputStream()) }
        shouldThrow<java.io.EOFException> { FleetAdmissionMain.verify(environment, frame.inputStream(0, frame.size - 1)) }
        frame[3] = 1
        shouldThrow<IllegalArgumentException> { FleetAdmissionMain.verify(environment, frame.inputStream(0, 8 + first.length)) }
        Files.writeString(file, common + "\n")
        shouldThrow<IllegalArgumentException> { EnrollmentFleet.read(environment) }
        checked.schemas shouldBe mapOf("page" to 2..3)
        checked.writers shouldBe mapOf("page" to 3..4)
        Files.delete(file)
        shouldThrow<java.io.IOException> { EnrollmentFleet.read(environment) }
    }
}
