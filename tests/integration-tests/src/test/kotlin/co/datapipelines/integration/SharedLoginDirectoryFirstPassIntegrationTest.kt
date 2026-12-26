package co.datapipelines.integration

import co.datapipelines.auth.DirectoryReservationConflictException
import co.datapipelines.auth.DirectoryUnavailableException
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1337 r17 X1 and X2 through the real start-up guard: the legacy registration record is copied from the registry only on a
 * true first pass (`v78_staged` and no trace of a committed pass), a contradicted first pass holds and keeps its checkpoint,
 * and an operator's record row counts only with the `directory.repair` audit row that decided it. R is the legacy
 * registration ID `corp`, absent at the upgrade; S its person's subject; B an unrelated issuer registered under R later.
 */
class SharedLoginDirectoryFirstPassIntegrationTest {
    @Test
    fun `R1 - a true first pass with Business off copies the registry once and the next start adds nothing`() {
        val db = v77("first_pass_r1_1337")
        db.oidcProviderBeforeV78("known", KNOWN_ISSUER)
        val person = db.legacyUser("known.person@example.test", "known", "subject-known")
        db.start(business = false)
        val known = db.provider("known")
        val record = listOf("known|$known|1|oidc_issuer|$KNOWN_ISSUER|cutover|false")
        db.legacyRegistrations() shouldBe record
        db.readiness() shouldBe "READY:-"
        db.checkpointLabel() shouldBe "finalized_ready"
        db.bindings() shouldBe listOf("system:$person:$KNOWN_ISSUER:subject-known:ACTIVE")

        db.oidcProvider("later", B_ISSUER)
        repeat(RESTARTS) {
            db.start(business = false)
            db.legacyRegistrations() shouldBe record
            db.readiness() shouldBe "READY:-"
        }
    }

    @Test
    fun `R2 - a true first pass with Business on keeps v78_staged through the guard and copies the registry`() {
        val db = v77("first_pass_r2_1337")
        db.oidcProviderBeforeV78("known", KNOWN_ISSUER)
        db.migrateBusiness("1")
        db.legacyLink(db.businessHuman(), KNOWN_ISSUER, "subject-link", "ACTIVE")
        val person = db.legacyUser("known.person@example.test", "known", "subject-known")

        db.start(business = true)

        val known = db.provider("known")
        db.legacyRegistrations() shouldBe listOf("known|$known|1|oidc_issuer|$KNOWN_ISSUER|cutover|false")
        db.readiness() shouldBe "READY:-"
        db.bindings().filter { it.startsWith("system:") } shouldBe listOf("system:$person:$KNOWN_ISSUER:subject-known:ACTIVE")
        db.bindings().count { it.startsWith("business:") && it.contains(":subject-link:") } shouldBe 1
        db.start(business = true)
        db.legacyRegistrations() shouldBe listOf("known|$known|1|oidc_issuer|$KNOWN_ISSUER|cutover|false")
    }

    @Test
    fun `R3 - a start that stops between V78 and the first pass leaves v78_staged and the clean start copies then`() {
        val db = v77("first_pass_r3_1337")
        db.oidcProviderBeforeV78("known", KNOWN_ISSUER)
        val person = db.legacyUser("known.person@example.test", "known", "subject-known")
        shouldThrow<IllegalStateException> { db.start(business = false) { error("the provider import stopped") } }
        db.checkpointLabel() shouldBe "v78_staged"
        db.passTraces().values.any { it } shouldBe false
        db.legacyRegistrations() shouldBe emptyList()

        db.start(business = false)
        db.legacyRegistrations() shouldBe listOf("known|${db.provider("known")}|1|oidc_issuer|$KNOWN_ISSUER|cutover|false")
        db.bindings() shouldBe listOf("system:$person:$KNOWN_ISSUER:subject-known:ACTIVE")
        db.readiness() shouldBe "READY:-"
    }

    @Test
    fun `R4 - Business first enabled after a System-only READY copies nothing, whatever the registry holds`() {
        val db = v77("first_pass_r4_1337")
        db.oidcProviderBeforeV78("known", KNOWN_ISSUER)
        db.legacyUser("known.person@example.test", "known", "subject-known")
        db.start(business = false)
        val record = db.legacyRegistrations()
        db.readiness() shouldBe "READY:-"

        db.oidcProvider("later", B_ISSUER)
        db.start(business = true)
        db.legacyRegistrations() shouldBe record
        db.readiness() shouldBe "READY:-"

        // A later start with Business on: still not v78_staged, still no copy.
        db.oidcProvider("later-2", "https://later2.example")
        db.start(business = true)
        db.legacyRegistrations() shouldBe record
        db.readiness() shouldBe "READY:-"
    }

    @Test
    fun `R5 - the readiness row put back to its V78 content holds cutover_state_contradicted on every restart`() {
        val (db, _, staged) = unresolvedReady("first_pass_r5_1337")
        db.oidcProvider("corp", B_ISSUER)
        db.restoreReadiness(staged)
        val bindings = db.bindings()
        val record = db.legacyRegistrations()
        repeat(RESTARTS) { restart ->
            withClue("restart $restart") {
                db.start(business = false)
                assertContradicted(db)
                db.legacyRegistrations() shouldBe record
                db.bindings() shouldBe bindings
                db.bindings().none { it.contains(":$SUBJECT:") } shouldBe true
            }
        }
        db.replica().use { replica ->
            listOf("newcomer@example.test", STAGED_EMAIL).forEach { email ->
                shouldThrow<DirectoryUnavailableException> {
                    replica.federatedClaim(email, db.provider("corp"), B_ISSUER, SUBJECT, "corp")
                }.reasonCode shouldBe SharedLoginDirectoryReasons.DIRECTORY_READINESS_HELD
            }
        }
    }

    @Test
    fun `R6 - every reconciliation audit row lost before Business is first enabled copies nothing`() {
        val (db, _, _) = unresolvedReady("first_pass_r6_1337")
        db.oidcProvider("corp", B_ISSUER)
        db.jdbc.update("DELETE FROM public.auth_directory_audit WHERE action = 'directory.reconciliation'")
        db.checkpointLabel() shouldBe "finalized_ready"
        val record = db.legacyRegistrations()

        db.start(business = true)

        db.legacyRegistrations() shouldBe record
        db.legacyRegistrations().none { it.startsWith("corp|") } shouldBe true
        db.bindings().none { it.contains(":$SUBJECT:") } shouldBe true
        db.readiness() shouldBe "READY:-"
        assertRefused(db, "corp", B_ISSUER)
    }

    @Test
    fun `R7 - with the record and the audit rows gone a binding is still a trace`() {
        val (db, _, staged) = unresolvedReady("first_pass_r7_1337")
        db.oidcProvider("corp", B_ISSUER)
        db.jdbc.update("DELETE FROM public.auth_directory_legacy_registrations")
        db.jdbc.update("DELETE FROM public.auth_directory_audit")
        db.restoreReadiness(staged)
        db.bindings().isEmpty() shouldBe false
        repeat(RESTARTS) {
            db.start(business = false)
            assertContradicted(db)
            db.legacyRegistrations() shouldBe emptyList()
        }
    }

    @Test
    fun `R8 - with record, audit rows and bindings gone a settled inventory row is still a trace`() {
        val (db, _, staged) = unresolvedReady("first_pass_r8_1337")
        db.oidcProvider("corp", B_ISSUER)
        db.jdbc.update("DELETE FROM public.auth_directory_legacy_registrations")
        db.jdbc.update("DELETE FROM public.auth_directory_audit")
        db.jdbc.update("DELETE FROM public.auth_identity_bindings")
        db.restoreReadiness(staged)
        db.passTraces()["settled inventory row"] shouldBe true
        repeat(RESTARTS) {
            db.start(business = false)
            assertContradicted(db)
            db.legacyRegistrations() shouldBe emptyList()
            db.bindings() shouldBe emptyList()
        }
    }

    @Test
    fun `R9 - a complete copy taken at v78_staged before any pass is a true first pass from that copy's registry`() {
        val db = v77("first_pass_r9_1337")
        db.oidcProviderBeforeV78("known", KNOWN_ISSUER)
        val person = db.legacyUser("known.person@example.test", "known", "subject-known")
        var file = ""
        db.start(business = false) { file = db.checkpoint() }
        db.oidcProvider("later", B_ISSUER)
        try {
            db.restore(file)
            db.checkpointLabel() shouldBe "v78_staged"
            db.passTraces().values.any { it } shouldBe false
            db.start(business = false)
            db.legacyRegistrations() shouldBe listOf("known|${db.provider("known")}|1|oidc_issuer|$KNOWN_ISSUER|cutover|false")
            db.bindings() shouldBe listOf("system:$person:$KNOWN_ISSUER:subject-known:ACTIVE")
            db.readiness() shouldBe "READY:-"
        } finally {
            db.drop(file)
        }
    }

    /** The trace table of X1: no trace exists at a true first pass on any upgrade fixture, so the fact is false there. */
    @Test
    fun `no upgrade fixture carries a trace of a committed pass at its true first pass`() {
        val fixtures =
            linkedMapOf<String, (UpgradedInstallation) -> Boolean>(
                "fresh" to { false },
                "v76" to { db -> db.legacyUser("p@example.test", "local", "p@example.test").let { false } },
                "v77" to { db ->
                    db.oidcProviderBeforeV78("known", KNOWN_ISSUER)
                    db.legacyUser("p@example.test", "known", "subject-known")
                    false
                },
                "business_v1" to { db ->
                    db.oidcProviderBeforeV78("known", KNOWN_ISSUER)
                    db.migrateBusiness("1")
                    db.legacyLink(db.businessHuman(), KNOWN_ISSUER, "subject-link", "ACTIVE")
                    true
                },
                "business_v2" to { db ->
                    db.oidcProviderBeforeV78("known", KNOWN_ISSUER)
                    db.migrateBusiness("1")
                    db.legacyLink(db.businessHuman(), KNOWN_ISSUER, "subject-link", "ACTIVE")
                    db.migrateBusiness("2")
                    true
                },
            )
        fixtures.forEach { (name, seed) ->
            withClue(name) {
                val ref = SharedE2e.scratchDatabase("first_pass_traces_${name}_1337")
                MetadataLogins.provision(ref.jdbcUrl, ref.username, ref.password)
                val db = UpgradedInstallation(ref)
                when (name) {
                    "fresh" -> Unit
                    "v76" -> db.migratePublic("76")
                    else -> db.migratePublic("77")
                }
                val business = seed(db)
                var traces: Map<String, Boolean> = emptyMap()
                db.start(business) { traces = db.passTraces() }
                traces.size shouldBe TRACE_COUNT
                traces.filterValues { it } shouldBe emptyMap()
                db.readiness() shouldBe "READY:-"
            }
        }
    }

    @Test
    fun `A1 - an operator record row whose audit row is gone holds repair_unaudited and no binder writes for it`() {
        val (db, person, _) = unresolvedReady("first_pass_a1_1337")
        val real = db.oidcProvider("corp-real", ISSUER)
        db.runbook.decide { recordLegacyRegistration("corp", real) }
        val saved = auditOfRecord(db, "corp")
        db.jdbc.update("DELETE FROM public.auth_directory_audit WHERE id = ?::uuid", saved.first) shouldBe 1

        assertUnauditedHold(db, person)

        db.jdbc.update(
            "INSERT INTO public.auth_directory_audit SELECT * FROM jsonb_populate_record(NULL::public.auth_directory_audit, ?::jsonb)",
            saved.second,
        ) shouldBe 1
        db.reconcile()
        // As H9; A3: the intact operator row and the cutover row are not counted.
        db.readiness() shouldBe "READY:-"
        db.bindingsOf(person) shouldBe listOf("system:$person:$ISSUER:$SUBJECT:REVOKED")
        db.legacyRegistrations().map { it.split('|')[5] }.sorted() shouldBe listOf("cutover", "operator")
    }

    @Test
    fun `A2 - an operator record row whose audit row names another registration, provider or revision holds the same way`() {
        val (db, person, _) = unresolvedReady("first_pass_a2_1337")
        val real = db.oidcProvider("corp-real", ISSUER)
        db.runbook.decide { recordLegacyRegistration("corp", real) }
        val (audit, _) = auditOfRecord(db, "corp")
        listOf(
            "registration_id" to "'\"corp-other\"'",
            "provider_id" to "to_jsonb(gen_random_uuid()::text)",
            "provider_revision" to "'2'",
        ).forEach { (key, value) ->
            withClue(key) {
                val original =
                    db.jdbc.queryForObject(
                        "SELECT details_json -> '$key' FROM public.auth_directory_audit WHERE id = ?::uuid",
                        String::class.java,
                        audit,
                    )
                db.jdbc.update(
                    "UPDATE public.auth_directory_audit SET details_json = jsonb_set(details_json, '{$key}', $value::jsonb) " +
                        "WHERE id = ?::uuid",
                    audit,
                ) shouldBe 1
                assertUnauditedHold(db, person)
                db.jdbc.update(
                    "UPDATE public.auth_directory_audit SET details_json = jsonb_set(details_json, '{$key}', ?::jsonb) WHERE id = ?::uuid",
                    original,
                    audit,
                ) shouldBe 1
            }
        }
        db.reconcile()
        db.readiness() shouldBe "READY:-"
    }

    private fun assertUnauditedHold(
        db: UpgradedInstallation,
        person: UUID,
    ) {
        val bindings = db.bindings()
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "HELD:repair_unaudited"
            db.bindings() shouldBe bindings
        }
        db.bindingsOf(person) shouldBe emptyList()
        // Business V2 and V3 on a complete copy: V3 stops on incomplete inventory and binds nothing either.
        val copy = db.copyTo("a_${UUID.randomUUID().toString().take(COPY_SUFFIX)}")
        try {
            withClue("Business V3 stopped") { (copy.startDirectorySteps(business = true) != null) shouldBe true }
            copy.bindings() shouldBe bindings
            copy.readiness() shouldBe "HELD:repair_unaudited"
        } finally {
            copy.drop()
        }
    }

    private fun assertContradicted(db: UpgradedInstallation) {
        db.readiness() shouldBe "HELD:cutover_state_contradicted"
        db.checkpointLabel() shouldBe "v78_staged"
        db.latestReconciliationOutcome() shouldBe "HELD|cutover_state_contradicted|true"
    }

    /** S is refused under B, to a newcomer and to the former owner, and an unwitnessed subject of B is accepted. */
    private fun assertRefused(
        db: UpgradedInstallation,
        registration: String,
        issuer: String,
    ) = db.replica().use { replica ->
        val provider = db.provider(registration)
        listOf("newcomer@example.test", STAGED_EMAIL).forEach { email ->
            shouldThrow<DirectoryReservationConflictException> {
                replica.federatedClaim(email, provider, issuer, SUBJECT, registration)
            }.reasonCode shouldBe SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
        }
        replica.federatedClaim("newcomer@example.test", provider, issuer, "subject-fresh", registration)
    }

    /**
     * A System-only installation at READY: a person on the known provider is bound; P on R (`corp`, absent at the upgrade) was
     * reset and released, so S is an unknown witness. Returns the readiness row exactly as V78 wrote it.
     */
    private data class Unresolved(
        val db: UpgradedInstallation,
        val person: UUID,
        val stagedReadiness: String,
    )

    private fun unresolvedReady(name: String): Unresolved {
        val db = v77(name)
        db.oidcProviderBeforeV78("known", KNOWN_ISSUER)
        db.legacyUser("known.person@example.test", "known", "subject-known")
        val person = db.legacyUser(STAGED_EMAIL, "corp", SUBJECT)
        val admin = db.legacyUser("admin@example.test", "local", "admin@example.test")
        var staged = ""
        db.start(business = false) { staged = checkNotNull(db.readinessRow()) }
        db.disposition(person) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
        db.replica().use { it.resetIdentity(person, admin) shouldBe true }
        db.runbook.decide { release("system_user", person) }
        db.start(business = false)
        db.readiness() shouldBe "READY:-"
        db.checkpointLabel() shouldBe "finalized_ready"
        return Unresolved(db, person, staged)
    }

    /** The operator row's audit ID and the audit row whole. */
    private fun auditOfRecord(
        db: UpgradedInstallation,
        registration: String,
    ): Pair<String, String> {
        val id =
            checkNotNull(
                db.jdbc.queryForObject(
                    "SELECT decision_audit_id::text FROM public.auth_directory_legacy_registrations WHERE registration_id = ?",
                    String::class.java,
                    registration,
                ),
            )
        val row =
            checkNotNull(
                db.jdbc.queryForObject(
                    "SELECT to_jsonb(a)::text FROM public.auth_directory_audit a WHERE id = ?::uuid",
                    String::class.java,
                    id,
                ),
            )
        return id to row
    }

    /** By time: a readiness row put back rewinds its revision, so `before_revision` does not order the passes after it. */
    private fun UpgradedInstallation.latestReconciliationOutcome(): String? =
        jdbc.queryForObject(
            "SELECT concat_ws('|', outcome, reason_code, details_json ->> 'cutover_contradicted') FROM public.auth_directory_audit " +
                "WHERE action = 'directory.reconciliation' ORDER BY created_at DESC LIMIT 1",
            String::class.java,
        )

    private fun UpgradedInstallation.bindingsOf(person: UUID): List<String> = bindings().filter { it.startsWith("system:$person:") }

    private fun v77(name: String): UpgradedInstallation {
        val ref = SharedE2e.scratchDatabase(name)
        MetadataLogins.provision(ref.jdbcUrl, ref.username, ref.password)
        return UpgradedInstallation(ref).also { it.migratePublic("77") }
    }

    private companion object {
        const val RESTARTS = 2
        const val ISSUER = "https://corp.example"
        const val KNOWN_ISSUER = "https://known.example"
        const val B_ISSUER = "https://b.example"
        const val SUBJECT = "subject-s"
        const val STAGED_EMAIL = "ada.staged@example.test"
        const val COPY_SUFFIX = 8

        /** Four traces and the fact. */
        const val TRACE_COUNT = 5
    }
}
