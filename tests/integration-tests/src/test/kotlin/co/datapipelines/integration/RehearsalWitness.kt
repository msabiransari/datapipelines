package co.datapipelines.integration

import co.datapipelines.application.pages.EnrolledStartup
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.ServingAdmission
import co.datapipelines.pages.witness.ServingReceipt
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** One enrolled installation outside every database of the V84 rehearsal: a published registry and a directory journal. */
internal class RehearsalWitness(
    root: Path,
) {
    val fleet =
        PagesCapabilities.decode(
            requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() },
        )
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val location = WitnessLocation.Directory(Files.createDirectory(root.resolve("journal")))
    private val registry = Files.createDirectory(root.resolve("custody")).resolve("registry.json")
    private val journal get() = DirectoryWitness(location.path, identity)

    /** The serving process stops, as a killed one does, just before it appends this kind; null while nothing stops it. */
    var stopBefore: WitnessKind? = null
    val authority =
        WorkspaceAuthority({ visit -> journal.replay(visit) }, { expected, fence, kind, body ->
            if (kind == stopBefore) throw ProcessStopped()
            journal.advance(expected, fence, kind, body)
        })

    init {
        Files.createFile(location.path.resolve("writer.lock"))
        val custodian = RegistryCustodian(registry)
        val virgin = custodian.first(record(1, EnrollmentPhase.ENROLLING))
        val published = custodian.update(virgin) { record(2, EnrollmentPhase.ACTIVE) }
        journal.provision(1L, seed(virgin, published))
        Files.write(registry.resolveSibling("registry.json.admission"), receipt(published))
    }

    fun scope(workspace: UUID) = ContinuityScope(identity.installation, workspace)

    fun prefix(workspace: UUID): WorkspacePrefix = authority.observe(scope(workspace))

    /** The startup of the build under test. */
    fun startup() = EnrolledStartup(identity.installation, WitnessTarget(location, null), registry)

    /**
     * What a V83 binary decides at startup, written out here so that no V84 code answers for it: its projection of four
     * marker columns, and a member that is held or ready with exactly that marker.
     */
    fun verifyAsV83(metadata: JdbcTemplate) {
        val receipt = ServingReceipt.read(registry, identity.installation, location)
        val admission =
            ServingAdmission(
                registry,
                receipt.pin,
                receipt.identity,
                receipt.witness,
                receipt.epoch,
                receipt.admission,
                receipt.directory(),
            )
        admission.verify(fleet) { record, head ->
            val members = admission.members(head)
            check(members.all { it.installationId == record.installation }) { "V83 startup: a foreign member" }
            val observed = metadata.query(V83_PROJECTION) { row, _ -> row.getObject(1, UUID::class.java) to marker(row) }.toMap()
            val unwitnessed = observed.keys - members.map { it.workspaceId }.toSet()
            check(unwitnessed.isEmpty()) { "V83 startup: metadata without a member" }
            members.forEach { scope ->
                val prefix = admission.prefix(scope, head)
                val ready = prefix.state == WorkspacePrefix.State.READY && prefix.markers?.metadata == observed[scope.workspaceId]
                check(ready || prefix.state == WorkspacePrefix.State.HELD) { "V83 startup: ${prefix.state}" }
            }
        }
    }

    private fun marker(row: java.sql.ResultSet): MetadataMarker? {
        val owner = row.getObject("installation_id", UUID::class.java) ?: return null
        val binding = row.getObject("binding_id", UUID::class.java)
        return MetadataMarker(
            ContinuityScope(owner, row.getObject("workspace_id", UUID::class.java)),
            row.getLong("committed_sequence"),
            row.getLong("metadata_epoch"),
            binding?.let { StoreParticipant(it, row.getLong("binding_generation")) },
        )
    }

    private fun record(
        generation: Long,
        phase: EnrollmentPhase,
    ) = EnrollmentRecord(generation, identity.installation, phase, false, location, emptyMap(), emptyList())

    private fun receipt(pin: RegistryPin): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "format" to 1L,
                "installation_id" to identity.installation.toString(),
                "witness_id" to identity.witness.toString(),
                "witness_target" to WitnessCoordinates.fields(location),
                "epoch" to 1L,
                "admission" to 1L,
                "generation" to pin.generation,
                "digest" to pin.digest,
            ),
        )

    /** The closed first-enrollment evidence the operator command journals before activation. */
    private fun seed(
        before: RegistryPin,
        after: RegistryPin,
    ): ByteArray {
        val attempt =
            mapOf(
                "format" to 1L,
                "installation_id" to identity.installation.toString(),
                "attempt_id" to UUID.randomUUID().toString(),
                "predecessor_digest" to null,
            )
        val requirements =
            mapOf(
                "required_ids" to emptyList<String>(),
                "schema_floors" to emptyMap<String, Long>(),
                "writer_floors" to emptyMap<String, Long>(),
                "active_pins" to emptyList<String>(),
                "rollback_pins" to emptyList<String>(),
            )
        val evidence =
            mapOf(
                "witness_id" to identity.witness.toString(),
                "predecessor_sequence" to null,
                "predecessor_fence" to null,
                "epoch" to 1L,
                "admission_generation" to 1L,
                "before_generation" to before.generation,
                "before_digest" to before.digest,
                "after_generation" to after.generation,
                "after_digest" to after.digest,
                "seed" to attempt + requirements,
            )
        return WitnessCoordinates.encode(attempt + evidence)
    }

    private companion object {
        val V83_PROJECTION =
            """
            SELECT w.workspace_id, m.installation_id, m.committed_sequence, m.metadata_epoch, m.binding_id, m.binding_generation
              FROM (SELECT workspace_id FROM public.site_continuity
                    UNION SELECT workspace_id FROM public.sites
                    UNION SELECT workspace_id FROM public.site_content_stores) w
              LEFT JOIN public.site_continuity m USING (workspace_id)
            """.trimIndent()
    }
}

/** The process stopped here: not even its own recovery runs. */
internal class ProcessStopped : Error("the process stopped")
