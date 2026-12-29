package co.datapipelines.pages.store

import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** The installed `migrate` under custodian consent, on both witness backends and one real content primary. */
class PagesStoreMigrationPostgresTest {
    @TempDir
    lateinit var temp: Path

    @ParameterizedTest(name = "{0}")
    @EnumSource(MatrixWitnessBackend::class)
    fun `a selection change is proposed, approved and only then installed`(backend: MatrixWitnessBackend) {
        PagesStoreRig(backend, temp).use { rig ->
            rig.enroll()
            succeed(rig.migrateVirgin())
            rig.repin()
            val ordinary = PagesStoreRig.document(succeed(rig.migrateRegistered()))
            ordinary["settlement_version"] shouldBe null

            rig.selectSettlement(1L)
            val before = Files.readAllBytes(rig.fx.registry)
            val head = rig.fx.readWitnessHead().head
            refused(rig.migrateRegistered(), "page.conflict")
            val proposal = Files.readAllBytes(rig.sidecar("proposal"))
            refused(rig.migrateRegistered(), "page.conflict")
            Files.readAllBytes(rig.sidecar("proposal")) shouldBe proposal
            Files.readAllBytes(rig.fx.registry) shouldBe before
            rig.fx.readWitnessHead().head shouldBe head
            settlementInstalled(rig) shouldBe false

            rig.script.approve().exitCode shouldBe 0
            val migrated = PagesStoreRig.document(succeed(rig.migrateRegistered()))
            migrated["settlement_version"] shouldBe 1L
            migrated["pin_appended"] shouldBe true
            settlementInstalled(rig) shouldBe true
            rig.record.bindings.values
                .single() shouldBe SettlementPackage.V1
            Files.readAllBytes(rig.fx.peer2) shouldBe Files.readAllBytes(rig.fx.registry)
            rig.fx.reconciliationPort().lookupRegisteredMigrationPin(rig.workspace, rig.binding, 1L)?.dedicatedLogin shouldBe rig.writer

            rig.repin()
            PagesStoreRig.document(succeed(rig.migrateRegistered()))["pin_appended"] shouldBe false
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(MatrixWitnessBackend::class)
    fun `a format-1 registry is converted only as approved and only while its history is proved`(backend: MatrixWitnessBackend) {
        PagesStoreRig(backend, temp).use { rig ->
            rig.enroll()
            succeed(rig.migrateVirgin())
            downgrade(rig)
            val legacy = Files.readAllBytes(rig.fx.registry)
            refused(rig.fx.runCli(listOf("hold", "--workspace", "${rig.workspace}")), "page.recovery_hold")
            refused(rig.migrateRegistered(), "page.conflict")
            Files.readAllBytes(rig.fx.registry) shouldBe legacy
            val proposal = WitnessCoordinates.document(Files.readAllBytes(rig.sidecar("proposal")))
            proposal["prior"] shouldBe "format-1"
            proposal["proposed"] shouldBe null

            // A reservation whose live marker belongs to another binding proves nothing, even once approved.
            rig.script.approve().exitCode shouldBe 0
            markerBinding(rig, UUID.randomUUID())
            refused(rig.migrateRegistered(), "page.recovery_hold")
            Files.readAllBytes(rig.fx.registry) shouldBe legacy
            markerBinding(rig, rig.binding)

            PagesStoreRig.document(succeed(rig.migrateRegistered()))["settlement_version"] shouldBe null
            rig.record.generation shouldBe proposal["expected_generation"] as Long + 1L
            rig.record.bindings.values
                .single() shouldBe SettlementPackage.ORDINARY
            Files.readAllBytes(rig.fx.peer1) shouldBe Files.readAllBytes(rig.fx.registry)
            Files.exists(rig.sidecar("accepted")) shouldBe false
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(MatrixWitnessBackend::class)
    fun `an approval interrupted before its peers were written is finished by the next run`(backend: MatrixWitnessBackend) {
        PagesStoreRig(backend, temp).use { rig ->
            rig.enroll()
            succeed(rig.migrateVirgin())
            rig.repin()
            rig.selectSettlement(1L)
            refused(rig.migrateRegistered(), "page.conflict")
            Files.move(rig.sidecar("proposal"), rig.sidecar("accepted"))
            val tuple: BindingTuple =
                rig.record.bindings.keys
                    .single()
            MigrationCustody.publishConfirmedSelection(
                rig.fx.registry,
                rig.fx.currentPin(),
                MigrationCustody.updateSelection(rig.record, tuple, SettlementPackage.V1),
            )
            rig.repin()
            PagesStoreRig.document(succeed(rig.migrateRegistered()))["pin_appended"] shouldBe true
            Files.readAllBytes(rig.fx.peer1) shouldBe Files.readAllBytes(rig.fx.registry)
            Files.exists(rig.sidecar("accepted")) shouldBe false
        }
    }

    private fun PagesStoreRig.sidecar(name: String): Path = fx.registry.resolveSibling("${fx.registry.fileName}.migration-$name.json")

    /** Rewrites the registry and both peers as the closed format-1 file an earlier release left behind. */
    private fun downgrade(rig: PagesStoreRig) {
        val current = WitnessCoordinates.document(Files.readAllBytes(rig.fx.registry))
        val reservations = (current["reservations"] as List<*>).map { (it as Map<*, *>) - "settlement_version" }
        val legacy = WitnessCoordinates.encode(current + mapOf("format" to 1L, "reservations" to reservations))
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(legacy))
        val pin = RegistryPin(current["generation"] as Long, digest)
        listOf(rig.fx.registry, rig.fx.peer1, rig.fx.peer2).forEach { Files.write(it, legacy) }
        rig.fx.writeActiveAuthority(pin, epoch = 1L)
        rig.fx.publishPeerReceipts(pin, epoch = 1L)
        check(runCatching { RegistryCodec.decode(legacy) }.isFailure)
    }

    private fun markerBinding(
        rig: PagesStoreRig,
        binding: UUID,
    ) {
        rig.admin().use { db ->
            db.createStatement().use { it.execute("UPDATE \"${rig.schema}\".content_store_state SET binding_id = '$binding'") }
        }
    }

    private fun settlementInstalled(rig: PagesStoreRig): Boolean =
        rig.admin().use { it.single("SELECT count(*) FROM pg_namespace WHERE nspname = 'dp_settlement'") } == "1"

    private fun succeed(result: CliResult): CliResult {
        result.stderr shouldBe ""
        result.exitCode shouldBe 0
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
}
