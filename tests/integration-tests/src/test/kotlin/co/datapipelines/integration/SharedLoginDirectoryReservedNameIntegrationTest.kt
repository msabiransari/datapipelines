package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.SQLException
import java.util.UUID

/**
 * #1337 r17 X3 with r18 D1 to D3: a placeholder is a row the system itself could have written (`bootstrap` or `local`, the
 * subject is the row's own address, and no provider carries the name). Any other row with one of those names is an external
 * credential: held `CONFLICT_UNMAPPED_NAMESPACE` and reserved until block H and block F decide it. From V78 on no provider is
 * registered or renamed under a reserved name, and V79's backfill passes over a row that already carries one.
 */
class SharedLoginDirectoryReservedNameIntegrationTest {
    @Test
    fun `U1 - a local account and a bootstrap person whose subject is their own unnormalized address are placeholders`() {
        val db = v77("reserved_u1_1337")
        val local = db.legacyUser("Mixed.Case@Example.TEST", "local", "Mixed.Case@Example.TEST")
        val boot = db.legacyUser("Boot.Strap@Example.test", "bootstrap", "Boot.Strap@Example.test")
        db.migratePublic("latest")
        db.reconcile()
        db.disposition(local) shouldBe "RECONCILED"
        db.disposition(boot) shouldBe "RECONCILED"
        db.bindings() shouldBe emptyList()
        db.readiness() shouldBe "READY:-"
        reservedByUnknownWitness(db, "Mixed.Case@Example.TEST") shouldBe false
        reservedByUnknownWitness(db, "Boot.Strap@Example.test") shouldBe false
    }

    @Test
    fun `U2a - a reserved OAuth2 alias is held, then block H and F bind its person under the namespace a second registration shares`() {
        val db = v77("reserved_u2a_1337")
        val local = reservedProviderBeforeV78(db, oauthAlias = true)
        val corp = properProviderBeforeV78(db, "corp", ISSUER)
        val person = db.legacyUser(STAGED_EMAIL, "local", SUBJECT)
        db.migratePublic("latest")
        trustRevisions(db) shouldBe listOf("corp:$PROPER_REVISION:$PROPER_REVISION", "local:$RESERVED_REVISION:$RESERVED_REVISION")
        verifiedNamespace(db, local, RESERVED_REVISION, ISSUER)
        verifiedNamespace(db, corp, PROPER_REVISION, ISSUER)

        assertHeldAndReserved(db, person)
        db.runbook.decide {
            recordLegacyRegistration("local", corp)
            release("system_user", person)
        }
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.bindings() shouldBe listOf("system:$person:$ISSUER:$SUBJECT:ACTIVE")

        val people = db.jdbc.queryForObject("SELECT count(*) FROM public.users", Long::class.java)
        db.replica().use { replica ->
            replica.returningThrough(corp, PROPER_REVISION, ISSUER, SUBJECT).user.id shouldBe person
        }
        db.jdbc.queryForObject("SELECT count(*) FROM public.users", Long::class.java) shouldBe people
        db.bindings() shouldBe listOf("system:$person:$ISSUER:$SUBJECT:ACTIVE")
    }

    @Test
    fun `U2b - a reserved plain OIDC provider is held, then block H names its own row and block F binds under its issuer`() {
        val db = v77("reserved_u2b_1337")
        val local = reservedProviderBeforeV78(db, oauthAlias = false)
        val corp = properProviderBeforeV78(db, "corp", OTHER_ISSUER)
        val person = db.legacyUser(STAGED_EMAIL, "local", SUBJECT)
        // D2: the upgrade runs to the latest version, through V79's backfill, as MetadataLoginGuard.migrate runs it.
        db.migratePublic("latest")
        trustRevisions(db) shouldBe listOf("corp:$PROPER_REVISION:$PROPER_REVISION", "local:$RESERVED_REVISION:$RESERVED_REVISION")
        verifiedNamespace(db, local, RESERVED_REVISION, ISSUER)
        verifiedNamespace(db, corp, PROPER_REVISION, OTHER_ISSUER)

        assertHeldAndReserved(db, person)
        // D2 U6 control: the next migration's backfill in small passes over every row, the reserved one included.
        val reservedRow = providerRow(db, local)
        db.jdbc.update("UPDATE public.auth_providers SET updated_at = updated_at") shouldBe 2
        providerRow(db, local) shouldBe reservedRow
        // One issuer, one provider row (D3): the same issuer cannot be registered again under a proper ID.
        sqlStateOf { insertProvider(db.jdbc, "corp-again", ISSUER) } shouldBe UNIQUE_VIOLATION

        db.runbook.decide {
            recordLegacyRegistration("local", local)
            release("system_user", person)
        }
        db.legacyRegistrations().single { it.startsWith("local|") } shouldBe
            "local|$local|$RESERVED_REVISION|oidc_issuer|$ISSUER|operator|true"
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.bindings() shouldBe listOf("system:$person:$ISSUER:$SUBJECT:ACTIVE")

        // D2: the supported complete restore loads the reserved row and recreates the guard after it.
        val file = db.checkpoint()
        try {
            db.restore(file)
            providerRow(db, local) shouldBe reservedRow
            db.jdbc.queryForObject(
                "SELECT count(*) FROM pg_catalog.pg_trigger WHERE tgname = 'trg_auth_providers_reserved_registration_id' " +
                    "AND tgenabled = 'O'",
                Long::class.java,
            ) shouldBe 1L
            sqlStateOf { insertProvider(db.jdbc, "key", "https://after-restore.example") } shouldBe CHECK_VIOLATION
            db.bindings() shouldBe listOf("system:$person:$ISSUER:$SUBJECT:ACTIVE")
        } finally {
            db.drop(file)
        }
    }

    @Test
    fun `U3 - a placeholder-shaped person while a provider carries the name is held, and either rule 4 outcome settles it`() {
        val db = v77("reserved_u3_1337")
        val local = reservedProviderBeforeV78(db, oauthAlias = false)
        val person = db.legacyUser("shaped@example.test", "local", "shaped@example.test")
        db.migratePublic("latest")
        verifiedNamespace(db, local, RESERVED_REVISION, ISSUER)
        assertHeldAndReserved(db, person, "shaped@example.test")

        // The external credential: block H, then block F.
        val external = db.copyTo("reserved_u3_external_1337")
        try {
            external.runbook.decide {
                recordLegacyRegistration("local", local)
                release("system_user", person)
            }
            external.reconcile()
            external.readiness() shouldBe "READY:-"
            external.bindings() shouldBe listOf("system:$person:$ISSUER:shaped@example.test:ACTIVE")
        } finally {
            external.drop()
        }

        // The local account keeps the address and gives the credential up: block C's pattern, then block F.
        db.runbook.decide {
            awardToBusiness(person)
            release("system_user", person)
        }
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.bindings() shouldBe emptyList()
        db.jdbc.queryForObject(
            "SELECT provider || '|' || provider_subject FROM public.users WHERE id = ?",
            String::class.java,
            person,
        ) shouldBe "bootstrap|shaped@example.test"
    }

    @Test
    fun `U4 - a bootstrap person whose subject is not their address is held like any external credential`() {
        val db = v77("reserved_u4_1337")
        val person = db.legacyUser(STAGED_EMAIL, "bootstrap", SUBJECT)
        db.migratePublic("latest")
        assertHeldAndReserved(db, person)
    }

    @Test
    fun `U5 - no login inserts a provider under a reserved name or renames one to it, and a proper name is inserted`() {
        val db = v77("reserved_u5_1337")
        db.migratePublic("latest")
        val logins = mapOf("runtime" to db.runtime, "migration" to db.jdbc)
        val renamed = insertProvider(db.runtime, "proper", ISSUER)
        RESERVED.forEach { reserved ->
            logins.forEach { (login, jdbc) ->
                withClue("$login inserts $reserved") {
                    sqlStateOf { insertProvider(jdbc, reserved, "https://$reserved-$login.example") } shouldBe CHECK_VIOLATION
                }
                withClue("$login renames to $reserved") {
                    sqlStateOf {
                        jdbc.update("UPDATE public.auth_providers SET registration_id = ? WHERE id = ?", reserved, renamed)
                    } shouldBe CHECK_VIOLATION
                }
            }
            db.jdbc.queryForObject(
                "SELECT count(*) FROM public.auth_providers WHERE registration_id = ?",
                Long::class.java,
                reserved,
            ) shouldBe 0L
        }
        // Control: the same direct statement under a proper name, and a statement that leaves the name alone.
        insertProvider(db.runtime, "proper-two", OTHER_ISSUER)
        db.jdbc.update("UPDATE public.auth_providers SET updated_at = updated_at, display_name = 'Renamed'") shouldBe 2
        db.jdbc.queryForList("SELECT registration_id FROM public.auth_providers ORDER BY 1", String::class.java) shouldBe
            listOf("proper", "proper-two")
    }

    /** Held as round 17's U2: `CONFLICT_UNMAPPED_NAMESPACE`, `HELD` on every restart, the subject reserved under every namespace. */
    private fun assertHeldAndReserved(
        db: UpgradedInstallation,
        person: UUID,
        subject: String = SUBJECT,
    ) {
        repeat(RESTARTS) {
            db.reconcile()
            db.disposition(person) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
            db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
            db.bindings() shouldBe emptyList()
            reservedByUnknownWitness(db, subject) shouldBe true
        }
    }

    private fun reservedByUnknownWitness(
        db: UpgradedInstallation,
        subject: String,
    ): Boolean =
        db.runtime.queryForObject(
            "SELECT public.auth_directory_subject_reserved_by_unknown_witness(?)",
            Boolean::class.java,
            subject,
        ) == true

    /** A provider registered as `local` by a develop build before V78, at a revision above 1. */
    private fun reservedProviderBeforeV78(
        db: UpgradedInstallation,
        oauthAlias: Boolean,
    ): UUID {
        val id = UUID.randomUUID()
        if (oauthAlias) {
            db.jdbc.update(
                """
                INSERT INTO public.auth_providers (
                    id, registration_id, protocol, system_enabled, display_name, authorization_uri, token_uri, user_info_uri,
                    user_name_attribute, scopes_json, callback_uri, client_id, credential_ref, owner_id, revision
                ) VALUES (?, 'local', 'oauth2', TRUE, 'Corp OAuth', ?, ?, ?, 'id', '["user"]', 'http://localhost/callback',
                          'client', 'ref', 'system', ?)
                """.trimIndent(),
                id,
                "$ISSUER/authorize",
                "$ISSUER/token",
                "$ISSUER/user",
                RESERVED_REVISION,
            )
        } else {
            insertProvider(db.jdbc, "local", ISSUER, id, RESERVED_REVISION)
        }
        return id
    }

    private fun properProviderBeforeV78(
        db: UpgradedInstallation,
        registration: String,
        issuer: String,
    ): UUID = insertProvider(db.jdbc, registration, issuer, revision = PROPER_REVISION)

    private fun insertProvider(
        jdbc: JdbcTemplate,
        registration: String,
        issuer: String,
        id: UUID = UUID.randomUUID(),
        revision: Long = 1L,
    ): UUID {
        jdbc.update(
            """
            INSERT INTO public.auth_providers (
                id, registration_id, protocol, system_enabled, display_name, issuer_uri, discovery_uri, jwks_uri,
                callback_uri, client_id, credential_ref, owner_id, revision
            ) VALUES (?, ?, 'oidc', TRUE, 'Corp', ?, ?, ?, 'http://localhost/callback', 'client', 'ref', 'system', ?)
            """.trimIndent(),
            id,
            registration,
            issuer,
            "$issuer/.well-known/openid-configuration",
            "$issuer/jwks",
            revision,
        )
        return id
    }

    private fun verifiedNamespace(
        db: UpgradedInstallation,
        provider: UUID,
        revision: Long,
        issuer: String,
    ) = db.jdbc.update(
        "INSERT INTO public.auth_provider_namespaces (provider_id, provider_revision, namespace_kind, namespace_value, " +
            "subject_rule_id, evidence_revision, state) VALUES (?, ?, 'oidc_issuer', ?, 'test:rule', 'test:1', 'VERIFIED')",
        provider,
        revision,
        issuer,
    ) shouldBe 1

    private fun trustRevisions(db: UpgradedInstallation): List<String> =
        db.jdbc
            .queryForList(
                "SELECT registration_id || ':' || revision || ':' || trust_revision FROM public.auth_providers ORDER BY registration_id",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }

    private fun providerRow(
        db: UpgradedInstallation,
        provider: UUID,
    ): String? =
        db.jdbc.queryForObject(
            "SELECT concat_ws('|', registration_id, state, system_enabled, revision, trust_revision, updated_at) " +
                "FROM public.auth_providers WHERE id = ?",
            String::class.java,
            provider,
        )

    private fun sqlStateOf(statement: () -> Any?): String? =
        runCatching { statement() }.exceptionOrNull()?.let { ((it as DataAccessException).mostSpecificCause as SQLException).sqlState }

    private fun v77(name: String): UpgradedInstallation {
        val ref = SharedE2e.scratchDatabase(name)
        MetadataLogins.provision(ref.jdbcUrl, ref.username, ref.password)
        return UpgradedInstallation(ref).also { it.migratePublic("77") }
    }

    private companion object {
        const val RESTARTS = 2
        const val ISSUER = "https://corp.example"
        const val OTHER_ISSUER = "https://other.example"
        const val SUBJECT = "subject-external"
        const val STAGED_EMAIL = "ada.staged@example.test"
        const val RESERVED_REVISION = 2L
        const val PROPER_REVISION = 3L
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        val RESERVED = listOf("bootstrap", "local", "system", "key")
    }
}
