package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationHead
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID

class ConfigurationHintTest {
    @Test
    fun `a hint carries the two fields of the record and comes back as the same head`() {
        val sent = ConfigurationHint.encode(HEAD)

        sent shouldBe """{"generation":"$GENERATION","revision":7}"""
        ConfigurationHint.decode(sent.toByteArray()) shouldBe HEAD
    }

    @Test
    fun `the largest revision is accepted, and the order and the spacing of the fields do not matter`() {
        decode("""{"generation":"$GENERATION","revision":${Long.MAX_VALUE}}""") shouldBe ConfigurationHead(UUID_VALUE, Long.MAX_VALUE)
        decode("""  { "revision" : 7 , "generation" : "$GENERATION" }  """) shouldBe HEAD
    }

    @Test
    fun `everything but the exact form is refused`() {
        val refused =
            listOf(
                "",
                " ",
                "null",
                "7",
                "[]",
                "{}",
                "not json",
                """{"generation":"$GENERATION"}""",
                """{"revision":7}""",
                """{"generation":"$GENERATION","revision":7,"actor":"x"}""",
                """{"generation":"$GENERATION","revision":7,"revision":8}""",
                """{"generation":"$GENERATION","revision":7}{}""",
                """{"generation":"$GENERATION","revision":7} x""",
                """{"generation":"$GENERATION","revision":7""",
                """[{"generation":"$GENERATION","revision":7}]""",
                """{"generation":{"id":"$GENERATION"},"revision":7}""",
                """{"generation":null,"revision":7}""",
                """{"generation":"$GENERATION","revision":null}""",
                """{"generation":"$GENERATION","revision":[7]}""",
                """{"generation":"$GENERATION","revision":"7"}""",
                """{"generation":"$GENERATION","revision":true}""",
                """{"generation":"$GENERATION","revision":7.0}""",
                """{"generation":"$GENERATION","revision":7e0}""",
                """{"generation":"$GENERATION","revision":0}""",
                """{"generation":"$GENERATION","revision":-1}""",
                """{"generation":"$GENERATION","revision":9223372036854775808}""",
                """{"generation":"${GENERATION.uppercase()}","revision":7}""",
                """{"generation":"1-2-3-4-5","revision":7}""",
                """{"generation":"$GENERATION ","revision":7}""",
                """{"generation":"not a uuid","revision":7}""",
            )

        for (message in refused) withClue(message) { decode(message) shouldBe null }
    }

    @Test
    fun `the size limit holds for the bytes as they came, whatever they would parse to`() {
        val exact = ConfigurationHint.encode(HEAD)

        decode(exact.padEnd(LIMIT)) shouldBe HEAD
        decode(exact.padEnd(LIMIT + 1)) shouldBe null
    }

    @Test
    fun `bytes that are not UTF-8 are refused instead of replaced`() {
        val message = ConfigurationHint.encode(HEAD).toByteArray()

        ConfigurationHint.decode(message + 0xFF.toByte()) shouldBe null
        ConfigurationHint.decode(ConfigurationHint.encode(HEAD).toByteArray(Charsets.UTF_16)) shouldBe null
    }

    private fun decode(message: String): ConfigurationHead? = ConfigurationHint.decode(message.toByteArray())

    private companion object {
        const val GENERATION = "0a1b2c3d-0000-4000-8000-00000000abcd"
        const val LIMIT = 256
        val UUID_VALUE: UUID = UUID.fromString(GENERATION)
        val HEAD = ConfigurationHead(UUID_VALUE, 7)
    }
}
