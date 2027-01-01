package co.datapipelines.pages.store

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.UUID

class StoreProfileTest {
    @Test
    fun `both backend profiles round trip exact scoped references without opening any secret`() {
        listOf("directory", "postgres").forEach {
            val profile = StoreProfile.decode(golden(it))
            profile.installation shouldBe UUID.fromString("525896d1-be94-401e-bfd4-519bc88a010a")
            profile.enrollment shouldBe Path.of("/srv/fixture/enrollment.json")
            profile.operator shouldBe "test_operator"
            profile.metadata.operator shouldBe "test_admin"
            profile.metadata.reader shouldBe "test_reader"
            profile.metadata.replication shouldBe "meta_backup"
            val target = profile.targets.getValue("orders")
            target.readerRef shouldBe "read_orders"
            target.writerRef shouldBe "write_orders"
            target.replication shouldBe "orders_backup"
            target.settlement shouldBe 1L
            StoreProfile.decode(profile.encode()).encode().contentEquals(profile.encode()) shouldBe true
        }
    }

    @Test
    fun `a no-derivation retry needs no reader and cannot inherit the operator login`() {
        val raw = golden("directory").decodeToString().replace("\"reader_credential_ref\": \"test_reader\",", "")
        StoreProfile.decode(raw.toByteArray()).metadata.reader shouldBe null
    }

    @Test
    fun `reject typos wrong types missing members and duplicate selectors at every level`() {
        val raw = golden("postgres").decodeToString()
        val mutations =
            listOf(
                "installation_id" to "unknown",
                "test_operator" to "../operator",
                "test_reader" to "test_admin",
                "525896d1" to "525896D1",
                "/srv/fixture" to "relative",
                "reader_credential_ref" to "reader_pass",
                "orders_ro" to "orders_rw",
                "5432" to "0",
                "5432" to "\"5432\"",
                "5432" to "65536",
                "5432" to "5432.0",
                "5432" to "5432, \"port\": 1",
                "settlement_version\": 1" to "settlement_version\": null",
                "settlement_version\": 1" to "settlement_version\": 2",
                "kind\": \"postgres\"" to "kind\": \"pg\"",
                "credential_ref\": \"witness_admin\"" to "credential_ref\": false",
                "archive_target" to "storage",
            )
        mutations.forEach { (from, to) ->
            require(from in raw)
            shouldThrow<IllegalArgumentException> { StoreProfile.decode(raw.replace(from, to).toByteArray()) }
        }
    }

    private fun golden(kind: String): ByteArray = checkNotNull(javaClass.getResourceAsStream("/profiles/$kind.json")).use { it.readBytes() }
}
