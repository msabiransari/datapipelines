package co.datapipelines.datasources

import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.UUID

/**
 * #1349 A2 (original line 265): a bootstrap entry is one indivisible definition write over its owner and grantees. A
 * workspace-scoped Pages refusal (409 page.recovery_hold, 503 page.unavailable) of one entry defers that entry whole,
 * its lake seed included, and the independent entries still register and seed; any other failure keeps its existing
 * behaviour (it stops the boot).
 */
class BootstrapDatasourceRegistrarDeferralTest {
    private val held = Fixtures.h2(name = "held-entry")
    private val fresh = Fixtures.h2(name = "fresh-entry")
    private val seedImport =
        BootstrapLakeImport(tables = null, manifestUrl = "https://example.invalid/m", namespace = null, onlyTables = null)
    private val repository = mockk<DatasourceRepository>()
    private val registry = mockk<DatasourceRegistry>()
    private val reader = mockk<BootstrapDatasourceFileReader>()
    private val seeded = mutableListOf<String>()
    private val seeder = BootstrapLakeTableSeeder { datasource, _, _ -> seeded += datasource.name }

    init {
        every { reader.read(any()) } returns
            listOf(BootstrapDatasource(held, "HELD_PASSWORD", seedImport), BootstrapDatasource(fresh, "FRESH_PASSWORD", seedImport))
        every { repository.existsIncludingDeleted(held.name) } returns true
        every { repository.existsIncludingDeleted(fresh.name) } returns false
        every { repository.exists(any()) } returns true
        every { registry.save(fresh, any()) } returns fresh
    }

    @Test
    fun `a Pages refusal defers its whole entry and the independent entry registers and seeds`() {
        for (code in listOf("page.recovery_hold", "page.unavailable")) {
            seeded.clear()
            every { registry.resyncBootstrapCredential(held.name, any()) } throws DatapipelinesException(code, "refused")
            val registrar = BootstrapDatasourceRegistrar(registry, repository, reader, seeder)

            val summary = registrar.register(Path.of("bootstrap.yml"), UUID.randomUUID())

            summary.deferred shouldContainExactly listOf(held.name)
            summary.skipped shouldBe emptyList()
            summary.registered shouldContainExactly listOf(fresh.name)
            summary.lakeSeeded shouldContainExactly listOf(fresh.name)
            seeded shouldContainExactly listOf(fresh.name)
            registrar.deferred shouldBe setOf(held.name)
        }
    }

    @Test
    fun `any other failure keeps stopping the boot and a clean pass defers nothing`() {
        every { registry.resyncBootstrapCredential(held.name, any()) } throws
            DatapipelinesException(DatasourceErrorCodes.WRITE_BUSY, "busy")
        shouldThrow<DatapipelinesException> {
            BootstrapDatasourceRegistrar(registry, repository, reader, seeder).register(Path.of("bootstrap.yml"), UUID.randomUUID())
        }.code shouldBe DatasourceErrorCodes.WRITE_BUSY

        every { registry.resyncBootstrapCredential(held.name, any()) } returns CredentialResync.CREDENTIAL_MATCHES
        val registrar = BootstrapDatasourceRegistrar(registry, repository, reader, seeder)
        val summary = registrar.register(Path.of("bootstrap.yml"), UUID.randomUUID())
        summary.deferred shouldBe emptyList()
        registrar.deferred shouldBe emptySet()
        summary.lakeSeeded shouldContainExactly listOf(held.name, fresh.name)
    }
}
