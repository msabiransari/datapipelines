package co.datapipelines.integration

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.DirectoryReservationConflictException
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryUnavailableException
import co.datapipelines.auth.LocalAuthService
import co.datapipelines.auth.LoginEmailNormalizer
import co.datapipelines.auth.SessionInvalidException
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.SQLException
import java.util.UUID

/**
 * The privileged reconciliation script over upgraded installations it can not finish (#1337 A.1): an undecided legacy
 * row holds new claims for the whole installation, running the script again (what a restart does) never clears the hold,
 * and only the repair of the row releases it. Every database is migrated by the shipped scripts from real V77 rows.
 */
@Suppress("LargeClass") // the V78 cutover's one upgraded-installation suite; #1337 r11 added its session, key and link cases
class SharedLoginDirectoryReconciliationIntegrationTest {
    @Test
    fun `disputed legacy addresses are staged and held through restarts and replicas`() {
        val legacy = DisputedInstallation(v77("reconcile_disputed_addresses_1337"))
        val db = legacy.db
        val (upper, lower, robot) = legacy.disputedPeople

        // Read back from a second connection: V78 staged every person and committed HELD with the disputes.
        val second = db.secondConnection()
        val disputed = listOf(upper to "CONFLICT_DUPLICATE_EMAIL", lower to "CONFLICT_DUPLICATE_EMAIL", robot to "CONFLICT_RESERVED_EMAIL")
        disputed.forEach { (person, disposition) -> second.disposition(person) shouldBe disposition }
        listOf(upper, lower, robot).forEach { second.identityOf(it) shouldBe null }
        listOf(upper to "Twin@Example.test", lower to "twin@example.test", robot to "robot@keys.invalid").forEach { (person, email) ->
            second.storedEmail(person) shouldBe email
        }
        second.counts() shouldBe "HELD:inventory_conflicts_outstanding:expected=5:observed=1:conflicts=3"
        // A direct human insert without a directory reference still fails while the disputes stand.
        val refused = shouldThrow<DataAccessException> { db.legacyUser("direct@example.test", "local", "direct") }
        (refused.mostSpecificCause as SQLException).sqlState shouldBe "23514"
        // A disputed row can not be updated at all.
        shouldThrow<DataAccessException> { db.jdbc.update("UPDATE public.users SET display_name = 'x' WHERE id = ?", upper) }

        // With complete inventory, the returning person acquires their binding despite the unrelated disputes.
        db.bindings() shouldBe emptyList()
        db.reconcile()
        val returningBinding = db.bindings()
        returningBinding shouldBe listOf("system:${legacy.returning}:https://corp.example:subject-returning:ACTIVE")

        // One staged legacy row disappears after staging.
        db.jdbc.update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", legacy.local) shouldBe 1

        repeat(RESTARTS) { attempt ->
            db.reconcile()
            withClue("restart $attempt") {
                disputed.forEach { (person, disposition) -> second.disposition(person) shouldBe disposition }
                second.disposition(legacy.returning) shouldBe "RECONCILED"
                db.bindings() shouldBe returningBinding
                second.counts() shouldBe "HELD:inventory_conflicts_outstanding:expected=5:observed=1:conflicts=3"
                second.presentSystemRows() shouldBe 4L
            }
        }

        // A second replica of the writer: no new reservation, while a returning undisputed person still signs in.
        db.replica().use { replica ->
            replica.newLocalAccount("newcomer@example.test").shouldBeInstanceOf<DirectoryReservationOutcome.Impaired>().reasonCode shouldBe
                SharedLoginDirectoryReasons.DIRECTORY_READINESS_HELD
            replica
                .returning("https://corp.example", "subject-returning")
                .shouldBeInstanceOf<DirectoryReservationOutcome.Owned<Unit>>()
                .receipt.localAccountId shouldBe legacy.returning
        }
    }

    @Test
    fun `only the audited repair of every disputed or missing row releases the hold`() {
        val legacy = DisputedInstallation(v77("reconcile_audited_repair_1337"))
        val db = legacy.db
        val (upper, lower, robot) = legacy.disputedPeople
        val second = db.secondConnection()
        db.jdbc.update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", legacy.local) shouldBe 1

        // A release without its decision on record holds everything.
        db.jdbc.update(
            "UPDATE public.auth_directory_inventory SET disposition = 'STAGED', revision = revision + 1 WHERE source_id = ?",
            robot,
        ) shouldBe 1
        db.reconcile()
        db.readiness() shouldBe "HELD:repair_unaudited"

        // The documented repair, as the migration login, from fresh ownership evidence.
        db.repair(robot, correctedEmail = "robot.owner@example.test")
        db.repair(lower, correctedEmail = "twin.second@example.test")
        db.repair(upper)
        db.reconcile()
        db.readiness() shouldBe "HELD:legacy_inventory_missing"
        listOf(upper, lower, robot).forEach { second.disposition(it) shouldBe "RECONCILED" }

        db.runbook.decide {
            restorePerson(legacy.local, "local@example.test", "local", "local@example.test")
            release("system_user", legacy.local)
        }
        db.reconcile()

        db.readiness() shouldBe "READY:-"
        second.counts() shouldBe "READY:-:expected=5:observed=5:conflicts=0"
        val settled = mapOf(upper to "twin@example.test", lower to "twin.second@example.test", robot to "robot.owner@example.test")
        settled.forEach { (person, email) ->
            second.storedEmail(person) shouldBe email
            second.identityOf(person) shouldBe email
        }
        second.validatedChecks() shouldBe listOf("chk_users_human_auth_identity:true", "chk_users_human_reserved_email:true")
        db.jdbc.queryForObject(
            "SELECT count(*) FROM public.auth_directory_audit WHERE action = 'directory.repair' AND actor_side = 'migration'",
            Long::class.java,
        ) shouldBe 4L
    }

    @Test
    fun `a disputed person is refused like an unknown one by password and by provider and nothing about them changes`() {
        val db = v77("reconcile_disputed_sign_in_1337")
        val twin = db.legacyUser("twin@example.test", "local", "twin-lower")
        db.legacyUser("Twin@Example.test", "local", "twin-upper")
        val settled = db.legacyUser("settled@example.test", "local", "settled@example.test")
        val federated = db.legacyUser("federated@example.test", "corp", "subject-disputed")
        listOf(twin, settled).forEach { db.jdbc.update("UPDATE public.users SET password_hash = ? WHERE id = ?", TestHasher.HASH, it) }
        db.migratePublic("78")
        val provider = db.oidcProvider("corp", "https://corp.example", state = "DISPUTED")
        db.reconcile()
        db.disposition(twin) shouldBe "CONFLICT_DUPLICATE_EMAIL"
        db.disposition(federated) shouldBe "CONFLICT_DISPUTED_NAMESPACE"

        db.replica().use { replica ->
            val before = listOf(twin, federated).map(db::userRow)

            // The right password of a disputed account answers exactly what an address nobody has answers.
            replica.passwordSignIn("twin@example.test") shouldBe LocalAuthService.LocalLoginResult.BadCredentials
            replica.passwordSignIn("nobody@example.test") shouldBe LocalAuthService.LocalLoginResult.BadCredentials
            replica
                .passwordSignIn("settled@example.test")
                .shouldBeInstanceOf<LocalAuthService.LocalLoginResult.Success>()
                .user.id shouldBe
                settled
            db.failedSignInUsers() shouldBe listOf("-", "-")

            val claim = { replica.federatedClaim("federated@example.test", provider, "https://corp.example", "subject-disputed") }
            shouldThrow<DirectoryReservationConflictException> { claim() }.reasonCode shouldBe
                SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED
            // The provider is settled, the person is not: still refused, now by the hold.
            db.jdbc.update("UPDATE public.auth_provider_namespaces SET state = 'VERIFIED' WHERE provider_id = ?", provider) shouldBe 1
            shouldThrow<DirectoryUnavailableException> { claim() }.reasonCode shouldBe SharedLoginDirectoryReasons.DIRECTORY_READINESS_HELD

            listOf(twin, federated).map(db::userRow) shouldBe before
            db.bindings() shouldBe emptyList()
        }
    }

    @Test
    fun `two repaired persons who each take the other's stored address stay disputed and the script still ends`() {
        val db = v77("reconcile_swapped_addresses_1337")
        val oneUpper = db.legacyUser("One@Example.test", "local", "one-upper", id = UUID(0L, 1L))
        val oneLower = db.legacyUser("one@example.test", "local", "one-lower", id = UUID(0L, 2L))
        val twoUpper = db.legacyUser("Two@Example.test", "local", "two-upper", id = UUID(0L, 3L))
        val twoLower = db.legacyUser("two@example.test", "local", "two-lower", id = UUID(0L, 4L))
        db.migratePublic("78")
        db.repair(oneUpper, correctedEmail = "one.upper@example.test")
        db.repair(twoUpper, correctedEmail = "two.upper@example.test")
        db.repair(oneLower, correctedEmail = "two@example.test")
        db.repair(twoLower, correctedEmail = "one@example.test")

        db.reconcile()

        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        listOf(oneUpper, twoUpper).map(db::disposition) shouldBe List(2) { "RECONCILED" }
        listOf(oneLower, twoLower).map(db::disposition) shouldBe List(2) { "CONFLICT_DUPLICATE_EMAIL" }
        db.secondConnection().storedEmail(oneLower) shouldBe "one@example.test"
    }

    @Test
    fun `a legacy credential whose provider is unknown holds the directory until that provider is mapped`() {
        val db = v77("reconcile_unmapped_1337")
        val person = db.legacyUser("person@example.test", "corp", "subject-1")
        db.legacyUser("local@example.test", "local", "local@example.test")
        db.migratePublic("78")

        repeat(RESTARTS) { attempt ->
            db.reconcile()
            withClue("run $attempt") {
                db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
                db.disposition(person) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
                db.bindings() shouldBe emptyList()
            }
        }

        db.oidcProvider("corp", "https://corp.example")
        // r3 D1: mapping the provider is a change of the source rows; a restart alone still moves no disputed row.
        db.reconcile()
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.disposition(person) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"

        db.repair(person)
        db.reconcile()

        db.readiness() shouldBe "READY:-"
        db.bindings() shouldBe listOf("system:$person:https://corp.example:subject-1:ACTIVE")
        db.jdbc.queryForList(
            "SELECT outcome FROM public.auth_directory_audit WHERE action = 'directory.reconciliation' ORDER BY before_revision",
            String::class.java,
        ) shouldBe listOf("HELD", "HELD", "HELD", "READY")
    }

    @Test
    fun `a disputed provider namespace holds the directory and binds nobody`() {
        val db = v77("reconcile_disputed_1337")
        val person = db.legacyUser("person@example.test", "corp", "subject-1")
        db.migratePublic("78")
        val provider = db.oidcProvider("corp", "https://corp.example", state = "DISPUTED")

        repeat(RESTARTS) { db.reconcile() }

        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.disposition(person) shouldBe "CONFLICT_DISPUTED_NAMESPACE"
        db.bindings() shouldBe emptyList()

        db.jdbc.update("UPDATE public.auth_provider_namespaces SET state = 'VERIFIED' WHERE provider_id = ?", provider) shouldBe 1
        db.reconcile()
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.repair(person)
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.bindings() shouldBe listOf("system:$person:https://corp.example:subject-1:ACTIVE")
    }

    @Test
    fun `two accounts that name one credential both wait for an operator and row order picks no owner`() {
        val db = v77("reconcile_duplicate_1337")
        val older = db.legacyUser("older@example.test", "corp", "subject-1")
        val newer = db.legacyUser("newer@example.test", "corp-oauth", "subject-1")
        db.migratePublic("78")
        db.oidcProvider("corp", "https://corp.example")
        db.oauthAlias("corp-oauth", "https://corp.example")

        repeat(RESTARTS) { db.reconcile() }

        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        listOf(older, newer).map(db::disposition) shouldBe List(2) { "CONFLICT_DUPLICATE_CREDENTIAL" }
        db.bindings() shouldBe emptyList()

        // The operator decides for the newer account by resetting the older one, and records the decision for both rows.
        db.runbook.decide { awardToBusiness(older) }
        db.reconcile()
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        listOf(older, newer).forEach { db.repair(it) }
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.bindings() shouldBe listOf("system:$newer:https://corp.example:subject-1:ACTIVE")
    }

    @Test
    fun `a Business schema that is not upgraded or has gone keeps the directory held`() {
        val db = v77("reconcile_business_1337")
        db.migrateBusiness("1")
        db.migratePublic("78")

        db.reconcile()
        db.readiness() shouldBe "HELD:business_schema_unreconciled"

        db.jdbc.execute("DROP SCHEMA business_auth CASCADE")
        repeat(RESTARTS) { db.reconcile() }
        db.readiness() shouldBe "HELD:missing_prior_business_inventory"
    }

    @Test
    fun `values the directory cannot hold are staged with a conflict and never stop the upgrade`() {
        val legacy = UnrepresentableInstallation(v77("reconcile_unrepresentable_1337"))
        val db = legacy.db
        val second = db.secondConnection()

        repeat(RESTARTS + 1) { attempt ->
            if (attempt > 0) db.reconcile()
            withClue("after V78 and $attempt reconciliation(s)") {
                legacy.expected.forEach { (person, disposition) -> second.disposition(person) shouldBe disposition }
                legacy.expected.keys.forEach { second.identityOf(it) shouldBe null }
                legacy.expected.keys.associateWith(second::storedLogin) shouldBe legacy.stored
                second.disposition(legacy.ordinary) shouldBe "RECONCILED"
                second.counts() shouldBe "HELD:inventory_conflicts_outstanding:expected=6:observed=1:conflicts=5"
                db.bindings() shouldBe emptyList()
            }
        }

        // The audited repair; one address the operator gives is itself unusable and disputes its row again.
        db.repair(legacy.innerSpace, correctedEmail = "still bad@example.test")
        db.repair(legacy.noAt, correctedEmail = "no.at@example.test")
        db.repair(legacy.tooLong, correctedEmail = "short@example.test")
        db.runbook.decide {
            stagedCredential(legacy.blankSubject, "corp", "subject-proved")
            release("system_user", legacy.blankSubject)
            stagedCredential(legacy.longSubject, "corp", "   ")
            release("system_user", legacy.longSubject)
        }
        db.reconcile()
        second.disposition(legacy.innerSpace) shouldBe "CONFLICT_UNREPRESENTABLE_EMAIL"
        second.disposition(legacy.longSubject) shouldBe "CONFLICT_UNREPRESENTABLE_CREDENTIAL"
        listOf(legacy.innerSpace, legacy.longSubject).forEach {
            second.identityOf(it) shouldBe null
            second.storedLogin(it) shouldBe legacy.stored[it]
        }
        second.counts() shouldBe "HELD:inventory_conflicts_outstanding:expected=6:observed=4:conflicts=2"

        db.repair(legacy.innerSpace, correctedEmail = "inner.space@example.test")
        db.runbook.decide {
            stagedCredential(legacy.longSubject, "bootstrap", "long.subject@example.test")
            release("system_user", legacy.longSubject)
        }
        db.reconcile()
        second.counts() shouldBe "READY:-:expected=6:observed=6:conflicts=0"
        second.storedLogin(legacy.innerSpace) shouldBe "inner.space@example.test|local|inner"
        second.storedLogin(legacy.blankSubject) shouldBe "blank.subject@example.test|corp|subject-proved"
        second.storedLogin(legacy.longSubject) shouldBe "long.subject@example.test|bootstrap|long.subject@example.test"
        db.bindings() shouldBe listOf("system:${legacy.blankSubject}:https://corp.example:subject-proved:ACTIVE")
    }

    @Test
    fun `a person whose address a service row already stores is disputed and never stops the upgrade`() {
        val db = v77("reconcile_service_address_1337")
        val person = db.legacyUser("Service@example.test", "local", "service-twin")
        db.jdbc.update(
            "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) " +
                "VALUES (gen_random_uuid(), 'service@example.test', 'Service', 'local', 'service', TRUE, FALSE, 'service')",
        )
        db.migratePublic("78")

        repeat(RESTARTS) { db.reconcile() }
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.disposition(person) shouldBe "CONFLICT_DUPLICATE_EMAIL"
        db.secondConnection().storedEmail(person) shouldBe "Service@example.test"

        db.repair(person, correctedEmail = "person@example.test")
        db.reconcile()
        db.readiness() shouldBe "READY:-"
    }

    @Test
    fun `a human row needs the whole System reference while held and after ready`() {
        val legacy = DisputedInstallation(v77("reconcile_whole_reference_1337"))
        val db = legacy.db
        val (upper, lower, robot) = legacy.disputedPeople
        val free =
            requireNotNull(
                db.jdbc.queryForObject(
                    "INSERT INTO public.auth_identities (id, normalized_email, side, local_account_id, state, ever_active) " +
                        "VALUES (gen_random_uuid(), 'free@example.test', 'business', gen_random_uuid(), 'ACTIVE', TRUE) RETURNING id",
                    UUID::class.java,
                ),
            )
        val incomplete =
            listOf(
                DirectReference("human", free, null) to "23514",
                DirectReference("human", null, "system") to "23514",
                DirectReference("human", null, null) to "23514",
                DirectReference("human", UUID.randomUUID(), "system") to "23503",
                DirectReference("service", free, "system") to "23514",
                DirectReference("service", free, null) to "23514",
            )
        val refuseAll = {
            incomplete.forEach { (reference, state) -> withClue(reference) { db.insertDirectly(reference) shouldBe state } }
        }
        refuseAll()

        // Held: the reconciliation writes a whole reference for a repaired person, and the real row writer's insert and
        // update pass the CHECK. The directory writer itself reserves nothing before ready.
        db.repair(robot, correctedEmail = "robot.owner@example.test")
        db.reconcile()
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.secondConnection().identityOf(robot) shouldBe "robot.owner@example.test"
        db.replica().use { replica ->
            shouldThrow<DirectoryUnavailableException> {
                replica.federatedClaim("created@example.test", db.provider("corp"), "https://corp.example", "subject-created")
            }
            val (reserved, account) = db.reservedSystemIdentity("reserved@example.test")
            replica.insertReserved(account, reserved, "reserved@example.test").id shouldBe account
            db.secondConnection().identityOf(account) shouldBe "reserved@example.test"
            replica.updateProfile(legacy.returning, "Changed")
        }
        db.secondConnection().displayName(legacy.returning) shouldBe "Changed"

        db.repair(lower, correctedEmail = "twin.second@example.test")
        db.repair(upper)
        db.jdbc.update("DELETE FROM public.auth_identities WHERE id = ?", free) shouldBe 1
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.replica().use { replica ->
            val created =
                replica.federatedClaim("created@example.test", db.provider("corp"), "https://corp.example", "subject-created")
            db.secondConnection().identityOf(created.user.id) shouldBe "created@example.test"
        }
        refuseAll()
    }

    @Test
    fun `a decision is accepted only when the staged row and its audit row describe the same release`() {
        val db = v77("reconcile_decision_evidence_1337")
        val person = db.legacyUser("person@keys.invalid", "local", "person")
        val other = db.legacyUser("other@keys.invalid", "local", "other")
        db.migratePublic("78")
        db.repair(other, correctedEmail = "other@example.test")
        db.repair(person, correctedEmail = "person@example.test")

        val swapped = "(SELECT decision_audit_id FROM public.auth_directory_inventory WHERE source_id = '$other')"
        val staged = { change: String -> "UPDATE public.auth_directory_inventory SET $change WHERE source_id = '$person'" }
        val recorded = { key: String, value: String ->
            "UPDATE public.auth_directory_audit SET details_json = jsonb_set(details_json, '{$key}', '$value') " +
                "WHERE action = 'directory.repair' AND target_account_id = '$person'"
        }
        val mismatched =
            listOf(
                "no decision" to
                    staged(
                        "decision_audit_id = NULL, decision_revision = NULL, decision_previous_disposition = NULL, decision_outcome = NULL",
                    ),
                "an audit row that does not exist" to staged("decision_audit_id = gen_random_uuid()"),
                "the audit row of another source" to staged("decision_audit_id = $swapped"),
                "an older revision on the row" to staged("revision = revision + 1"),
                "another previous disposition on the row" to staged("decision_previous_disposition = 'CONFLICT_DUPLICATE_EMAIL'"),
                "a removal of a person who exists" to staged("decision_outcome = 'source_removed'"),
                "a record of another source" to recorded("source_id", "\"$other\""),
                "a record of another source kind" to recorded("source_kind", "\"business_identity_link\""),
                "a record of another generation" to recorded("inventory_generation", "2"),
                "a record of an older revision" to recorded("released_revision", "1"),
                "a record of another previous disposition" to recorded("previous_disposition", "\"CONFLICT_DUPLICATE_EMAIL\""),
                "a record of another action" to
                    "UPDATE public.auth_directory_audit SET action = 'directory.note' WHERE target_account_id = '$person'",
            )
        mismatched.forEach { (what, change) ->
            withClue(what) {
                val before = db.decisionOf(person)
                db.jdbc.update(change) shouldBe 1
                db.reconcile()
                db.readiness() shouldBe "HELD:repair_unaudited"
                listOf(person, other).map(db::disposition) shouldBe List(2) { "STAGED" }
                db.restoreDecision(person, before)
            }
        }

        // A decision that removes a person who is still there is none, even when its record agrees.
        db.runbook.decide { release("system_user", person, DirectoryRepairRunbook.SOURCE_REMOVED) }
        db.reconcile()
        db.readiness() shouldBe "HELD:repair_unaudited"

        // The control: the authorized release, undisturbed.
        db.repair(person)
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.secondConnection().identityOf(person) shouldBe "person@example.test"
    }

    @Test
    fun `an audit row the runtime login writes about itself releases nothing`() {
        val db = v77("reconcile_forged_evidence_1337")
        val person = db.legacyUser("person@keys.invalid", "local", "person")
        db.migratePublic("78")
        db.jdbc.update(
            "UPDATE public.auth_directory_inventory SET disposition = 'STAGED', revision = 2, normalized_email = 'person@example.test' " +
                "WHERE source_id = ?",
            person,
        ) shouldBe 1

        db.runtime.update(
            "INSERT INTO public.auth_directory_audit (id, correlation_id, actor_side, actor_id, action, target_side, target_account_id, " +
                "outcome, reason_code, details_json) VALUES (gen_random_uuid(), gen_random_uuid(), 'migration', 'dp_migrator', " +
                "'directory.repair', 'system', ?, 'RELEASED', 'operator_repair', jsonb_build_object('source_kind', 'system_user', " +
                "'source_id', ?::text, 'inventory_generation', 1, 'released_revision', 2, " +
                "'previous_disposition', 'CONFLICT_RESERVED_EMAIL', 'decision_outcome', 'released'))",
            person,
            person.toString(),
        ) shouldBe 1
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "HELD:repair_unaudited"
            db.secondConnection().identityOf(person) shouldBe null
        }
        val refused =
            shouldThrow<DataAccessException> {
                db.runtime.update("UPDATE public.auth_directory_inventory SET decision_outcome = 'released' WHERE source_id = ?", person)
            }
        (refused.mostSpecificCause as SQLException).sqlState shouldBe "42501"

        db.runbook.decide { release("system_user", person) }
        db.reconcile()
        db.readiness() shouldBe "READY:-"
    }

    @Test
    fun `a person who is gone settles only by the decision that removed them`() {
        val db = v77("reconcile_person_gone_1337")
        val gone = db.legacyUser("gone@keys.invalid", "corp", "subject-gone")
        db.legacyUser("stays@example.test", "local", "stays@example.test")
        db.migratePublic("78")
        db.jdbc.update("DELETE FROM public.users WHERE id = ?", gone) shouldBe 1

        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "HELD:legacy_source_missing"
            db.disposition(gone) shouldBe "CONFLICT_RESERVED_EMAIL"
        }
        // A release that does not say the person was removed is not that decision.
        db.repair(gone)
        db.reconcile()
        db.readiness() shouldBe "HELD:legacy_source_missing"

        db.runbook.decide { release("system_user", gone, DirectoryRepairRunbook.SOURCE_REMOVED) }
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.stagedRecord(gone) shouldBe "RECONCILED|source_removed|$gone|corp|subject-gone"
    }

    @Test
    fun `a credential awarded to the System person stays theirs and no Business reservation can take it`() {
        val db = v77("reconcile_system_awarded_1337")
        val person = db.legacyUser("person@example.test", "corp", "subject-1")
        db.oidcProviderBeforeV78("corp", "https://corp.example")
        db.migrateBusiness("1")
        val principal = db.businessHuman()
        val link = db.legacyLink(principal, "https://corp.example", "subject-1", "REVOKED")
        db.migratePublic("78")
        db.oidcNamespace("corp", "https://corp.example")
        db.migrateBusiness("2")
        db.reconcile()
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        listOf(person, link).map(db::disposition) shouldBe List(2) { "CONFLICT_DUPLICATE_CREDENTIAL" }

        // The link disappears without a decision: its own hold, and the person is not awarded anything by it.
        db.jdbc.execute("CREATE TABLE public.kept_link AS SELECT * FROM business_auth.identity_links")
        db.jdbc.update("DELETE FROM business_auth.identity_links WHERE id = ?", link) shouldBe 1
        db.reconcile()
        db.readiness() shouldBe "HELD:legacy_source_missing"
        db.bindings() shouldBe emptyList()
        db.jdbc.execute("INSERT INTO business_auth.identity_links SELECT * FROM public.kept_link")
        db.jdbc.execute("DROP TABLE public.kept_link")

        db.runbook.decide {
            awardToSystem(link)
            release("business_identity_link", link, DirectoryRepairRunbook.SOURCE_REMOVED)
            release("system_user", person)
        }
        db.reconcile()
        db.migrateBusiness("3")
        db.reconcile()

        db.readiness() shouldBe "READY:-"
        db.bindings() shouldBe listOf("system:$person:https://corp.example:subject-1:ACTIVE")
        db.stagedRecord(link) shouldBe "RECONCILED|source_removed|$principal|https://corp.example|subject-1"
        db.replica().use { replica ->
            replica
                .businessReservation(principal, "principal@example.test", db.provider("corp"), "https://corp.example", "subject-1")
                .shouldBeInstanceOf<DirectoryReservationOutcome.Conflict>()
                .reasonCode shouldBe SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
        }
    }

    @Test
    fun `signs of an earlier Business installation without its links hold from the first staging`() {
        val db = v77("reconcile_partial_restore_1337")
        db.oidcProviderBeforeV78("corp", "https://corp.example")
        val person = db.legacyUser("person@example.test", "corp", "subject-1")
        db.migrateBusiness("1")
        db.jdbc.execute("DROP TABLE business_auth.identity_links CASCADE")
        db.migratePublic("78")
        db.oidcNamespace("corp", "https://corp.example")
        db.readiness() shouldBe "HELD:missing_prior_business_inventory"

        val holds = {
            db.reconcile()
            db.readiness() shouldBe "HELD:missing_prior_business_inventory"
            db.bindings() shouldBe emptyList()
            db.disposition(person) shouldBe "STAGED"
        }
        repeat(RESTARTS) { holds() }
        db.replica().use { replica ->
            replica.newLocalAccount("newcomer@example.test").shouldBeInstanceOf<DirectoryReservationOutcome.Impaired>().reasonCode shouldBe
                SharedLoginDirectoryReasons.DIRECTORY_READINESS_HELD
        }

        // An empty relation in the place of the lost one is not the inventory, and neither is dropping what is left.
        db.jdbc.execute("CREATE TABLE business_auth.identity_links (id UUID, principal_id UUID, issuer TEXT, subject TEXT)")
        holds()
        db.jdbc.execute("DROP SCHEMA business_auth CASCADE")
        holds()
    }

    /**
     * #1337 D5: session use checks directory ownership the way issuance does. A password session minted before the upgrade
     * for a disputed person stops on its next request; the same kind of session of an undisputed person on the same held
     * installation keeps working; a directory identity disabled through another replica ends it there too.
     */
    @Test
    fun `a password session issued before the upgrade ends for a disputed person and survives for an undisputed one`() {
        val db = v77("reconcile_session_use_1337")
        val twin = db.legacyUser("twin@example.test", "local", "twin-lower")
        val upperTwin = db.legacyUser("Twin@Example.test", "local", "twin-upper")
        val settled = db.legacyUser("settled@example.test", "local", "settled@example.test")
        listOf(twin, upperTwin, settled).forEach(db::legacyFactor)
        val sessions =
            mapOf(
                twin to LegacySessions.password(twin, "twin@example.test"),
                upperTwin to LegacySessions.password(upperTwin, "Twin@Example.test"),
                settled to LegacySessions.password(settled, "settled@example.test"),
            )
        db.migratePublic("78")
        db.reconcile()
        db.disposition(twin) shouldBe "CONFLICT_DUPLICATE_EMAIL"
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"

        db.replica().use { first ->
            db.replica().use { second ->
                listOf(twin, upperTwin).forEach { person ->
                    withClue("disputed $person") {
                        val refused = first.useSession(sessions.getValue(person))
                        refused.principal shouldBe null
                        refused.error?.code shouldBe "auth.session.invalid"
                        refused.cookieCleared shouldBe true
                        db.sessionEndedAudits(person) shouldBe 1
                    }
                }
                // Control: the undisputed person's pre-upgrade session works on both replicas of the held installation.
                listOf(first, second).forEach { replica ->
                    val kept = replica.useSession(sessions.getValue(settled))
                    kept.principal?.userId shouldBe settled
                    kept.error shouldBe null
                    kept.cookieCleared shouldBe false
                }
                db.sessionEndedAudits(settled) shouldBe 0

                // The directory identity alone is disabled, committed by another connection; the person row stays active.
                db.jdbc.update(
                    "UPDATE public.auth_identities SET state = 'DISABLED', revision = revision + 1 WHERE local_account_id = ?",
                    settled,
                ) shouldBe 1
                db.jdbc.queryForObject("SELECT is_active::text FROM public.users WHERE id = ?", String::class.java, settled) shouldBe
                    "true"
                val ended = second.useSession(sessions.getValue(settled))
                ended.principal shouldBe null
                ended.error?.code shouldBe "auth.session.invalid"
                ended.cookieCleared shouldBe true
                db.sessionEndedAudits(settled) shouldBe 1
            }
        }
    }

    /** The audit rows of sessions [person] lost because the directory no longer maps them (#1337 r11 D5). */
    private fun UpgradedInstallation.sessionEndedAudits(person: UUID): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM public.audit_log WHERE event = 'auth.session.login_identity_inactive' AND user_id = ?",
                Int::class.java,
                person,
            ),
        )

    /**
     * #1337 D6: a workspace add resolves the person through the directory. The disputed twin whose stored spelling already
     * equals the normalized input is not picked: it gets the ordinary pending invitation, and neither twin can consume it.
     */
    @Test
    fun `a workspace add never picks a disputed person by stored spelling and only a mapped person is added`() {
        val db = v77("reconcile_workspace_add_1337")
        val twins =
            listOf(db.legacyUser("twin@example.test", "local", "twin-lower"), db.legacyUser("Twin@Example.test", "local", "twin-upper"))
        val mapped = db.legacyUser("mapped@example.test", "local", "mapped@example.test")
        val admin = db.legacyUser("ws-admin@example.test", "local", "ws-admin@example.test")
        db.migratePublic("78")
        db.reconcile()
        twins.forEach { db.disposition(it) shouldBe "CONFLICT_DUPLICATE_EMAIL" }
        db.jdbc.update("INSERT INTO public.workspaces (id, name, display_name) VALUES (gen_random_uuid(), 'disputed-add', 'Add')")
        val principal = AuthenticatedPrincipal(admin, "ws-admin@example.test", "Admin", AuthMethod.OIDC, superAdmin = true)
        val members = { person: UUID -> count(db, "SELECT count(*) FROM public.workspace_members WHERE user_id = '$person'") }
        val invited = { count(db, "SELECT count(*) FROM public.workspace_invitations WHERE email = 'twin@example.test'") }

        db.replica().use { replica ->
            val signIn = replica.signIn()
            signIn.workspaces.addMember(principal, "disputed-add", "twin@example.test", WorkspaceRole.AUTHOR) shouldBe
                WorkspaceService.AddMemberOutcome.Invited("twin@example.test", WorkspaceRole.AUTHOR)
            twins.forEach { members(it) shouldBe 0L }
            invited() shouldBe 1L

            // Control: the mapped person is added at once, with no invitation.
            signIn.workspaces
                .addMember(principal, "disputed-add", "Mapped@Example.test", WorkspaceRole.AUTHOR)
                .shouldBeInstanceOf<WorkspaceService.AddMemberOutcome.Added>()
                .row.userId shouldBe mapped
            members(mapped) shouldBe 1L

            // Neither twin's completing sign-in consumes the pending invitation.
            val stored = UserRepository(NamedParameterJdbcTemplate(db.jdbc))
            twins.forEach { twin ->
                shouldThrow<SessionInvalidException> { signIn.complete(requireNotNull(stored.findById(twin))) }
                members(twin) shouldBe 0L
            }
            invited() shouldBe 1L
        }
    }

    private fun count(
        db: UpgradedInstallation,
        sql: String,
    ): Long = db.jdbc.queryForObject(sql, Long::class.java) ?: 0L

    /**
     * #1337 r11 D8: the key V78 stages and the reconciliation writes is the live normalizer's for every legacy address, or the
     * row is held; never another spelling. Run on the default collation and, when the image has it, with the address column
     * under `tr-x-icu`, whose `lower()` turns `I` into a dotless `ı`.
     */
    @Test
    fun `every legacy address is keyed exactly as the live normalizer keys it or held, on the default and a Turkish collation`() {
        val turkish = keyEveryVector(collation = null)
        println("D8 vectors: default collation checked; $TURKISH available=$turkish")
        if (turkish) keyEveryVector(collation = TURKISH)
    }

    /** Stages every vector under [collation] (the database default when null); answers whether `tr-x-icu` exists here. */
    private fun keyEveryVector(collation: String?): Boolean =
        withClue(collation ?: "default") {
            val db = v77("reconcile_email_key_${collation?.filter(Char::isLetter) ?: "default"}_1337")
            collation?.let { db.jdbc.execute("ALTER TABLE public.users ALTER COLUMN email TYPE TEXT COLLATE \"$it\"") }
            val people = emailVectors().mapIndexed { index, raw -> db.legacyUser(raw, "local", "vector-$index") to raw }
            db.migratePublic("78")
            db.reconcile()
            val second = db.secondConnection()
            val mismatches =
                people.mapNotNull { (person, raw) ->
                    mismatchOf(raw, db.disposition(person), second.identityOf(person), second.storedEmail(person))
                        ?.let { "${escape(raw)}: $it" }
                }
            mismatches shouldBe emptyList()
            // An address with a character outside ASCII is held, never keyed by the database.
            people.filter { (_, raw) -> raw.any { it.code >= ASCII_LIMIT } }.forEach { (person, raw) ->
                withClue(escape(raw)) { db.disposition(person) shouldBe "CONFLICT_UNREPRESENTABLE_EMAIL" }
            }
            db.jdbc.queryForObject("SELECT count(*) FROM pg_collation WHERE collname = ?", Long::class.java, TURKISH) == 1L
        }

    /**
     * What is wrong with one staged vector, or null: the row must be held exactly when the live writer refuses the address
     * (or it is not ASCII), and a row that is not held carries the live key on both the identity and the account.
     */
    private fun mismatchOf(
        raw: String,
        disposition: String?,
        key: String?,
        stored: String?,
    ): String? {
        val live = LoginEmailNormalizer.normalizeOrNull(raw)
        val held = disposition?.startsWith("CONFLICT_") == true
        return when {
            live == null && !held -> "refused by the live writer but $disposition"
            live != null && raw.all { it.code < ASCII_LIMIT } && held -> "accepted by the live writer but $disposition"
            held && key != null -> "held with a directory row"
            !held && (key != live || stored != live) -> "keyed '$key', live '$live'"
            else -> null
        }
    }

    @Test
    fun `a single tab-trailing address with no rival reaches READY under the live normalizer's key`() {
        val db = v77("reconcile_tab_trailing_1337")
        val raw = "Solo.Person@Example.test\t"
        val person = db.legacyUser(raw, "local", "solo")
        db.migratePublic("78")
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.disposition(person) shouldBe "RECONCILED"
        val second = db.secondConnection()
        second.storedEmail(person) shouldBe LoginEmailNormalizer.normalizeOrNull(raw)
        second.identityOf(person) shouldBe "solo.person@example.test"
    }

    /** Every ASCII control or separator around an address, plus case, Unicode letters and the Turkish I in four forms. */
    private fun emailVectors(): List<String> {
        val around =
            ((1..0x1F) + 0x7F).map { code ->
                val c = code.toChar()
                "${c}ctl-${code.toString(HEX)}@example.test$c"
            }
        val shapes =
            listOf(
                "plain@example.test",
                "  spaced@example.test  ",
                "tabbed@example.test\t",
                "\r\ncrlf@example.test\r\n",
                "MiXeD.Case@Example.TEST",
                "KATE.IVY@EXAMPLE.TEST",
                "inside\tTab@example.test",
                "JOSÉ@EXAMPLE.COM",
                "İLKER@EXAMPLE.COM",
                "ılker@example.com",
                "\u00A0nbsp@example.test\u00A0",
                "\u212Aelvin@example.test",
            )
        return around + shapes
    }

    private fun escape(raw: String): String =
        raw.map { if (it.code < ' '.code || it.code > '~'.code) "\\u%04X".format(it.code) else "$it" }.joinToString("")

    /**
     * #1337 r11 D4: the staged issuer and subject of a Business link are what the checkpoint witnessed. A link that comes back
     * with the same ID and principal but another subject is held with both observations readable and binds neither subject;
     * only a decision naming exactly the link's current pair releases it, and an exact restore keeps its path.
     */
    @Test
    fun `a link restored with another subject is held and only a decision naming the link's own pair releases it`() {
        val db = v77("reconcile_link_contradiction_1337")
        db.oidcProviderBeforeV78("corp", "https://corp.example")
        db.migrateBusiness("1")
        val principal = db.businessHuman()
        val link = db.legacyLink(principal, ISSUER, "subject-witnessed", "ACTIVE")
        val controlPrincipal = db.businessHuman()
        val control = db.legacyLink(controlPrincipal, ISSUER, "subject-control", "ACTIVE")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.migrateBusiness("2")
        // Another restore brings the link back under its ID and principal with another valid subject; the control exactly.
        db.jdbc.update("UPDATE business_auth.identity_links SET subject = 'subject-current' WHERE id = ?", link) shouldBe 1
        db.jdbc.update("UPDATE business_auth.identity_links SET subject = subject WHERE id = ?", control) shouldBe 1
        val linkSubject = {
            db.jdbc.queryForObject("SELECT subject FROM business_auth.identity_links WHERE id = ?", String::class.java, link)
        }
        val held = { decided: String ->
            db.reconcile()
            db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
            db.stagedRecord(link) shouldBe "CONFLICT_AMBIGUOUS_OWNER|$CONTRADICTION|$principal|$ISSUER|subject-witnessed"
            accepted(db, link) shouldBe decided
            linkSubject() shouldBe "subject-current"
            db.disposition(control) shouldBe "STAGED"
            db.bindings() shouldBe emptyList()
        }
        repeat(RESTARTS) { held("-|-") }

        // A decision naming a third pair releases nothing: the link does not name it.
        db.runbook.decide { acceptLinkCredential(link, ISSUER, "subject-third") }
        held("$ISSUER|subject-third")

        // A plain release with the staged pair is not acceptance either: the link still names another subject.
        db.runbook.decide { release("business_identity_link", link) }
        held("-|-")

        // The accepted pair written beside a plain release's record is no decision: everything holds as unaudited.
        db.runbook.decide { release("business_identity_link", link) }
        val plantPair =
            "UPDATE public.auth_directory_inventory SET decision_accepted_issuer = ?, decision_accepted_subject = ? " +
                "WHERE source_id = ?"
        db.jdbc.update(plantPair, ISSUER, "subject-current", link) shouldBe 1
        db.reconcile()
        db.readiness() shouldBe "HELD:repair_unaudited"
        db.bindings() shouldBe emptyList()
        db.jdbc.update(plantPair, null, null, link) shouldBe 1
        held("-|-")

        // The decision naming exactly the link's current pair releases it; the witnessed pair stays on the staged row.
        db.runbook.decide { acceptLinkCredential(link, ISSUER, "subject-current") }
        db.reconcile()
        db.disposition(link) shouldBe "STAGED"
        db.migrateBusiness("3")
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.bindings().sorted() shouldBe
            listOf(
                "business:$controlPrincipal:$ISSUER:subject-control:QUARANTINED",
                "business:$principal:$ISSUER:subject-current:QUARANTINED",
            ).sorted()
        db.stagedRecord(link) shouldBe "QUARANTINED_NO_EMAIL|$principal|$ISSUER|subject-witnessed"
        db.stagedRecord(control) shouldBe "QUARANTINED_NO_EMAIL|$controlPrincipal|$ISSUER|subject-control"
        // A start after READY still accepts the decision and the binding it names.
        db.reconcile()
        db.readiness() shouldBe "READY:-"
    }

    @Test
    fun `an accepted pair requires an explicit release outcome`() {
        val (db, link) = restoredLink("pair_check_1337")
        val pair = "decision_accepted_issuer = ?, decision_accepted_subject = ?"
        val update = "UPDATE public.auth_directory_inventory SET $pair WHERE source_id = ?"
        val missing = shouldThrow<DataAccessException> { db.jdbc.update(update, ISSUER, "subject-current", link) }
        assertPairCheck(missing)
        val removed =
            shouldThrow<DataAccessException> {
                db.jdbc.update(
                    "UPDATE public.auth_directory_inventory SET $pair, decision_outcome = 'source_removed', " +
                        "decision_audit_id = gen_random_uuid(), decision_previous_disposition = disposition, " +
                        "decision_revision = revision WHERE source_id = ?",
                    ISSUER,
                    "subject-current",
                    link,
                )
            }
        assertPairCheck(removed)
        accepted(db, link) shouldBe "-|-"
        db.reconcile()
        db.disposition(link) shouldBe "CONFLICT_AMBIGUOUS_OWNER"
        db.runbook.decide { acceptLinkCredential(link, ISSUER, "subject-current") }
        db.startDirectorySteps(business = true) shouldBe null
        db.bindings().single().substringAfter(ISSUER) shouldBe ":subject-current:QUARANTINED"
    }

    private fun assertPairCheck(error: DataAccessException) {
        val cause = error.mostSpecificCause as SQLException
        cause.sqlState shouldBe "23514"
        cause.message.orEmpty().contains("chk_auth_directory_inventory_accepted") shouldBe true
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an accepted pair at revision one holds even with matching audit`(audited: Boolean) {
        val (db, link) = restoredLink("pair_revision_one_$audited")
        db.jdbc.update(
            "UPDATE public.auth_directory_inventory SET decision_accepted_issuer = ?, decision_accepted_subject = ?, " +
                "decision_outcome = 'released', decision_revision = revision, decision_previous_disposition = disposition, " +
                "decision_audit_id = gen_random_uuid() WHERE source_id = ? AND revision = 1 AND disposition = 'STAGED'",
            ISSUER,
            "subject-current",
            link,
        ) shouldBe 1
        if (audited) plantMatchingAudit(db, link)
        val witnessed = requireNotNull(db.stagedRecord(link))

        fun assertHeld() {
            db.readiness() shouldBe "HELD:repair_unaudited"
            db.stagedRecord(link) shouldBe witnessed
            db.disposition(link) shouldBe "STAGED"
            db.bindings() shouldBe emptyList()
        }
        db.reconcile()
        val afterReconciliation = db.readiness() to db.stagedRecord(link)
        db.bindings() shouldBe emptyList()
        val failure = runCatching { db.migrateBusiness("3") }.exceptionOrNull()
        db.bindings() shouldBe emptyList()
        val stopped = "business_auth V3 backfill stopped: incomplete legacy inventory"
        generateSequence(failure) { it.cause }.any { it.message.orEmpty().contains(stopped) } shouldBe true
        afterReconciliation shouldBe ("HELD:repair_unaudited" to witnessed)
        assertHeld()
        repeat(RESTARTS) {
            db.startDirectorySteps(business = true).orEmpty().contains(stopped) shouldBe true
            assertHeld()
        }
    }

    private fun plantMatchingAudit(
        db: UpgradedInstallation,
        link: UUID,
    ) {
        db.jdbc.update(
            """
            INSERT INTO public.auth_directory_audit (
                id, correlation_id, actor_side, actor_id, action, target_side, target_account_id,
                before_revision, after_revision, outcome, reason_code, details_json
            )
            SELECT decision_audit_id, gen_random_uuid(), 'migration', current_user, 'directory.repair', side, owner_id,
                   revision - 1, revision, 'RELEASED', 'operator_repair',
                   jsonb_build_object('source_kind', source_kind, 'source_id', source_id,
                                      'inventory_generation', inventory_generation, 'released_revision', revision,
                                      'previous_disposition', decision_previous_disposition,
                                      'decision_outcome', decision_outcome, 'accepted_link_credential', true)
              FROM public.auth_directory_inventory WHERE source_id = ?
            """.trimIndent(),
            link,
        ) shouldBe 1
    }

    private fun restoredLink(name: String): Pair<UpgradedInstallation, UUID> {
        val db = v77(name)
        db.oidcProviderBeforeV78("corp", ISSUER)
        db.migrateBusiness("1")
        val link = db.legacyLink(db.businessHuman(), ISSUER, "subject-witnessed", "ACTIVE")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.migrateBusiness("2")
        db.jdbc.update("UPDATE business_auth.identity_links SET subject = 'subject-current' WHERE id = ?", link) shouldBe 1
        return db to link
    }

    private fun accepted(
        db: UpgradedInstallation,
        link: UUID,
    ): String? =
        db.jdbc.queryForObject(
            "SELECT COALESCE(decision_accepted_issuer, '-') || '|' || COALESCE(decision_accepted_subject, '-') " +
                "FROM public.auth_directory_inventory WHERE source_id = ?",
            String::class.java,
            link,
        )

    private fun v77(name: String): UpgradedInstallation {
        val ref = SharedE2e.scratchDatabase(name)
        MetadataLogins.provision(ref.jdbcUrl, ref.username, ref.password)
        return UpgradedInstallation(ref).also { it.migratePublic("77") }
    }

    private companion object {
        const val RESTARTS = 2
        const val ISSUER = "https://corp.example"
        const val TURKISH = "tr-x-icu"
        const val ASCII_LIMIT = 0x80
        const val HEX = 16
        const val CONTRADICTION = "link credential differs from the staged credential"
    }
}
