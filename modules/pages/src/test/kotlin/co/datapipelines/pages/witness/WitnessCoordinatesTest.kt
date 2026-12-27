package co.datapipelines.pages.witness

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.nio.file.Path

class WitnessCoordinatesTest {
    private val location = """{"kind":"postgres","host":"db.invalid","port":5432,"database":"outside","schema":"authority"}"""

    @Test
    fun `integer coordinates and generations survive trailing decimal zeros without admitting exponent tokens`() {
        val fields = mapOf("port" to 5430L, "generation" to 100L, "pins" to listOf(mapOf("version" to 10L)))
        val bytes = WitnessCoordinates.encode(fields)
        WitnessCoordinates.document(bytes) shouldBe fields
        bytes.contentEquals(WitnessCoordinates.encode(fields.entries.reversed().associate { it.toPair() })) shouldBe true
        val invalid = location.replace("5432", "543E1")
        shouldThrow<IllegalArgumentException> { WitnessCoordinates.location(WitnessCoordinates.document(invalid.toByteArray())) }
    }

    @Test
    fun `changing the operator reference does not change physical coordinates`() {
        val read = WitnessCoordinates.location(WitnessCoordinates.document(location.toByteArray()))
        read shouldBe WitnessLocation.Postgres("db.invalid", 5432, "outside", "authority")
        WitnessCoordinates.location(WitnessCoordinates.fields(read)) shouldBe read
        val one = WitnessCoordinates.fields(read) + ("credential_ref" to "reader-1")
        val two = one + ("credential_ref" to "operator-2")
        WitnessCoordinates.protectedTarget(one).location shouldBe WitnessCoordinates.protectedTarget(two).location
        shouldThrow<IllegalArgumentException> { WitnessCoordinates.location(one) }
        shouldThrow<IllegalArgumentException> { WitnessCoordinates.protectedTarget(WitnessCoordinates.fields(read)) }
        shouldThrow<IllegalArgumentException> { WitnessCoordinates.protectedTarget(one + ("credential_ref" to "../writer")) }
    }

    @Test
    fun `a single host may use only an absolute canonical directory`() {
        val valid = WitnessLocation.Directory(Path.of("/var/lib/example/witness"))
        val doc = WitnessCoordinates.fields(valid)
        WitnessCoordinates.protectedTarget(doc) shouldBe WitnessTarget(valid, null)
        shouldThrow<IllegalArgumentException> { WitnessCoordinates.protectedTarget(doc + ("credential_ref" to "alias")) }
        listOf(".", "witness", "/var/../home", "/var//mount", "/var/.").forEach {
            shouldThrow<IllegalArgumentException> { WitnessCoordinates.location(doc + ("path" to it)) }
        }
    }

    @Test
    fun `duplicate names malformed UTF-8 and ambiguous variants fail before connecting`() {
        listOf(
            location.replace("5432", "5432.0"),
            location.replace("5432", "65536"),
            location.replace("5432", "0"),
            location.replace("5432", "true"),
            location.replace("5432", "\"5432\""),
            location.replace("5432", "5432,\"port\":2"),
            location.replace("postgres", "object"),
            location.replace("outside", " "),
            location.replace("db.invalid", "db.invalid?password=bad"),
            location.removeSuffix("}") + ",\"other\":null}",
            "{}",
            "[]",
            "$location{}",
        ).forEach {
            shouldThrow<IllegalArgumentException> { WitnessCoordinates.location(WitnessCoordinates.document(it.toByteArray())) }
        }
        shouldThrow<IllegalArgumentException> { WitnessCoordinates.document(byteArrayOf(-1)) }
    }
}
