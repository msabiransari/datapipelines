package co.datapipelines.datasources

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** [HostNames]: one spelling per host, so two URLs naming one endpoint compare equal (#1236, datasources.md §5.9). */
class HostNamesTest {
    @Test
    fun `case, a trailing dot and surrounding space do not make another host`() {
        listOf("db.internal", "DB.Internal", "db.internal.", " db.internal ").forEach { HostNames.canonical(it) shouldBe "db.internal" }
    }

    @Test
    fun `every spelling of this machine is one host`() {
        listOf("", "localhost", "LOCALHOST.", "db.localhost", "127.0.0.1")
            .plus(listOf("127.1", "127.255.0.9", "2130706433", "0.0.0.0", "::1", "[::1]", "::"))
            .forEach { withClue("'$it'") { HostNames.canonicalOrNull(it) shouldBe HostNames.LOOPBACK } }
    }

    @Test
    fun `every spelling of one address is one host`() {
        listOf("10.0.0.5", "10.5", "10.0.5", "167772165", "::ffff:10.0.0.5").forEach {
            withClue("'$it'") { HostNames.canonicalOrNull(it) shouldBe "10.0.0.5" }
        }
        HostNames.canonicalOrNull("[FE80::1%eth0]") shouldBe HostNames.canonicalOrNull("fe80:0:0:0:0:0:0:1")
    }

    @Test
    fun `what is neither a name nor an address is not one`() {
        listOf("a b", "host:5432", "jdbc:postgresql://h", "a/b", "-a", "a..b", "10.0.0.256")
            .plus(listOf("1.2.3.4.5", "4294967296", "x".repeat(64), ":::"))
            .forEach { withClue("'$it'") { HostNames.canonicalOrNull(it) shouldBe null } }
    }

    @Test
    fun `different hosts stay different`() {
        HostNames.canonical("db.internal") shouldBe "db.internal"
        HostNames.canonical("db2.internal") shouldBe "db2.internal"
        HostNames.canonical("10.0.0.6") shouldBe "10.0.0.6"
    }
}
