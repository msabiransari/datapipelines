package co.datapipelines.pages.store

import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.LegacyRegistry
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessLocation
import java.nio.file.Path
import java.sql.Connection
import java.util.UUID

/**
 * Converts a format-1 registry once a custodian has approved the exact successor. Every current reservation is proved
 * against its protected target, live physical identity and witnessed markers before the proposal is prepared.
 */
internal class RegistryConversion(
    private val profile: StoreProfile,
    private val mounts: MountedCredentials,
    private val backend: DeploymentWitness,
    private val registry: Path,
    private val sessions: SourceSessions,
    private val distribute: (RegistryPin) -> Unit,
) {
    /** Every protected target the proof will contact, so all of them can be charged before the first. */
    fun targets(legacy: LegacyRegistry): List<WitnessLocation.Postgres> = current(legacy).map { endpoint(it).database }.distinct()

    fun convert(
        legacy: LegacyRegistry,
        pin: RegistryPin,
        tuple: BindingTuple,
        desired: SettlementPackage,
    ): RegistryPin {
        val evidence = current(legacy).associateWith(::prove)
        val custodian = RegistryCustodian(registry)
        val authority =
            MigrationAuthority(
                pin = pin,
                selections = legacy.reservations.associateWith { SettlementPackage.HISTORICAL_UNKNOWN },
                legacy = true,
                successor = { custodian.prepareUpgrade(pin, evidence) },
                publish = { approved ->
                    check(RegistryCodec.encode(custodian.prepareUpgrade(pin, evidence)).contentEquals(RegistryCodec.encode(approved)))
                    custodian.upgrade(pin, evidence)
                },
                distribute = distribute,
            )
        return MigrationCustody(registry).settle(authority, tuple, desired)
    }

    private fun current(legacy: LegacyRegistry) = legacy.reservations.filter { it.installationId == profile.installation }

    private fun endpoint(tuple: BindingTuple): StoreEndpoint =
        profile.targets.values.singleOrNull { it.database == tuple.target.server } ?: throw StoreRefusal(StoreFailure.HOLD)

    private fun prove(tuple: BindingTuple): SettlementPackage {
        val endpoint = endpoint(tuple)
        val reference = endpoint.readerRef ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val reader = mounts.login(CredentialPurpose.READER, reference, ::DatabaseLogin)
        val observed = sessions.open(endpoint.database, reader).use { observe(it, endpoint.database.schema) }
        requireHistory(observed.systemIdentifier == tuple.target.systemIdentifier)
        requireHistory(matchesHistory(tuple, observed.content))
        return endpoint.selection
    }

    private fun matchesHistory(
        tuple: BindingTuple,
        live: LiveContent?,
    ): Boolean {
        val scope = ContinuityScope(tuple.installationId, tuple.workspaceId)
        val prefix = backend.workspaces.observe(scope)
        val markers = prefix.markers
        val member = markers?.metadata?.store?.takeIf { it.bindingId == tuple.bindingId }
        val settled = markers?.metadata?.committedSequence ?: 0L
        return prefix.pending == null &&
            when {
                live == null -> member == null
                live.workspace != tuple.workspaceId || live.binding != tuple.bindingId -> false
                member != null -> markers.content == live.marker(scope, member)
                else -> live.unused || live.sequence <= settled
            }
    }

    private class Observation(
        val systemIdentifier: String,
        val content: LiveContent?,
    )

    private class LiveContent(
        val workspace: UUID,
        val binding: UUID,
        val sequence: Long,
        val epoch: Long,
    ) {
        val unused: Boolean get() = sequence == 0L && epoch == 0L

        fun marker(
            scope: ContinuityScope,
            store: StoreParticipant,
        ) = ContentMarker(scope, store, sequence, epoch)
    }

    /** An absent namespace is the verified interruption before content DDL, not a missing participant. */
    private fun observe(
        db: Connection,
        schema: String,
    ): Observation {
        val present =
            db.prepareStatement("SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ?").use { st ->
                st.setString(1, schema)
                st.executeQuery().use { it.next() }
            }
        if (!present) return Observation(identifier(db, "SELECT system_identifier::text FROM pg_catalog.pg_control_system()"), null)
        val quoted = "\"" + schema.replace("\"", "\"\"") + "\""
        val content =
            db.prepareStatement("SELECT workspace_id, binding_id, committed_sequence, epoch FROM $quoted.workspace_marker_view").use { st ->
                st.executeQuery().use { rs ->
                    requireHistory(rs.next())
                    LiveContent(
                        rs.getObject("workspace_id", UUID::class.java),
                        rs.getObject("binding_id", UUID::class.java),
                        rs.getLong("committed_sequence"),
                        rs.getLong("epoch"),
                    )
                }
            }
        return Observation(identifier(db, "SELECT $quoted.system_identifier()"), content)
    }

    private fun identifier(
        db: Connection,
        sql: String,
    ): String =
        db.prepareStatement(sql).use { st ->
            st.executeQuery().use { rs ->
                check(rs.next())
                rs.getString(1)
            }
        }
}
