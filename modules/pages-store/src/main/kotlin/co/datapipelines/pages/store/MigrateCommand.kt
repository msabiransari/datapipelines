package co.datapipelines.pages.store

import co.datapipelines.pages.ContentStoreContract
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.LegacyRegistry
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.RegisteredMigrationPin
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID

/**
 * Implements both `dp-pages-store migrate` forms (A1 & Section H `d3`):
 * - Virgin: `migrate --workspace <uuid> --binding <uuid> --target <alias> --migrator-secret-ref <ref>`
 * - Registered: `migrate --binding <uuid> --migrator-secret-ref <ref>`
 */
internal class MigrateCommand(
    private val profile: StoreProfile,
    private val authority: EnrollmentAuthority,
    private val backend: DeploymentWitness,
    private val environment: Map<String, String>,
    private val registry: Path,
    private val registryPin: RegistryPin? = authority.registry,
    private val sessions: SourceSessions = SourceSessions(environment),
    private val publishPeers: (RegistryPin) -> List<Path>,
) {
    /**
     * A format-1 registry is converted under custodian consent before either form runs. The converted registry then
     * carries the selection this command needs, so the ordinary path continues under the new pin.
     */
    fun executeLegacy(
        action: StoreAction.Migrate,
        legacy: LegacyRegistry,
        logins: Map<String, DatabaseLogin>,
        mounts: MountedCredentials,
    ): String =
        sessions.use {
            val pin = registryPin ?: throw StoreRefusal(StoreFailure.HOLD)
            val (endpoint, reserved) = legacyEndpoint(action, legacy)
            if (endpoint.selection == SettlementPackage.V1 && action.target == null) preflightSettlementV1()
            val conversion = RegistryConversion(profile, mounts, backend, registry, sessions) { publishPeers(it) }
            sessions.admit(conversion.targets(legacy) + endpoint.database, legacy.reservations)
            val tuple = legacyTuple(action, reserved, endpoint, requireNotNull(logins["migrator"]))
            val converted = conversion.convert(legacy, pin, tuple, endpoint.selection)
            continueUnder(converted, action, logins)
        }

    private fun continueUnder(
        converted: RegistryPin,
        action: StoreAction.Migrate,
        logins: Map<String, DatabaseLogin>,
    ): String =
        MigrateCommand(profile, authority, backend, environment, registry, converted, sessions, publishPeers)
            .execute(action, RegistryReader.verified(registry, converted), logins)

    /** The protected target of the named binding, with its reservation when it has one. */
    private fun legacyEndpoint(
        action: StoreAction.Migrate,
        legacy: LegacyRegistry,
    ): Pair<StoreEndpoint, BindingTuple?> {
        val reserved = legacy.reservations.singleOrNull { it.bindingId == action.binding }
        if (action.target != null) return requirePresent(profile.targets[action.target], StoreFailure.UNAVAILABLE) to reserved
        val tuple = requirePresent(reserved?.takeIf { it.installationId == profile.installation }, StoreFailure.CONFLICT)
        val endpoint = profile.targets.values.singleOrNull { it.database == tuple.target.server }
        return requirePresent(endpoint, StoreFailure.UNAVAILABLE) to tuple
    }

    /** A virgin target that has no reservation yet is identified by its live answer. */
    private fun legacyTuple(
        action: StoreAction.Migrate,
        reserved: BindingTuple?,
        endpoint: StoreEndpoint,
        migrator: DatabaseLogin,
    ): BindingTuple {
        val workspace = action.workspace ?: return requirePresent(reserved, StoreFailure.CONFLICT)
        val live = readLiveSystemIdentifier(endpoint.database, migrator)
        sessions.confirm(endpoint.database, live)
        val tuple = BindingTuple(profile.installation, workspace, action.binding, PhysicalTarget(endpoint.database, live))
        requireStore(reserved == null || reserved == tuple, StoreFailure.CONFLICT)
        return tuple
    }

    fun execute(
        action: StoreAction.Migrate,
        record: EnrollmentRecord,
        logins: Map<String, DatabaseLogin>,
    ): String {
        val reader = requireNotNull(logins["reader"])
        val writer = requireNotNull(logins["writer"])
        val migrator = requireNotNull(logins["migrator"])
        return sessions.use {
            if (action.workspace != null && action.target != null) {
                executeVirgin(action, record, reader, writer, migrator)
            } else {
                executeRegistered(action, record, reader, writer, migrator)
            }
        }
    }

    private fun executeVirgin(
        action: StoreAction.Migrate,
        record: EnrollmentRecord,
        reader: DatabaseLogin,
        writer: DatabaseLogin,
        migrator: DatabaseLogin,
    ): String {
        val workspaceId = requireNotNull(action.workspace)
        val targetAlias = requireNotNull(action.target)
        val endpoint = profile.targets[targetAlias] ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val sqlBundle = loadVerifiedContentSql()
        sessions.admit(listOf(endpoint.database), record.bindings.keys)
        val sysId = readLiveSystemIdentifier(endpoint.database, migrator)
        sessions.confirm(endpoint.database, sysId)
        val witnessPrimary = authority.pins["system_identifier"] as? String
        requireStore(witnessPrimary == null || witnessPrimary != sysId, StoreFailure.CONFLICT)

        val candidateTuple =
            BindingTuple(
                installationId = profile.installation,
                workspaceId = workspaceId,
                bindingId = action.binding,
                target = PhysicalTarget(endpoint.database, sysId),
            )
        val desiredSelection = endpoint.selection
        reserveVirginBinding(record, candidateTuple, desiredSelection, sysId, endpoint.database)
        applyOrVerifyVirginContentSchema(endpoint, workspaceId, action.binding, migrator, sqlBundle)
        verifyRoleProbes(endpoint, sysId, workspaceId, action.binding, sqlBundle.checksum, reader, writer)

        return WitnessCoordinates
            .encode(
                mapOf(
                    "workspace_id" to workspaceId.toString(),
                    "binding_id" to action.binding.toString(),
                    "target" to targetAlias,
                    "schema_level" to ContentStoreContract.SCHEMA.toLong(),
                    "system_identifier" to sysId,
                ),
            ).decodeToString()
    }

    private fun reserveVirginBinding(
        record: EnrollmentRecord,
        candidateTuple: BindingTuple,
        desiredSelection: SettlementPackage,
        sysId: String,
        database: WitnessLocation.Postgres,
    ) {
        val reserved = candidateTuple in record.bindings
        if (reserved || MigrationCustody(registry).recovers(candidateTuple.bindingId)) {
            settleSelection(record, candidateTuple, desiredSelection)
        }
        if (reserved) return
        val bindingCollision = record.bindings.keys.any { it.bindingId == candidateTuple.bindingId }
        val physicalCollision =
            record.bindings.keys.any {
                it.target.systemIdentifier == sysId &&
                    it.target.server.database == database.database &&
                    it.target.server.schema == database.schema
            }
        requireStore(!bindingCollision && !physicalCollision, StoreFailure.CONFLICT)
        val expectedPin = registryPin ?: throw StoreRefusal(StoreFailure.HOLD)
        val updated = MigrationCustody.addReservation(record, candidateTuple, desiredSelection)
        val nextPin = MigrationCustody.publishDirect(registry, expectedPin, updated)
        publishPeers(nextPin)
    }

    private fun executeRegistered(
        action: StoreAction.Migrate,
        record: EnrollmentRecord,
        reader: DatabaseLogin,
        writer: DatabaseLogin,
        migrator: DatabaseLogin,
    ): String {
        val entry =
            record.bindings.entries.singleOrNull {
                it.key.bindingId == action.binding && it.key.installationId == profile.installation
            } ?: throw StoreRefusal(StoreFailure.CONFLICT)
        val tuple = entry.key
        val endpoint =
            profile.targets.values.singleOrNull { it.database == tuple.target.server }
                ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val desiredSelection = endpoint.selection

        if (desiredSelection == SettlementPackage.V1) {
            preflightSettlementV1()
        }
        val sqlBundle = loadVerifiedContentSql()
        sessions.admit(listOf(endpoint.database), listOf(tuple))
        val liveSysId = readLiveSystemIdentifier(endpoint.database, migrator)
        requireStore(liveSysId == tuple.target.systemIdentifier, StoreFailure.HOLD)
        verifyExistingContentSchema(endpoint, tuple, migrator, sqlBundle)
        settleSelection(record, tuple, desiredSelection)
        verifyRoleProbes(endpoint, liveSysId, tuple.workspaceId, tuple.bindingId, sqlBundle.checksum, reader, writer)

        val pinAppended =
            if (desiredSelection == SettlementPackage.V1) {
                installAndPinSettlementV1(endpoint, tuple, migrator, writer)
            } else {
                false
            }
        return WitnessCoordinates
            .encode(
                mapOf(
                    "workspace_id" to tuple.workspaceId.toString(),
                    "binding_id" to tuple.bindingId.toString(),
                    "schema_level" to ContentStoreContract.SCHEMA.toLong(),
                    "settlement_version" to if (desiredSelection == SettlementPackage.V1) 1L else null,
                    "system_identifier" to liveSysId,
                    "pin_appended" to pinAppended,
                ),
            ).decodeToString()
    }

    private fun preflightSettlementV1() {
        val fleet = readFleetOrRefuse()
        val journalRange = fleet.schemas["witness-journal"]
        requireStore(journalRange != null && 2 in journalRange, StoreFailure.INCOMPATIBLE)
        verifyCustodyReadyOrRefuse()
    }

    private fun readFleetOrRefuse(): co.datapipelines.pages.PagesCapabilities =
        try {
            EnrollmentFleet.read(environment)
        } catch (_: Exception) {
            throw StoreRefusal(StoreFailure.UNAVAILABLE)
        }

    private fun verifyCustodyReadyOrRefuse() {
        val writerPort = backend.custodyWriter ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        try {
            backend.verifyCustodyIfPresent()
            writerPort.invoke()
        } catch (_: Exception) {
            throw StoreRefusal(StoreFailure.UNAVAILABLE)
        }
    }

    private fun settleSelection(
        record: EnrollmentRecord,
        tuple: BindingTuple,
        desiredSelection: SettlementPackage,
    ) {
        val pin = registryPin ?: throw StoreRefusal(StoreFailure.HOLD)
        val authority =
            MigrationAuthority(
                pin = pin,
                selections = record.bindings,
                legacy = false,
                successor = { MigrationCustody.updateSelection(record, tuple, desiredSelection) },
                publish = { MigrationCustody.publishConfirmedSelection(registry, pin, it) },
                distribute = { publishPeers(it) },
            )
        MigrationCustody(registry).settle(authority, tuple, desiredSelection)
    }

    private fun installAndPinSettlementV1(
        endpoint: StoreEndpoint,
        tuple: BindingTuple,
        migrator: DatabaseLogin,
        writer: DatabaseLogin,
    ): Boolean {
        val f02 = loadVerifiedSettlementSql()
        val prefix = backend.workspaces.observe(ContinuityScope(profile.installation, tuple.workspaceId))
        val bindingGeneration =
            prefix.markers
                ?.metadata
                ?.store
                ?.takeIf { it.bindingId == tuple.bindingId }
                ?.generation ?: 1L
        val custody = requirePresent(backend.custodyWriter?.invoke(), StoreFailure.UNAVAILABLE)
        val port = requirePresent(backend.reconciliationPort?.invoke(), StoreFailure.UNAVAILABLE)

        installSettlementSchema(endpoint.database, migrator, f02)
        val (installedAt, contractVersion) = probeSettlementWriter(endpoint.database, writer)
        val existingPin = port.lookupRegisteredMigrationPin(tuple.workspaceId, tuple.bindingId, bindingGeneration)
        if (existingPin != null) {
            val exact =
                existingPin.installedAt == installedAt &&
                    existingPin.writerContractVersion == contractVersion &&
                    existingPin.dedicatedLogin == writer.username
            requireStore(exact, StoreFailure.HOLD)
            return false
        }
        val head = requirePresent(backend.read()?.head, StoreFailure.HOLD)
        custody.appendRegisteredMigrationPin(
            head,
            RegisteredMigrationPin(
                installationId = profile.installation,
                workspaceId = tuple.workspaceId,
                bindingId = tuple.bindingId,
                bindingGeneration = bindingGeneration,
                operationId = UUID.randomUUID(),
                installedAt = installedAt,
                writerContractVersion = contractVersion,
                dedicatedLogin = writer.username,
            ),
        )
        return true
    }

    private fun installSettlementSchema(
        database: WitnessLocation.Postgres,
        migrator: DatabaseLogin,
        f02: VerifiedSql,
    ) {
        sessions.open(database, migrator).use { db ->
            executeSettlementDdlTx(db, f02)
        }
    }

    private fun executeSettlementDdlTx(
        db: Connection,
        f02: VerifiedSql,
    ) {
        db.autoCommit = false
        try {
            if (!namespaceExists(db, "dp_settlement")) {
                db.createStatement().use { it.execute(f02.installSql) }
            }
            db.createStatement().use { it.execute(f02.verifySql) }
            db.commit()
        } catch (_: SQLException) {
            runCatching { db.rollback() }
            throw StoreRefusal(StoreFailure.UNAVAILABLE)
        }
    }

    private fun probeSettlementWriter(
        database: WitnessLocation.Postgres,
        writer: DatabaseLogin,
    ): Pair<String, Int> =
        sessions.open(database, writer).use { db ->
            val members = queryRuntimeRoleMembers(db)
            requireStore(members == listOf(writer.username), StoreFailure.HOLD)
            querySettlementContract(db)
        }

    private fun queryRuntimeRoleMembers(db: Connection): List<String> =
        db
            .prepareStatement(
                """
                SELECT r.rolname
                  FROM pg_catalog.pg_auth_members m
                  JOIN pg_catalog.pg_roles grp ON grp.oid = m.roleid AND grp.rolname = 'dp_settlement_runtime'
                  JOIN pg_catalog.pg_roles r ON r.oid = m.member
                """.trimIndent(),
            ).use { st ->
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }

    private fun querySettlementContract(db: Connection): Pair<String, Int> =
        db.prepareStatement("SELECT installed_at::text, writer_contract_version FROM dp_settlement.contract").use { st ->
            st.executeQuery().use { rs ->
                requireStore(rs.next(), StoreFailure.HOLD)
                rs.getString(1) to rs.getInt(2)
            }
        }

    private fun applyOrVerifyVirginContentSchema(
        endpoint: StoreEndpoint,
        workspaceId: UUID,
        bindingId: UUID,
        migrator: DatabaseLogin,
        sqlBundle: VerifiedSql,
    ) {
        sessions.open(endpoint.database, migrator).use { db ->
            executeVirginSchemaTx(db, endpoint, workspaceId, bindingId, sqlBundle)
        }
    }

    private fun executeVirginSchemaTx(
        db: Connection,
        endpoint: StoreEndpoint,
        workspaceId: UUID,
        bindingId: UUID,
        sqlBundle: VerifiedSql,
    ) {
        val schema = endpoint.database.schema
        db.autoCommit = false
        try {
            db.createStatement().use { it.execute("SELECT pg_catalog.pg_advisory_xact_lock(7301350, 2)") }
            if (!namespaceExists(db, schema)) {
                val rendered = renderContentInstallSql(sqlBundle, endpoint, workspaceId, bindingId)
                db.createStatement().use { it.execute(rendered) }
            } else {
                verifyPristineState(db, schema, workspaceId, bindingId, sqlBundle.checksum)
            }
            db.commit()
        } catch (refusal: StoreRefusal) {
            runCatching { db.rollback() }
            throw refusal
        } catch (_: Exception) {
            runCatching { db.rollback() }
            throw StoreRefusal(StoreFailure.UNAVAILABLE)
        }
    }

    private fun namespaceExists(
        db: Connection,
        schema: String,
    ): Boolean =
        db.prepareStatement("SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ?)").use { st ->
            st.setString(1, schema)
            st.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }

    private fun renderContentInstallSql(
        sqlBundle: VerifiedSql,
        endpoint: StoreEndpoint,
        workspaceId: UUID,
        bindingId: UUID,
    ): String =
        sqlBundle.installSql
            .replace("\${contentSchema}", endpoint.database.schema)
            .replace("\${workspaceId}", workspaceId.toString())
            .replace("\${bindingId}", bindingId.toString())
            .replace("\${readerRole}", endpoint.reader)
            .replace("\${writerRole}", endpoint.writer)
            .replace("\${schemaChecksum}", sqlBundle.checksum)
            .replaceFirst(Regex("(?m)^BEGIN;\\s*$"), "")
            .replaceFirst(Regex("(?m)^COMMIT;\\s*$"), "")

    private fun verifyPristineState(
        db: Connection,
        schema: String,
        workspaceId: UUID,
        bindingId: UUID,
        expectedChecksum: String,
    ) {
        val q = quoteIdent(schema)
        val sql = "SELECT workspace_id, binding_id, schema_version, checksum, epoch, committed_sequence FROM $q.content_store_state"
        db.prepareStatement(sql).use { st ->
            st.executeQuery().use { rs ->
                requireStore(rs.next(), StoreFailure.CONFLICT)
                val ver = rs.getInt("schema_version")
                requireStore(ver == ContentStoreContract.SCHEMA, StoreFailure.INCOMPATIBLE)
                val identityOk =
                    rs.getObject("workspace_id", UUID::class.java) == workspaceId &&
                        rs.getObject("binding_id", UUID::class.java) == bindingId &&
                        rs.getString("checksum") == expectedChecksum
                val pristine = rs.getLong("epoch") == 0L && rs.getLong("committed_sequence") == 0L
                requireStore(identityOk && pristine, StoreFailure.CONFLICT)
            }
        }
    }

    private fun verifyExistingContentSchema(
        endpoint: StoreEndpoint,
        tuple: BindingTuple,
        migrator: DatabaseLogin,
        sqlBundle: VerifiedSql,
    ) {
        val q = quoteIdent(endpoint.database.schema)
        val sql = "SELECT workspace_id, binding_id, schema_version, checksum FROM $q.content_store_state"
        sessions.open(endpoint.database, migrator).use { db ->
            verifyExistingStateRow(db, sql, tuple, sqlBundle.checksum)
        }
    }

    private fun verifyExistingStateRow(
        db: Connection,
        sql: String,
        tuple: BindingTuple,
        expectedChecksum: String,
    ) {
        db.prepareStatement(sql).use { st ->
            st.executeQuery().use { rs ->
                requireStore(rs.next(), StoreFailure.HOLD)
                requireStore(rs.getInt("schema_version") == ContentStoreContract.SCHEMA, StoreFailure.INCOMPATIBLE)
                val matches =
                    rs.getObject("workspace_id", UUID::class.java) == tuple.workspaceId &&
                        rs.getObject("binding_id", UUID::class.java) == tuple.bindingId &&
                        rs.getString("checksum") == expectedChecksum
                requireStore(matches, StoreFailure.HOLD)
            }
        }
    }

    @Suppress("LongParameterList")
    private fun verifyRoleProbes(
        endpoint: StoreEndpoint,
        expectedSysId: String,
        workspaceId: UUID,
        bindingId: UUID,
        expectedChecksum: String,
        reader: DatabaseLogin,
        writer: DatabaseLogin,
    ) {
        val q = quoteIdent(endpoint.database.schema)
        sessions.open(endpoint.database, reader).use { db ->
            verifyReaderProbe(db, q, expectedSysId, workspaceId, bindingId, expectedChecksum)
        }
        sessions.open(endpoint.database, writer).use { db ->
            requireStore(querySingleText(db, "SELECT $q.system_identifier()") == expectedSysId, StoreFailure.HOLD)
        }
    }

    @Suppress("LongParameterList")
    private fun verifyReaderProbe(
        db: Connection,
        quotedSchema: String,
        expectedSysId: String,
        workspaceId: UUID,
        bindingId: UUID,
        expectedChecksum: String,
    ) {
        requireStore(querySingleText(db, "SELECT $quotedSchema.system_identifier()") == expectedSysId, StoreFailure.HOLD)
        val markerSql = "SELECT workspace_id, binding_id, checksum FROM $quotedSchema.workspace_marker_view"
        db.prepareStatement(markerSql).use { st ->
            st.executeQuery().use { rs ->
                requireStore(rs.next(), StoreFailure.HOLD)
                val matches =
                    rs.getObject("workspace_id", UUID::class.java) == workspaceId &&
                        rs.getObject("binding_id", UUID::class.java) == bindingId &&
                        rs.getString("checksum") == expectedChecksum
                requireStore(matches, StoreFailure.HOLD)
            }
        }
        val baseDenied =
            runCatching {
                db.prepareStatement("SELECT 1 FROM $quotedSchema.content_records LIMIT 1").use { it.executeQuery().close() }
            }.isFailure
        requireStore(baseDenied, StoreFailure.HOLD)
    }

    private fun readLiveSystemIdentifier(
        target: WitnessLocation.Postgres,
        login: DatabaseLogin,
    ): String =
        sessions.open(target, login).use { db ->
            querySingleText(db, "SELECT system_identifier::text FROM pg_catalog.pg_control_system()")
        }

    private fun querySingleText(
        db: Connection,
        sql: String,
    ): String =
        db.prepareStatement(sql).use { st ->
            st.executeQuery().use { rs ->
                requireStore(rs.next(), StoreFailure.UNAVAILABLE)
                rs.getString(1)
            }
        }

    private data class VerifiedSql(
        val installSql: String,
        val verifySql: String,
        val checksum: String,
    )

    private fun loadVerifiedContentSql(): VerifiedSql {
        val sums = readResourceText("/content-store/v1/SHA256SUMS")
        val installBytes = readResourceBytes("/content-store/v1/install.sql")
        val actual = SignedManifest.sha256Hex(installBytes)
        val expected = parseSha256Sums(sums)["install.sql"] ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        requireStore(actual == expected, StoreFailure.UNAVAILABLE)
        return VerifiedSql(installBytes.decodeToString(), "", actual)
    }

    private fun loadVerifiedSettlementSql(): VerifiedSql {
        val sums = readResourceText("/write-settlement/v1/SHA256SUMS")
        val parsed = parseSha256Sums(sums)
        val installBytes = readResourceBytes("/write-settlement/v1/install.sql")
        val verifyBytes = readResourceBytes("/write-settlement/v1/verify.sql")
        val ok =
            SignedManifest.sha256Hex(installBytes) == parsed["install.sql"] &&
                SignedManifest.sha256Hex(verifyBytes) == parsed["verify.sql"]
        requireStore(ok, StoreFailure.UNAVAILABLE)
        return VerifiedSql(installBytes.decodeToString(), verifyBytes.decodeToString(), parsed.getValue("install.sql"))
    }

    private fun parseSha256Sums(raw: String): Map<String, String> =
        raw
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .associate { line ->
                val parts = line.split(Regex("\\s+"), limit = 2)
                require(parts.size == 2)
                parts[1].removePrefix("*") to parts[0]
            }

    private fun readResourceBytes(path: String): ByteArray =
        MigrateCommand::class.java.getResourceAsStream(path)?.use { it.readBytes() }
            ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)

    private fun readResourceText(path: String): String = readResourceBytes(path).decodeToString()

    private fun quoteIdent(ident: String): String = "\"" + ident.replace("\"", "\"\"") + "\""

    private fun <T : Any> requirePresent(
        value: T?,
        failure: StoreFailure,
    ): T = value ?: throw StoreRefusal(failure)

    private fun requireStore(
        condition: Boolean,
        failure: StoreFailure,
    ) {
        if (!condition) throw StoreRefusal(failure)
    }
}
