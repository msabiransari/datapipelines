package co.datapipelines.pages.store

import co.datapipelines.application.pages.EnrolledStartup
import co.datapipelines.application.pages.PagesContentStorePools
import co.datapipelines.application.pages.SiteContentStoreService
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.StoreRole
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** The two boundaries that the installed `migrate --binding` owns (r3 H.2.2 d3 and d5(5)), on both witness backends. */
class PagesStoreCompatibilityPostgresTest {
    @TempDir
    lateinit var temp: Path

    @ParameterizedTest(name = "{0}")
    @EnumSource(MatrixWitnessBackend::class)
    fun `d3 a missing, invalid or journal-1 fleet refuses the settlement migration before it leaves a trace`(
        backend: MatrixWitnessBackend,
    ) {
        PagesStoreRig(backend, temp).use { rig ->
            rig.enroll()
            val wide = rig.fx.fleetEnvironment()
            rig.fx.environment -= wide.keys
            succeed(rig.migrateVirgin())
            rig.repin()
            PagesStoreRig.document(succeed(rig.migrateRegistered()))["settlement_version"] shouldBe null

            rig.selectSettlement(1L)
            val before = traces(rig)
            val capabilities = Files.readString(rig.fx.fleetFile)
            val narrow = capabilities.replace(Regex("\"witness-journal\"\\s*:\\s*\\[1,\\s*2]"), "\"witness-journal\":[1,1]")
            check(narrow != capabilities)
            val refusals =
                listOf(
                    Triple("missing", emptyMap(), "page.unavailable"),
                    Triple("not a fleet", fleet("{}"), "page.unavailable"),
                    Triple("other digest", wide + (DIGEST to "0".repeat(64)), "page.unavailable"),
                    Triple("journal-1", fleet(narrow), "page.incompatible"),
                )
            for ((name, environment, code) in refusals) {
                withClue(name) {
                    refused(rig.migrateRegistered(environment), code)
                    traces(rig) shouldBe before
                }
            }

            refused(rig.migrateRegistered(wide), "page.conflict")
            rig.script.approve().exitCode shouldBe 0
            PagesStoreRig.document(succeed(rig.migrateRegistered(wide)))["pin_appended"] shouldBe true
            traces(rig).filterKeys { it != "proposal" }.forEach { (name, value) ->
                withClue(name) { (value == before[name]) shouldBe false }
            }
            rig.fx
                .readWitnessHead()
                .head.sequence shouldBe (before["witness"] as Long) + 1
        }
    }

    /** Everything the settlement migration may write: the schema, the registry, the consent and the witness. */
    private fun traces(rig: PagesStoreRig): Map<String, Any?> =
        mapOf(
            "settlement schema" to rig.admin().use { it.single("SELECT count(*) FROM pg_namespace WHERE nspname = 'dp_settlement'") },
            "registry" to Files.readString(rig.fx.registry),
            "peers" to listOf(rig.fx.peer1, rig.fx.peer2).map(Files::readString),
            "proposal" to Files.exists(rig.sidecar("proposal")),
            "witness" to
                rig.fx
                    .readWitnessHead()
                    .head.sequence,
        )

    @ParameterizedTest(name = "{0}")
    @EnumSource(MatrixWitnessBackend::class)
    fun `d5-5 an unsupported physical store refuses startup without a pool and serves again after the installed migrate`(
        backend: MatrixWitnessBackend,
    ) {
        PagesStoreRig(backend, temp).use { rig ->
            rig.enroll()
            succeed(rig.migrateVirgin())
            rig.repin()
            rig.fx.publishPeerReceipts(rig.fx.currentPin(), epoch = 1L)
            WitnessedWorkspace(rig).run {
                open()
                attach()
            }
            startup(rig) { pools, start ->
                start()
                pools.isAttached(rig.binding) shouldBe true
            }

            physicalLevel(rig, 2)
            val before = traces(rig)
            startup(rig) { pools, start ->
                val refusal = shouldThrowAny { start() }
                refusal.message.orEmpty() shouldContain "dp-pages-store migrate --binding ${rig.binding}"
                pools.isAttached(rig.binding) shouldBe false
                pools.activeCount() shouldBe 0
                pools.reservedCapacity() shouldBe 0
                sessions(rig) shouldBe 0
            }
            refused(rig.migrateRegistered(), "page.incompatible")
            traces(rig) shouldBe before
            level(rig) shouldBe "2"

            physicalLevel(rig, 1)
            succeed(rig.migrateRegistered())
            startup(rig) { pools, start ->
                start()
                pools.isAttached(rig.binding) shouldBe true
                pools.withConnection(rig.binding, StoreRole.READER) { it.single("SELECT 1") } shouldBe "1"
            }
        }
    }

    /** One process start over the stores that the metadata names: its own pools, closed when the process ends. */
    private fun startup(
        rig: PagesStoreRig,
        process: (PagesContentStorePools, () -> Unit) -> Unit,
    ) {
        val fleet = PagesCapabilities.decode(Files.readAllBytes(rig.fx.fleetFile))
        val metadata = rig.servingMetadata()
        val jdbc = JdbcTemplate(metadata)
        PagesContentStorePools(connectionLimit = 6, defaultDeadlineMs = DEADLINE_MS).use { pools ->
            val service =
                SiteContentStoreService(
                    serving(rig).continuity(fleet, jdbc, pools.asMarkerProbe()),
                    serving(rig).authority(),
                    TransactionTemplate(DataSourceTransactionManager(metadata)),
                    jdbc,
                    MountedLogins(rig),
                    pools,
                    serving(rig)::verifiedRegistry,
                )
            process(pools) { service.verifyStartupBindings(fleet) }
        }
    }

    private var peer: EnrolledStartup? = null

    private fun serving(rig: PagesStoreRig) = peer ?: rig.fx.servingStartup(rig.fx.peer1).also { peer = it }

    /** The logins of the deployment. The envelope format has its own tests in the application module. */
    private class MountedLogins(
        private val rig: PagesStoreRig,
    ) : ContentStoreCredentials {
        override fun resolve(
            role: StoreRole,
            reference: String,
        ): StoreLogin = login(role)

        override fun encrypt(
            workspaceId: UUID,
            bindingId: UUID,
            credentialGeneration: Long,
            role: StoreRole,
            login: StoreLogin,
        ): ByteArray = error("A startup stores no credential")

        override fun decrypt(
            workspaceId: UUID,
            bindingId: UUID,
            credentialGeneration: Long,
            role: StoreRole,
            envelope: ByteArray,
        ): StoreLogin = login(role)

        private fun login(role: StoreRole) = rig.contentLogin(if (role == StoreRole.READER) rig.reader else rig.writer)
    }

    /** A store that a later release left at another level; the shipped check admits only the levels it knows. */
    private fun physicalLevel(
        rig: PagesStoreRig,
        level: Int,
    ) = rig.admin().use { db ->
        db.createStatement().use {
            it.execute("ALTER TABLE \"${rig.schema}\".content_store_state DROP CONSTRAINT IF EXISTS $LEVEL_CHECK")
            it.execute("UPDATE \"${rig.schema}\".content_store_state SET schema_version = $level")
            if (level == 1) {
                it.execute(
                    "ALTER TABLE \"${rig.schema}\".content_store_state ADD CONSTRAINT $LEVEL_CHECK CHECK (schema_version = 1)",
                )
            }
        }
    }

    private fun level(rig: PagesStoreRig) =
        rig.admin().use { it.single("SELECT schema_version FROM \"${rig.schema}\".content_store_state") }

    private fun sessions(rig: PagesStoreRig): Int =
        rig.admin().use {
            it.single("SELECT count(*) FROM pg_stat_activity WHERE usename IN ('${rig.reader}', '${rig.writer}')").toInt()
        }

    private fun fleet(document: String): Map<String, String> {
        val file = Files.writeString(temp.resolve("fleet-${UUID.randomUUID()}.json"), document)
        return mapOf(FILE to file.toString(), DIGEST to SignedManifest.sha256Hex(Files.readAllBytes(file)))
    }

    private fun succeed(result: CliResult): CliResult {
        withClue(result.stderr) { result.exitCode shouldBe 0 }
        return result
    }

    private fun refused(
        result: CliResult,
        code: String,
    ) {
        result.stderr shouldBe "{\"code\":\"$code\"}\n"
        result.stdout shouldBe ""
        result.exitCode shouldBe 1
    }

    private companion object {
        const val FILE = "DP_PAGES_FLEET_CAPABILITIES_FILE"
        const val DIGEST = "DP_PAGES_FLEET_CAPABILITIES_SHA256"
        const val LEVEL_CHECK = "content_store_state_schema_version_check"
        const val DEADLINE_MS = 1000L
    }
}
