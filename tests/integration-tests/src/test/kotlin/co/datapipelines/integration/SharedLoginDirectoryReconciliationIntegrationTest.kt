package co.datapipelines.integration

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.DirectoryReservationConflictException
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryUnavailableException
import co.datapipelines.auth.LocalAuthService
import co.datapipelines.auth.LoginEmailNormalizer
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.SessionInvalidException
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.SQLException
import java.util.Locale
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
        val twin = db.legacyUser("twin@example.test", "local", "twin@example.test")
        db.legacyUser("Twin@Example.test", "local", "Twin@Example.test")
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
        val oneUpper = db.legacyUser("One@Example.test", "local", "One@Example.test", id = UUID(0L, 1L))
        val oneLower = db.legacyUser("one@example.test", "local", "one@example.test", id = UUID(0L, 2L))
        val twoUpper = db.legacyUser("Two@Example.test", "local", "Two@Example.test", id = UUID(0L, 3L))
        val twoLower = db.legacyUser("two@example.test", "local", "two@example.test", id = UUID(0L, 4L))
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
        // r3 D1 + r16 W1/W2: registering a provider after the cutover adds no legacy registration record and moves no held row.
        db.reconcile()
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.disposition(person) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
        db.legacyRegistrations() shouldBe emptyList()

        // Releasing without block H still holds: the live registry never resolves a legacy row.
        db.repair(person)
        db.reconcile()
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.disposition(person) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
        db.conflictDetail(person) shouldBe "registration not in legacy registration record"
        db.bindings() shouldBe emptyList()

        // H11: block H records the legacy registration against the verified provider, then block F releases the person.
        db.runbook.decide {
            recordLegacyRegistration("corp", db.provider("corp"))
            release("system_user", person)
        }
        db.reconcile()

        db.readiness() shouldBe "READY:-"
        db.bindings() shouldBe listOf("system:$person:https://corp.example:subject-1:ACTIVE")
        db.jdbc.queryForList(
            "SELECT outcome FROM public.auth_directory_audit WHERE action = 'directory.reconciliation' ORDER BY before_revision",
            String::class.java,
        ) shouldBe listOf("HELD", "HELD", "HELD", "HELD", "READY")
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
        db.legacyRegistrations() shouldBe emptyList()

        // r16 H8: verifying the provider after cutover writes no legacy registration record; block H is still required.
        db.jdbc.update("UPDATE public.auth_provider_namespaces SET state = 'VERIFIED' WHERE provider_id = ?", provider) shouldBe 1
        db.reconcile()
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.repair(person)
        db.reconcile()
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.disposition(person) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
        db.conflictDetail(person) shouldBe "registration not in legacy registration record"

        db.runbook.decide {
            recordLegacyRegistration("corp", provider)
            release("system_user", person)
        }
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
        // r17 X3: the fixture's local subject is its own raw address now; block A rewrites the address, never the subject.
        second.storedLogin(legacy.innerSpace) shouldBe "inner.space@example.test|local|Inner Space@example.test"
        second.storedLogin(legacy.blankSubject) shouldBe "blank.subject@example.test|corp|subject-proved"
        second.storedLogin(legacy.longSubject) shouldBe "long.subject@example.test|bootstrap|long.subject@example.test"
        db.bindings() shouldBe listOf("system:${legacy.blankSubject}:https://corp.example:subject-proved:ACTIVE")
    }

    @Test
    fun `a person whose address a service row already stores is disputed and never stops the upgrade`() {
        val db = v77("reconcile_service_address_1337")
        val person = db.legacyUser("Service@example.test", "local", "Service@example.test")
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
        val person = db.legacyUser("person@keys.invalid", "local", "person@keys.invalid")
        val other = db.legacyUser("other@keys.invalid", "local", "other@keys.invalid")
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
        val person = db.legacyUser("person@keys.invalid", "local", "person@keys.invalid")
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
     * for a disputed person stops on its next request. An undisputed person on the same held installation proves again once,
     * because the older cookie names no recorded sign-in (#1239), and the new session works on every replica; a directory
     * identity disabled through another replica ends it there too.
     */
    @Test
    fun `a password session issued before the upgrade ends for a disputed person and asks an undisputed one for fresh proof`() {
        val db = v77("reconcile_session_use_1337")
        val twin = db.legacyUser("twin@example.test", "local", "twin@example.test")
        val upperTwin = db.legacyUser("Twin@Example.test", "local", "Twin@Example.test")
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
        db.migratePublic("81")
        val renewed = LegacySessions.password(settled, "settled@example.test", E2eSession.openSignIn(db.jdbc, settled))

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
                val unrecorded = first.useSession(sessions.getValue(settled))
                unrecorded.principal shouldBe null
                unrecorded.error?.code shouldBe "auth.mfa_required"
                // Control: the undisputed person's new session works on both replicas of the held installation.
                listOf(first, second).forEach { replica ->
                    val kept = replica.useSession(renewed)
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
                val ended = second.useSession(renewed)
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
            listOf(
                db.legacyUser("twin@example.test", "local", "twin@example.test"),
                db.legacyUser("Twin@Example.test", "local", "Twin@Example.test"),
            )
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
            val people = emailVectors().mapIndexed { index, raw -> db.legacyUser(raw, "local", raw) to raw }
            db.migratePublic("78")
            db.reconcile()
            val second = db.secondConnection()
            val mismatches =
                people.mapNotNull { (person, raw) ->
                    mismatchOf(raw, db.disposition(person), second.identityOf(person), second.storedEmail(person))
                        ?.let { "${escape(raw)}: $it" }
                }
            mismatches shouldBe emptyList()
            // An address whose live key has a character outside ASCII is held, never keyed by the database (r14 N4).
            val held = people.filter { (_, raw) -> LoginEmailNormalizer.normalizeOrNull(raw).orEmpty().any { it.code >= ASCII_LIMIT } }
            held.map { (_, raw) -> escape(raw) }.sorted() shouldBe HELD_VECTORS
            held.forEach { (person, raw) ->
                withClue(escape(raw)) { db.disposition(person) shouldBe "CONFLICT_UNREPRESENTABLE_EMAIL" }
            }
            db.jdbc.queryForObject("SELECT count(*) FROM pg_collation WHERE collname = ?", Long::class.java, TURKISH) == 1L
        }

    /**
     * What is wrong with one staged vector, or null: the row must be held exactly when the live writer refuses the address
     * (or its key is not ASCII), and a row that is not held carries the live key on both the identity and the account.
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
            live != null && live.all { it.code < ASCII_LIMIT } && held -> "accepted by the live writer but $disposition"
            held && key != null -> "held with a directory row"
            !held && (key != live || stored != live) -> "keyed '$key', live '$live'"
            else -> null
        }
    }

    /**
     * #1337 r14 N4: for every Unicode code point (NUL and the surrogates left out) before, after and inside an address, the
     * staged key is Kotlin's `trim()` and `lowercase(Locale.ROOT)` when that is ASCII and nothing otherwise. The database
     * computes all of them in one statement and answers only the keys it gives, so a missing one and an extra one both show.
     */
    @Test
    fun `the staged key equals the live rule for every code point in every place, on the default and a Turkish collation`() {
        val db = v77("reconcile_every_code_point_1337")
        db.migratePublic("78")
        val expected =
            (1..Character.MAX_CODE_POINT)
                .filter { it !in SURROGATES }
                .flatMap { code ->
                    val c = String(Character.toChars(code))
                    listOf("${c}ab@example.test", "ab@example.test$c", "a${c}b@example.test").mapIndexedNotNull { place, raw ->
                        val live = raw.trim().lowercase(Locale.ROOT)
                        if (live.all { it.code < ASCII_LIMIT }) "$code|$place|$live" else null
                    }
                }.toSet()
        // Every ASCII character in three places, and the Unicode spaces and the Kelvin sign where they give an ASCII key.
        withClue("the live rule's own answers") { (expected.size > ASCII_KEYS) shouldBe true }
        val turkish = count(db, "SELECT count(*) FROM pg_collation WHERE collname = '$TURKISH'") == 1L
        listOfNotNull("default", TURKISH.takeIf { turkish }).forEach { collation ->
            val keys =
                db.jdbc
                    .queryForList(
                        """
                        SELECT code || '|' || place || '|' || key
                          FROM (
                              SELECT c.code, p.place,
                                     public.auth_legacy_login_email_key((
                                         CASE p.place
                                             WHEN 0 THEN chr(c.code) || 'ab@example.test'
                                             WHEN 1 THEN 'ab@example.test' || chr(c.code)
                                             ELSE 'a' || chr(c.code) || 'b@example.test'
                                         END
                                     ) COLLATE "$collation") AS key
                                FROM generate_series(1, ${Character.MAX_CODE_POINT}) AS c (code)
                               CROSS JOIN (VALUES (0), (1), (2)) AS p (place)
                               WHERE c.code NOT BETWEEN ${SURROGATES.first} AND ${SURROGATES.last}
                          ) every
                         WHERE key IS NOT NULL
                        """.trimIndent(),
                        String::class.java,
                    ).map { checkNotNull(it) { "the query selects only non-null values" } }
            withClue("$collation: keyed otherwise") { (keys.toSet() - expected).map(::escape).sorted() shouldBe emptyList() }
            withClue("$collation: not keyed") { (expected - keys.toSet()).map(::escape).sorted() shouldBe emptyList() }
            println("N4 code points: collation $collation gave ${keys.size} keys, all equal to the live rule")
        }
    }

    /** A spelling with the Kelvin sign or a no-break space is the same login as its plain ASCII twin, so neither person wins. */
    @ParameterizedTest
    @ValueSource(strings = ["\u212Aelvin@example.test", "\u00A0kelvin@example.test"])
    fun `an ASCII person and a twin whose spelling has the same live key are both disputed`(spelling: String) {
        val db = v77("reconcile_unicode_twin_${spelling.first().code}_1337")
        val plain = db.legacyUser("kelvin@example.test", "local", "kelvin@example.test")
        val twin = db.legacyUser(spelling, "local", spelling)
        val admin = db.legacyUser("ws-admin@example.test", "local", "ws-admin@example.test")
        db.legacyFactor(plain)
        val session = LegacySessions.password(plain, "kelvin@example.test")
        db.migratePublic("78")
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
            listOf(plain, twin).map(db::disposition) shouldBe List(2) { "CONFLICT_DUPLICATE_EMAIL" }
            listOf(plain, twin).map(db.secondConnection()::identityOf) shouldBe listOf(null, null)
        }
        db.migratePublic("81")
        db.jdbc.update("INSERT INTO public.workspaces (id, name, display_name) VALUES (gen_random_uuid(), 'twin-add', 'Add')")
        val principal = AuthenticatedPrincipal(admin, "ws-admin@example.test", "Admin", AuthMethod.OIDC, superAdmin = true)
        db.replica().use { replica ->
            val refused = replica.useSession(session)
            refused.principal shouldBe null
            refused.error?.code shouldBe "auth.session.invalid"
            replica.signIn().workspaces.addMember(principal, "twin-add", "kelvin@example.test", WorkspaceRole.AUTHOR) shouldBe
                WorkspaceService.AddMemberOutcome.Invited("kelvin@example.test", WorkspaceRole.AUTHOR)
        }
        count(db, "SELECT count(*) FROM public.workspace_members WHERE user_id IN ('$plain', '$twin')") shouldBe 0L
    }

    /** Only proved keys can be compared, so a repaired non-ASCII address waits until every other one is proved (r14 N4). */
    @Test
    fun `a repaired non-ASCII address waits for the other unproved one and an ASCII repair does not`() {
        val db = v77("reconcile_non_ascii_twins_1337")
        val upper = db.legacyUser("JOS\u00C9@EXAMPLE.TEST", "local", "JOS\u00C9@EXAMPLE.TEST")
        val lower = db.legacyUser("jos\u00E9@example.test", "local", "jos\u00E9@example.test")
        val plain = db.legacyUser("no-at-sign", "local", "no-at-sign")
        db.migratePublic("78")
        db.reconcile()
        val second = db.secondConnection()
        listOf(upper, lower).map(db::disposition) shouldBe List(2) { "CONFLICT_UNREPRESENTABLE_EMAIL" }

        db.repair(plain, correctedEmail = "plain@example.test")
        db.repair(upper, correctedEmail = "jos\u00E9@example.test")
        repeat(RESTARTS) {
            db.reconcile()
            second.identityOf(plain) shouldBe "plain@example.test"
            db.disposition(upper) shouldBe "CONFLICT_UNREPRESENTABLE_EMAIL"
            db.jdbc.queryForObject(
                "SELECT conflict_detail FROM public.auth_directory_inventory WHERE source_id = ?",
                String::class.java,
                upper,
            ) shouldBe "another non-ASCII address is still unproved"
            listOf(upper, lower).map(second::identityOf) shouldBe listOf(null, null)
        }

        // Both proved to be one login: neither is chosen.
        db.runbook.decide {
            address(lower, "jos\u00E9@example.test")
            listOf(upper, lower).forEach { release("system_user", it) }
        }
        db.reconcile()
        listOf(upper, lower).map(db::disposition) shouldBe List(2) { "CONFLICT_DUPLICATE_EMAIL" }
        listOf(upper, lower).map(second::identityOf) shouldBe listOf(null, null)

        db.runbook.decide {
            address(lower, "jos\u00E9.second@example.test")
            listOf(upper, lower).forEach { release("system_user", it) }
        }
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        listOf(upper, lower).map(second::identityOf) shouldBe listOf("jos\u00E9@example.test", "jos\u00E9.second@example.test")
    }

    @Test
    fun `a single tab-trailing address with no rival reaches READY under the live normalizer's key`() {
        val db = v77("reconcile_tab_trailing_1337")
        val raw = "Solo.Person@Example.test\t"
        val person = db.legacyUser(raw, "local", raw)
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
                "business:$principal:$ISSUER:subject-witnessed:REVOKED",
            ).sorted()
        assertTombstone(db, principal, "subject-witnessed", identityOwned = false)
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
        db.bindings().map { it.substringAfter(ISSUER) }.sorted() shouldBe
            listOf(":subject-current:QUARANTINED", ":subject-witnessed:REVOKED")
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

    /**
     * #1337 r13 M2: a person's staged credential is what the checkpoint witnessed. A person whose own row names another one
     * before they are settled is held with both observations readable and binds neither, on every start, with or without
     * Business; an unchanged person beside them still gets their binding.
     */
    @ParameterizedTest
    @CsvSource("true,corp,subject-current", "true,other,subject-witnessed", "false,corp,subject-current", "true,local,subject-witnessed")
    fun `a person whose live credential differs from the staged one is held and neither credential binds`(
        business: Boolean,
        liveProvider: String,
        liveSubject: String,
    ) {
        val (db, person) = stagedPerson("person_contradiction_${business}_${liveProvider}_$liveSubject", business)
        val control = db.userId("control@example.test")
        db.nameCredential(person, liveProvider, liveSubject)
        val live = db.userRow(person)

        repeat(RESTARTS + 1) { start ->
            db.startDirectorySteps(business)
            withClue("start $start") {
                assertPersonHeld(db, person)
                db.userRow(person) shouldBe live
                db.disposition(control) shouldBe "RECONCILED"
                db.bindings() shouldBe listOf("system:$control:$ISSUER:subject-control:ACTIVE")
            }
        }
    }

    @Test
    fun `unchanged people bind their staged credentials and reach READY`() {
        val (db, person) = stagedPerson("person_unchanged", business = true)
        repeat(RESTARTS) {
            db.startDirectorySteps(business = true) shouldBe null
            db.readiness() shouldBe "READY:-"
            db.bindingsOf(person) shouldBe listOf("system:$person:$ISSUER:subject-witnessed:ACTIVE")
            db.stagedRecord(person) shouldBe "RECONCILED|$person|corp|subject-witnessed"
        }
    }

    /** The held person still names the credential the checkpoint witnessed, so a Business link can not take it either. */
    @Test
    fun `a link that names a held person's staged credential is disputed and neither side binds`() {
        val db = v77("reconcile_person_and_link_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        db.migrateBusiness("1")
        val person = db.legacyUser("ada.staged@example.test", "corp", "subject-witnessed")
        val principal = db.businessHuman()
        val link = db.legacyLink(principal, ISSUER, "subject-witnessed", "ACTIVE")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.nameCredential(person, "corp", "subject-current")

        repeat(RESTARTS) {
            db.startDirectorySteps(business = true)
            assertPersonHeld(db, person)
            db.disposition(link) shouldBe "CONFLICT_DUPLICATE_CREDENTIAL"
            db.bindings() shouldBe emptyList()
        }
        // The person gives the witnessed credential up by an accepted decision: only then is the link's credential free.
        db.runbook.decide {
            acceptPersonCredential(person, "corp", "subject-current")
            release("business_identity_link", link)
        }
        db.startDirectorySteps(business = true) shouldBe null
        db.readiness() shouldBe "READY:-"
        db.bindings().sorted() shouldBe
            listOf("business:$principal:$ISSUER:subject-witnessed:QUARANTINED", "system:$person:$ISSUER:subject-current:ACTIVE").sorted()
    }

    @Test
    fun `a held person binds the current credential only by a decision naming exactly that pair`() {
        val (db, person) = stagedPerson("person_accept", business = true)
        db.nameCredential(person, "corp", "subject-current")
        db.startDirectorySteps(business = true)
        assertPersonHeld(db, person)

        // A plain release is not acceptance while the person names another external credential.
        db.runbook.decide { release("system_user", person) }
        db.startDirectorySteps(business = true)
        assertPersonHeld(db, person)

        // Neither is a decision naming a third subject, or the live subject at another registration.
        listOf("corp" to "subject-third", "other" to "subject-current").forEach { (provider, subject) ->
            db.runbook.decide { acceptPersonCredential(person, provider, subject) }
            db.startDirectorySteps(business = true)
            assertPersonHeld(db, person, decided = "$provider|$subject")
        }

        db.runbook.decide { acceptPersonCredential(person, "corp", "subject-current") }
        repeat(RESTARTS) {
            db.startDirectorySteps(business = true) shouldBe null
            db.readiness() shouldBe "READY:-"
            db.stagedRecord(person) shouldBe "RECONCILED|$person|corp|subject-witnessed"
            db.bindingsOf(person).sorted() shouldBe
                listOf("system:$person:$ISSUER:subject-current:ACTIVE", "system:$person:$ISSUER:subject-witnessed:REVOKED")
        }
        assertTombstone(db, person, "subject-witnessed", identityOwned = true)
        db.replica().use { replica ->
            replica
                .returning(ISSUER, "subject-current")
                .shouldBeInstanceOf<DirectoryReservationOutcome.Owned<Unit>>()
                .receipt.localAccountId shouldBe person
        }
    }

    @Test
    fun `a person put back on the witnessed credential binds it after a plain release`() {
        val (db, person) = stagedPerson("person_put_back", business = false)
        db.nameCredential(person, "corp", "subject-current")
        db.reconcile()
        assertPersonHeld(db, person)

        db.nameCredential(person, "corp", "subject-witnessed")
        db.reconcile()
        withClue("the live row alone releases nothing") { assertPersonHeld(db, person) }
        db.runbook.decide { release("system_user", person) }
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.bindingsOf(person) shouldBe listOf("system:$person:$ISSUER:subject-witnessed:ACTIVE")
    }

    /**
     * #1337 r14 N1: the operator's decision says the person gives the witnessed credential up, and the credential stays reserved
     * all the same: one tombstone in the person's name, the same row on every later start, refused to everybody.
     */
    @Test
    fun `a person reset while the directory is held settles only after a release and leaves a tombstone nobody can claim`() {
        val (db, person) = stagedPerson("person_reset_held", business = true)
        val admin = db.userId("control@example.test")
        db.replica().use { it.resetIdentity(person, admin) shouldBe true }
        db.secondConnection().storedLogin(person) shouldBe "$STAGED_EMAIL|bootstrap|$STAGED_EMAIL"

        repeat(RESTARTS) {
            db.startDirectorySteps(business = true)
            assertPersonHeld(db, person)
            db.bindingsOf(person) shouldBe emptyList()
        }
        db.runbook.decide { release("system_user", person) }
        var tombstone: String? = null
        repeat(RESTARTS + 1) { start ->
            db.startDirectorySteps(business = true) shouldBe null
            withClue("start $start after the release") {
                db.readiness() shouldBe "READY:-"
                db.stagedRecord(person) shouldBe "RECONCILED|$person|corp|subject-witnessed"
                db.settledBinding(person) shouldBe null
                db.bindingsOf(person) shouldBe listOf("system:$person:$ISSUER:subject-witnessed:REVOKED")
                val row = db.bindingRow("subject-witnessed")
                tombstone?.let { row shouldBe it }
                tombstone = row
            }
        }
        assertTombstone(db, person, "subject-witnessed", identityOwned = true)
        db.secondConnection().storedLogin(person) shouldBe "$STAGED_EMAIL|bootstrap|$STAGED_EMAIL"
        assertUnclaimable(db, "corp", ISSUER, "subject-witnessed", formerOwner = STAGED_EMAIL)

        // Putting the old credential back and releasing the row again revives nothing: the tombstone is final.
        db.nameCredential(person, "corp", "subject-witnessed")
        db.runbook.decide { release("system_user", person) }
        db.startDirectorySteps(business = true) shouldBe null
        db.bindingRow("subject-witnessed") shouldBe tombstone
        db.bindingsOf(person) shouldBe listOf("system:$person:$ISSUER:subject-witnessed:REVOKED")
    }

    /** Block B replaces the credential of a person with an address dispute; the one V78 read is still theirs to give up only. */
    @Test
    fun `a replaced staged credential leaves the one the upgrade read as a tombstone`() {
        val db = v77("reconcile_block_b_witness_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        val person = db.legacyUser("no-at-sign", "corp", "subject-witnessed")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.reconcile()
        db.disposition(person) shouldBe "CONFLICT_UNREPRESENTABLE_EMAIL"
        db.bindings() shouldBe emptyList()

        db.runbook.decide {
            address(person, STAGED_EMAIL)
            stagedCredential(person, "corp", "subject-proved")
            release("system_user", person)
        }
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "READY:-"
            db.stagedRecord(person) shouldBe "RECONCILED|$person|corp|subject-proved"
            db.bindingsOf(person).sorted() shouldBe
                listOf("system:$person:$ISSUER:subject-proved:ACTIVE", "system:$person:$ISSUER:subject-witnessed:REVOKED")
        }
        assertTombstone(db, person, "subject-witnessed", identityOwned = true)
        assertUnclaimable(db, "corp", ISSUER, "subject-witnessed", formerOwner = null)
    }

    /** Block C: Business V3 stops on a key somebody else holds, so the person's tombstone must not come before the link's binding. */
    @Test
    fun `a credential awarded to the Business link gets no tombstone before V3 and none after it`() {
        val db = v77("reconcile_block_c_witness_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        db.migrateBusiness("1")
        val person = db.legacyUser(STAGED_EMAIL, "corp", "subject-witnessed")
        val principal = db.businessHuman()
        val link = db.legacyLink(principal, ISSUER, "subject-witnessed", "ACTIVE")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.migrateBusiness("2")
        db.reconcile()
        listOf(person, link).map(db::disposition) shouldBe List(2) { "CONFLICT_DUPLICATE_CREDENTIAL" }

        db.runbook.decide {
            awardToBusiness(person)
            release("system_user", person)
            release("business_identity_link", link)
        }
        repeat(RESTARTS) {
            db.reconcile()
            db.disposition(person) shouldBe "RECONCILED"
            db.bindings() shouldBe emptyList()
        }
        repeat(RESTARTS) {
            db.startDirectorySteps(business = true) shouldBe null
            db.readiness() shouldBe "READY:-"
            db.bindings() shouldBe listOf("business:$principal:$ISSUER:subject-witnessed:QUARANTINED")
        }
    }

    /** Two people name one credential: the one who gives it up is settled first and must not take it from the undecided other. */
    @Test
    fun `a tombstone waits while another person who names the credential is undecided`() {
        val db = v77("reconcile_tombstone_waits_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        val gives = db.legacyUser(STAGED_EMAIL, "corp", "subject-shared")
        val keeps = db.legacyUser("keeps@example.test", "corp-oauth", "subject-shared")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.oauthAlias("corp-oauth", ISSUER)
        db.reconcile()
        listOf(gives, keeps).map(db::disposition) shouldBe List(2) { "CONFLICT_DUPLICATE_CREDENTIAL" }

        db.nameCredential(gives, "bootstrap", STAGED_EMAIL)
        db.runbook.decide { release("system_user", gives) }
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
            db.disposition(gives) shouldBe "RECONCILED"
            db.bindings() shouldBe emptyList()
        }
        db.runbook.decide { release("system_user", keeps) }
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "READY:-"
            db.bindings() shouldBe listOf("system:$keeps:$ISSUER:subject-shared:ACTIVE")
        }
    }

    /** Only the tombstone of a credential the owner's own staged link witnessed needs no link; every other orphan still holds. */
    @ParameterizedTest
    @CsvSource("subject-unknown,QUARANTINED,false", "subject-unknown,REVOKED,false", "subject-witnessed,REVOKED,true")
    fun `a Business binding without a link that its owner's staged row did not witness holds`(
        subject: String,
        state: String,
        replacesTombstone: Boolean,
    ) {
        val (db, link) = restoredLink("orphan_${subject.replace('-', '_')}_$state".lowercase())
        db.reconcile()
        db.runbook.decide { acceptLinkCredential(link, ISSUER, "subject-current") }
        db.startDirectorySteps(business = true) shouldBe null
        db.readiness() shouldBe "READY:-"
        if (replacesTombstone) {
            db.jdbc.update("DELETE FROM public.auth_identity_bindings WHERE subject = ? AND state = 'REVOKED'", subject) shouldBe 1
        }
        db.jdbc.update(
            "INSERT INTO public.auth_identity_bindings (id, side, local_account_id, provider_id, provider_revision, namespace_kind, " +
                "namespace_value, subject, state, ever_active, revoked_at) VALUES (gen_random_uuid(), 'business', gen_random_uuid(), " +
                "?, 1, 'oidc_issuer', ?, ?, ?, FALSE, CASE WHEN ? = 'REVOKED' THEN NOW() END)",
            db.provider("corp"),
            ISSUER,
            subject,
            state,
            state,
        ) shouldBe 1
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "HELD:business_bindings_unmatched"
        }
    }

    /**
     * A person whose provider is not registered any more has no key to reserve and is not held for it. The claim refuses the
     * credential as soon as the registration, or a reviewed alias of its namespace, is there; the next start writes the row.
     */
    @Test
    fun `a given-up credential of an unknown provider is refused at the claim and becomes a tombstone at the next start`() {
        val db = v77("reconcile_unresolved_person_1337")
        val person = db.legacyUser(STAGED_EMAIL, "corp", "subject-witnessed")
        val admin = db.legacyUser("admin@example.test", "local", "admin@example.test")
        db.migratePublic("78")
        db.reconcile()
        db.disposition(person) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
        db.replica().use { it.resetIdentity(person, admin) shouldBe true }
        db.runbook.decide { release("system_user", person) }
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "READY:-"
            db.bindings() shouldBe emptyList()
        }

        db.oidcProvider("corp", ISSUER)
        db.oauthAlias("corp-oauth", ISSUER)
        // r16 W1/W2: operator block H records the legacy registration against the verified provider.
        db.runbook.decide { recordLegacyRegistration("corp", db.provider("corp")) }
        listOf("corp", "corp-oauth").forEach { registration ->
            withClue(registration) { assertUnclaimable(db, registration, ISSUER, "subject-witnessed", formerOwner = STAGED_EMAIL) }
        }
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "READY:-"
            db.bindingsOf(person) shouldBe listOf("system:$person:$ISSUER:subject-witnessed:REVOKED")
        }
        assertTombstone(db, person, "subject-witnessed", identityOwned = true)
    }

    /**
     * #1337 r15 U1 / r16 H6 (C2R-1): while a person's witnessed registration has no legacy registration record row, the
     * witness is unknown and reserves its subject under every namespace (renamed OIDC provider, unrelated issuer,
     * independent OAuth2 `oauth2_provider`) for both System and Business across repeated starts.
     */
    @Test
    fun `an unresolved witness reserves its subject across renamed, unrelated and oauth2_provider namespaces`() {
        val (db, _) = unresolvedPerson("unresolved_renamed_1337")
        db.oidcProvider("corp-renamed", ISSUER)
        db.oidcProvider("other", OTHER_ISSUER)
        val solo = db.oauthProvider("solo-oauth")
        assertUnresolvedReady(db, expectedCount = 1L, registrations = mapOf("corp" to 1L))

        val targets =
            listOf(
                ClaimTarget("corp-renamed", ISSUER),
                ClaimTarget("other", OTHER_ISSUER),
                ClaimTarget("solo-oauth", solo.toString(), NamespaceKind.OAUTH2_PROVIDER),
            )
        repeat(RESTARTS) { round ->
            db.reconcile()
            assertUnresolvedReady(db, expectedCount = 1L, registrations = mapOf("corp" to 1L))
            targets.forEach { target ->
                withClue("round=$round registration=${target.registration}") {
                    assertUnclaimable(db, target, "subject-witnessed", STAGED_EMAIL, "r$round")
                }
            }
            db.bindings().filter { it.contains(":subject-witnessed:") } shouldBe emptyList()
        }
    }

    /**
     * #1337 r16 H7 (C2R-1): registering an unrelated verified issuer under the former registration ID itself does not add a
     * legacy registration record row, leaves the witness unknown, writes no tombstone under the newcomer's namespace across
     * restarts, keeps the witnessed subject refused everywhere, and lets other subjects through the newcomer sign in.
     */
    @Test
    fun `H7 - registering an unrelated verified issuer under the legacy registration ID does not resolve the witness`() {
        val (db, _) = unresolvedPerson("h7_reused_id_1337")
        db.oidcProvider("corp", OTHER_ISSUER)
        db.oidcProvider("corp-real", ISSUER)
        val solo = db.oauthProvider("solo-oauth")

        val targets =
            listOf(
                ClaimTarget("corp", OTHER_ISSUER),
                ClaimTarget("corp-real", ISSUER),
                ClaimTarget("solo-oauth", solo.toString(), NamespaceKind.OAUTH2_PROVIDER),
            )
        repeat(RESTARTS) { round ->
            db.reconcile()
            db.legacyRegistrations() shouldBe emptyList()
            assertUnresolvedReady(db, expectedCount = 1L, registrations = mapOf("corp" to 1L))
            db.bindings().filter { it.contains(":subject-witnessed:") } shouldBe emptyList()
            targets.forEach { target ->
                withClue("round=$round registration=${target.registration}") {
                    assertUnclaimable(db, target, "subject-witnessed", STAGED_EMAIL, "h7r$round")
                }
            }
            db.bindings().filter { it.contains(":subject-witnessed:") } shouldBe emptyList()
        }
    }

    /**
     * #1337 r16 H9: from H7's state (unrelated issuer registered under `corp`, real issuer under `corp-real`), operator
     * block H records `corp` against `corp-real`'s provider UUID with one audit row; the next start writes the tombstone
     * under the real issuer, drops `unresolved_witnesses` to 0, keeps the real issuer refused and frees other namespaces.
     */
    @Test
    fun `H9 - operator block H records the legacy registration, writes its tombstone and frees other namespaces`() {
        val (db, person) = unresolvedPerson("h9_block_h_1337")
        val unrelated = db.oidcProvider("corp", OTHER_ISSUER)
        val real = db.oidcProvider("corp-real", ISSUER)
        db.oauthAlias("corp-alias", ISSUER)
        val solo = db.oauthProvider("solo-oauth")
        db.reconcile()
        assertUnresolvedReady(db, expectedCount = 1L, registrations = mapOf("corp" to 1L))

        db.runbook.decide { recordLegacyRegistration("corp", real) }
        db.legacyRegistrations() shouldBe listOf("corp|$real|1|oidc_issuer|$ISSUER|operator|true")
        val audit =
            db.jdbc.queryForMap(
                "SELECT a.action, a.actor_side, a.outcome, a.reason_code, a.details_json::text AS details " +
                    "FROM public.auth_directory_audit a JOIN public.auth_directory_legacy_registrations lr " +
                    "ON lr.decision_audit_id = a.id WHERE lr.registration_id = 'corp'",
            )
        audit["action"] shouldBe "directory.repair"
        audit["actor_side"] shouldBe "migration"
        audit["outcome"] shouldBe "RELEASED"
        val details = audit["details"].toString()
        details shouldContain "\"registration_id\": \"corp\""
        details shouldContain "\"provider_id\": \"$real\""
        details shouldContain "\"provider_revision\": 1"
        details shouldContain "\"evidence\": \"synthetic evidence\""
        details.contains("subject-witnessed") shouldBe false
        details.contains(STAGED_EMAIL) shouldBe false

        listOf("corp-real", "corp-alias").forEach { registration ->
            withClue(registration) { assertUnclaimable(db, ClaimTarget(registration, ISSUER), "subject-witnessed", STAGED_EMAIL, "pre") }
        }
        repeat(RESTARTS) {
            db.reconcile()
            assertUnresolvedReady(db, expectedCount = 0L, registrations = emptyMap())
            db.bindingsOf(person) shouldBe listOf("system:$person:$ISSUER:subject-witnessed:REVOKED")
        }
        assertTombstone(db, person, "subject-witnessed", identityOwned = true)

        db.replica().use { replica ->
            val otherUser =
                replica.federatedClaim("free.other@example.test", unrelated, OTHER_ISSUER, "subject-witnessed", "corp").user
            db.bindingsOf(otherUser.id) shouldBe listOf("system:${otherUser.id}:$OTHER_ISSUER:subject-witnessed:ACTIVE")
            val soloUser =
                replica
                    .federatedClaim(
                        "free.solo@example.test",
                        solo,
                        solo.toString(),
                        "subject-witnessed",
                        "solo-oauth",
                        NamespaceKind.OAUTH2_PROVIDER,
                    ).user
            db.bindingsOf(soloUser.id) shouldBe listOf("system:${soloUser.id}:$solo:subject-witnessed:ACTIVE")
        }
    }

    /**
     * #1337 r16 H10: block H returns 0 and writes nothing for unknown, unverified or already-recorded inputs. Since r17 X3 rule 3
     * a reserved name is recorded only here, so `local` and `bootstrap` are no longer refused (SharedLoginDirectoryReservedName).
     */
    @Test
    fun `H10 - block H returns 0 and writes nothing when refused`() {
        val db = v77("reconcile_h10_block_h_refused_1337")
        db.oidcProviderBeforeV78("cutover-reg", ISSUER)
        db.migratePublic("78")
        db.oidcNamespace("cutover-reg", ISSUER)
        db.reconcile()

        val disputed = db.oidcProvider("disp-reg", OTHER_ISSUER, state = "DISPUTED")
        val noNs = UUID.randomUUID()
        db.jdbc.update(
            "INSERT INTO public.auth_providers (id, registration_id, protocol, system_enabled, display_name, issuer_uri, " +
                "discovery_uri, jwks_uri, callback_uri, client_id, credential_ref, owner_id) VALUES (?, 'no-ns', 'oidc', TRUE, " +
                "'NoNs', 'https://nons.example', 'https://nons.example/.well-known/openid-configuration', 'https://nons.example/jwks', " +
                "'http://localhost/callback', 'client', 'ref', 'system')",
            noNs,
        )
        val verified = db.oidcProvider("op-target", "https://op.example")
        db.runbook.decide { recordLegacyRegistration("op-reg", verified) }
        val beforeRegs = db.legacyRegistrations()
        val beforeAudits = db.jdbc.queryForObject("SELECT COUNT(*) FROM public.auth_directory_audit", Long::class.java)

        db.runbook.decide {
            tryRecordLegacyRegistration("missing-prov", UUID.randomUUID()) shouldBe 0
            tryRecordLegacyRegistration("disp-target", disputed) shouldBe 0
            tryRecordLegacyRegistration("no-ns-target", noNs) shouldBe 0
            tryRecordLegacyRegistration("cutover-reg", verified) shouldBe 0
            tryRecordLegacyRegistration("op-reg", verified) shouldBe 0
        }
        db.legacyRegistrations() shouldBe beforeRegs
        db.jdbc.queryForObject("SELECT COUNT(*) FROM public.auth_directory_audit", Long::class.java) shouldBe beforeAudits
    }

    /** #1337 r15 U1 / r16 H8: a registration unverified at cutover stays unrecorded and unknown even if verified later. */
    @Test
    fun `a witness whose registration exists without a verified namespace stays unresolved`() {
        val (db, _) = unresolvedPerson("unresolved_never_verified_1337")
        val corp = db.oidcProvider("corp", ISSUER, state = "DISPUTED")
        db.oauthAlias("corp-alias", ISSUER)
        db.oidcProvider("other", OTHER_ISSUER)
        val solo = db.oauthProvider("solo-oauth")
        repeat(RESTARTS) {
            db.reconcile()
            assertUnresolvedReady(db, expectedCount = 1L, registrations = mapOf("corp" to 1L))
        }
        // Verifying corp's namespace after cutover still adds no record row and keeps the witness unknown (r16 H8).
        db.jdbc.update("UPDATE public.auth_provider_namespaces SET state = 'VERIFIED' WHERE provider_id = ?", corp) shouldBe 1
        repeat(RESTARTS) {
            db.reconcile()
            db.legacyRegistrations() shouldBe emptyList()
            assertUnresolvedReady(db, expectedCount = 1L, registrations = mapOf("corp" to 1L))
        }
        listOf(
            ClaimTarget("corp", ISSUER),
            ClaimTarget("corp-alias", ISSUER),
            ClaimTarget("other", OTHER_ISSUER),
            ClaimTarget("solo-oauth", solo.toString(), NamespaceKind.OAUTH2_PROVIDER),
        ).forEach { target ->
            withClue(target.registration) { assertUnclaimable(db, target, "subject-witnessed", STAGED_EMAIL) }
        }
        db.bindings().filter { it.contains(":subject-witnessed:") } shouldBe emptyList()
    }

    /** #1337 r15 U1 / r16 H12: recording an unknown witness source_removed frees it only when no other witness remains. */
    @Test
    fun `recording an unresolved witness source_removed frees the subject and zeroes the audit count`() {
        val db = v77("reconcile_unresolved_removed_1337")
        val first = db.legacyUser(STAGED_EMAIL, "corp-a", "subject-witnessed")
        val second = db.legacyUser("second@example.test", "corp-b", "subject-witnessed")
        val admin = db.legacyUser("admin@example.test", "local", "admin@example.test")
        db.migratePublic("78")
        db.reconcile()
        db.replica().use {
            it.resetIdentity(first, admin) shouldBe true
            it.resetIdentity(second, admin) shouldBe true
        }
        db.runbook.decide {
            release("system_user", first)
            release("system_user", second)
        }
        db.reconcile()
        db.oidcProvider("corp-renamed", ISSUER)
        assertUnresolvedReady(db, expectedCount = 2L, registrations = mapOf("corp-a" to 1L, "corp-b" to 1L))
        assertUnclaimable(db, ClaimTarget("corp-renamed", ISSUER), "subject-witnessed", STAGED_EMAIL, "two")

        removePerson(db, first)
        repeat(RESTARTS) {
            db.reconcile()
            assertUnresolvedReady(db, expectedCount = 1L, registrations = mapOf("corp-b" to 1L))
        }
        assertUnclaimable(db, ClaimTarget("corp-renamed", ISSUER), "subject-witnessed", "second@example.test", "one")

        removePerson(db, second)
        repeat(RESTARTS) {
            db.reconcile()
            assertUnresolvedReady(db, expectedCount = 0L, registrations = emptyMap())
        }
        db.replica().use { replica ->
            val claimed =
                replica.federatedClaim("freed@example.test", db.provider("corp-renamed"), ISSUER, "subject-witnessed", "corp-renamed").user
            db.bindingsOf(claimed.id) shouldBe listOf("system:${claimed.id}:$ISSUER:subject-witnessed:ACTIVE")
        }
    }

    /**
     * #1337 r15 U1 / r16 H16 & H20: a row binding its own witnessed pair on a recorded registration is not blocked by
     * another person's unknown witness; existing bindings keep signing in and join exact retries; `local`/`bootstrap` reserve
     * nothing.
     */
    @Test
    fun `an unresolved witness spares existing bindings, exact retries, and local or bootstrap witnesses`() {
        val db = v77("reconcile_unresolved_controls_1337")
        db.oidcProviderBeforeV78("other", OTHER_ISSUER)
        val unresolved = db.legacyUser(STAGED_EMAIL, "corp", "subject-witnessed")
        val holder = db.legacyUser("holder@example.test", "other", "subject-witnessed")
        val admin = db.legacyUser("admin@example.test", "local", "admin@example.test")
        db.legacyUser("boot@example.test", "bootstrap", "boot@example.test")
        db.migratePublic("78")
        db.oidcNamespace("other", OTHER_ISSUER)
        db.reconcile()
        // H16: P2 binds its own witnessed pair on pass 1 while P1 is held unmapped.
        db.disposition(unresolved) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
        db.disposition(holder) shouldBe "RECONCILED"
        db.bindingsOf(holder) shouldBe listOf("system:$holder:$OTHER_ISSUER:subject-witnessed:ACTIVE")
        db.replica().use { it.resetIdentity(unresolved, admin) shouldBe true }
        db.runbook.decide { release("system_user", unresolved) }
        db.reconcile()
        assertUnresolvedReady(db, expectedCount = 1L, registrations = mapOf("corp" to 1L))

        val renamed = db.oidcProvider("corp-renamed", ISSUER)
        db.replica().use { replica ->
            // Existing holder with the same subject under another namespace keeps signing in and joins an exact retry.
            replica.returningThrough(db.provider("other"), 1L, OTHER_ISSUER, "subject-witnessed").user.id shouldBe holder
            replica.federatedClaim("holder@example.test", db.provider("other"), OTHER_ISSUER, "subject-witnessed", "other").user.id shouldBe
                holder
            // Unrelated subject through corp-renamed is accepted, and an exact retry joins its own binding.
            val first = replica.federatedClaim("fresh@example.test", renamed, ISSUER, "subject-fresh", "corp-renamed").user
            val retried = replica.federatedClaim("fresh@example.test", renamed, ISSUER, "subject-fresh", "corp-renamed").user
            retried.id shouldBe first.id
            // Local and bootstrap witnesses reserve nothing: claims whose subjects equal their addresses are accepted.
            val localMatch = replica.federatedClaim("claim.local@example.test", renamed, ISSUER, "admin@example.test", "corp-renamed").user
            db.bindingsOf(localMatch.id) shouldBe listOf("system:${localMatch.id}:$ISSUER:admin@example.test:ACTIVE")
            val bootMatch = replica.federatedClaim("claim.boot@example.test", renamed, ISSUER, "boot@example.test", "corp-renamed").user
            db.bindingsOf(bootMatch.id) shouldBe listOf("system:${bootMatch.id}:$ISSUER:boot@example.test:ACTIVE")
        }
    }

    /** The witness of a link names its issuer itself, so a claim under that issuer is refused and other issuers are spared. */
    @Test
    fun `a given-up link credential of an unknown issuer is refused at the claim and becomes a tombstone at the next start`() {
        val db = v77("reconcile_unresolved_link_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        db.migrateBusiness("1")
        val principal = db.businessHuman()
        val link = db.legacyLink(principal, OTHER_ISSUER, "subject-witnessed", "ACTIVE")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.jdbc.update(
            "UPDATE business_auth.identity_links SET issuer = ?, subject = 'subject-current' WHERE id = ?",
            ISSUER,
            link,
        ) shouldBe 1
        db.startDirectorySteps(business = true)
        db.disposition(link) shouldBe "CONFLICT_AMBIGUOUS_OWNER"
        db.runbook.decide { acceptLinkCredential(link, ISSUER, "subject-current") }
        db.startDirectorySteps(business = true) shouldBe null
        db.readiness() shouldBe "READY:-"
        val current = "business:$principal:$ISSUER:subject-current:QUARANTINED"
        db.bindings() shouldBe listOf(current)

        // H20: a Business link's witness refuses under its own issuer only; a third issuer is allowed.
        val third = db.oidcProvider("third", "https://third.example")
        db.replica().use { replica ->
            val thirdUser =
                replica.federatedClaim("third@example.test", third, "https://third.example", "subject-witnessed", "third").user
            db.bindingsOf(thirdUser.id) shouldBe listOf("system:${thirdUser.id}:https://third.example:subject-witnessed:ACTIVE")
        }

        db.oidcProvider("other", OTHER_ISSUER)
        assertUnclaimable(db, "other", OTHER_ISSUER, "subject-witnessed", formerOwner = null)
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "READY:-"
            db.bindings().filter { it.startsWith("business:") }.sorted() shouldBe
                listOf(current, "business:$principal:$OTHER_ISSUER:subject-witnessed:REVOKED").sorted()
        }
        assertTombstone(db, principal, "subject-witnessed", identityOwned = false)
    }

    /** #1337 r16 H1: fresh installation records first start's verified providers or nothing, reaches READY and accepts claims. */
    @Test
    fun `H1 - fresh installation with no legacy person reaches READY and accepts a first claim`() {
        val empty = v77("reconcile_h1_empty_1337")
        empty.migratePublic("78")
        empty.reconcile()
        empty.readiness() shouldBe "READY:-"
        empty.legacyRegistrations() shouldBe emptyList()
        val late = empty.oidcProvider("late", ISSUER)
        empty.reconcile()
        empty.legacyRegistrations() shouldBe emptyList()
        empty.replica().use { replica ->
            val claimed = replica.federatedClaim("first@example.test", late, ISSUER, "sub-1", "late").user
            empty.bindingsOf(claimed.id) shouldBe listOf("system:${claimed.id}:$ISSUER:sub-1:ACTIVE")
        }

        val withProvider = v77("reconcile_h1_provider_1337")
        withProvider.oidcProviderBeforeV78("corp", ISSUER)
        withProvider.migratePublic("78")
        withProvider.oidcNamespace("corp", ISSUER)
        withProvider.reconcile()
        withProvider.readiness() shouldBe "READY:-"
        val corp = withProvider.provider("corp")
        withProvider.legacyRegistrations() shouldBe listOf("corp|$corp|1|oidc_issuer|$ISSUER|cutover|false")
        withProvider.replica().use { replica ->
            val claimed = replica.federatedClaim("first@example.test", corp, ISSUER, "sub-1", "corp").user
            withProvider.bindingsOf(claimed.id) shouldBe listOf("system:${claimed.id}:$ISSUER:sub-1:ACTIVE")
        }
    }

    /** #1337 r16 H2 & H3: cutover records verified provider once; later passes add nothing; revoking provider frees nothing. */
    @Test
    fun `H2 and H3 - cutover records verified provider once, later passes add no row and revoking keeps the binding`() {
        val db = v77("reconcile_h2_h3_cutover_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        val person = db.legacyUser(STAGED_EMAIL, "corp", "subject-1")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.reconcile()

        val corp = db.provider("corp")
        val expectedRecord = listOf("corp|$corp|1|oidc_issuer|$ISSUER|cutover|false")
        db.readiness() shouldBe "READY:-"
        db.legacyRegistrations() shouldBe expectedRecord
        db.bindingsOf(person) shouldBe listOf("system:$person:$ISSUER:subject-1:ACTIVE")

        // H2: a second pass after creating another verified provider adds no record row.
        db.oidcProvider("later", OTHER_ISSUER)
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "READY:-"
            db.legacyRegistrations() shouldBe expectedRecord
        }

        // H3: revoking the recorded provider keeps the record row, binding and reservation.
        db.jdbc.update(
            "UPDATE public.auth_providers SET state = 'REVOKED', system_enabled = FALSE, revoked_at = NOW() WHERE id = ?",
            corp,
        ) shouldBe 1
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "READY:-"
            db.legacyRegistrations() shouldBe expectedRecord
            db.bindingsOf(person) shouldBe listOf("system:$person:$ISSUER:subject-1:ACTIVE")
        }
        db.oauthAlias("corp-alias", ISSUER)
        assertUnclaimable(db, "corp-alias", ISSUER, "subject-1", formerOwner = null)
    }

    /** #1337 r16 H4: if a recorded provider's issuer is edited while P is still STAGED, P binds under the recorded namespace. */
    @Test
    fun `H4 - editing a recorded provider issuer before binding still binds the legacy person under the recorded namespace`() {
        val db = v77("reconcile_h4_edited_issuer_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        val person = db.legacyUser(STAGED_EMAIL, "corp", "subject-1")
        val bystander = db.legacyUser("bystander@example.test", "local", "bystander@example.test")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        // Remove the bystander's staged row so pass 1 records corp at ISSUER (rev 1) while leaving person STAGED.
        db.jdbc.update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", bystander) shouldBe 1
        db.reconcile()
        db.readiness() shouldBe "HELD:legacy_inventory_missing"
        db.disposition(person) shouldBe "STAGED"
        db.bindings() shouldBe emptyList()

        // Edit corp's issuer to OTHER_ISSUER at revision 2 before restoring bystander and completing reconciliation.
        db.editOidcIssuer("corp", OTHER_ISSUER)
        db.runbook.decide {
            restorePerson(bystander, "bystander@example.test", "local", "bystander@example.test")
            release("system_user", bystander)
        }
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "READY:-"
            db.bindingsOf(person) shouldBe listOf("system:$person:$ISSUER:subject-1:ACTIVE")
        }
    }

    /** #1337 r16 H13 (C2T-1, System binder): unknown witness holds an unbound person's accepted pair until resolved or removed. */
    @Test
    fun `H13 - unknown witness holds an unbound person accepted pair in step 2 until block H or source_removed`() {
        val db = v77("reconcile_h13_system_binder_1337")
        db.oidcProviderBeforeV78("r3", OTHER_ISSUER)
        val p1 = db.legacyUser(STAGED_EMAIL, "corp", "subject-witnessed")
        val p2 = db.legacyUser("second@example.test", "r3", "subject-old")
        val admin = db.legacyUser("admin@example.test", "local", "admin@example.test")
        db.migratePublic("78")
        db.oidcNamespace("r3", OTHER_ISSUER)
        // Hold p2 initially by changing its live subject before pass 1, then release p1 as unknown witness.
        db.nameCredential(p2, "r3", "subject-witnessed")
        db.reconcile()
        db.disposition(p1) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
        db.disposition(p2) shouldBe "CONFLICT_AMBIGUOUS_OWNER"
        db.replica().use { it.resetIdentity(p1, admin) shouldBe true }
        db.runbook.decide {
            release("system_user", p1)
            acceptPersonCredential(p2, "r3", "subject-witnessed")
        }
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
            db.disposition(p2) shouldBe "CONFLICT_DUPLICATE_CREDENTIAL"
            db.conflictDetail(p2) shouldBe UNKNOWN_WITNESS_DETAIL
            db.bindings().filter { it.contains(":subject-witnessed:") } shouldBe emptyList()
        }

        // Branch A: block H resolves P1's corp to another namespace (ISSUER); P2 released again is bound under OTHER_ISSUER.
        val resolvedCopy = db.copyTo("reconcile_h13_resolved_1337")
        try {
            val corpReal = resolvedCopy.oidcProvider("corp-real", ISSUER)
            resolvedCopy.runbook.decide {
                recordLegacyRegistration("corp", corpReal)
                release("system_user", p2)
            }
            resolvedCopy.reconcile()
            resolvedCopy.disposition(p2) shouldBe "CONFLICT_AMBIGUOUS_OWNER"
            resolvedCopy.runbook.decide { acceptPersonCredential(p2, "r3", "subject-witnessed") }
            resolvedCopy.reconcile()
            resolvedCopy.readiness() shouldBe "READY:-"
            resolvedCopy.bindingsOf(p1) shouldBe listOf("system:$p1:$ISSUER:subject-witnessed:REVOKED")
            resolvedCopy.bindingsOf(p2).sorted() shouldBe
                listOf("system:$p2:$OTHER_ISSUER:subject-old:REVOKED", "system:$p2:$OTHER_ISSUER:subject-witnessed:ACTIVE").sorted()
        } finally {
            resolvedCopy.drop()
        }

        // Branch B: P1 is settled source_removed; P2 released again is bound under OTHER_ISSUER.
        removePerson(db, p1)
        db.runbook.decide { release("system_user", p2) }
        db.reconcile()
        db.disposition(p2) shouldBe "CONFLICT_AMBIGUOUS_OWNER"
        db.runbook.decide { acceptPersonCredential(p2, "r3", "subject-witnessed") }
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.bindingsOf(p2).sorted() shouldBe
            listOf("system:$p2:$OTHER_ISSUER:subject-old:REVOKED", "system:$p2:$OTHER_ISSUER:subject-witnessed:ACTIVE").sorted()
    }

    /** #1337 r16 H14 (C2T-1, same person): the former owner's own accepted pair on another registration is held too. */
    @Test
    fun `H14 - unknown witness holds the former owner accepted pair on another registration`() {
        val db = v77("reconcile_h14_former_owner_1337")
        db.oidcProviderBeforeV78("r3", OTHER_ISSUER)
        val p1 = db.legacyUser(STAGED_EMAIL, "corp", "subject-witnessed")
        val admin = db.legacyUser("admin@example.test", "local", "admin@example.test")
        db.migratePublic("78")
        db.oidcNamespace("r3", OTHER_ISSUER)
        db.reconcile()
        db.replica().use { it.resetIdentity(p1, admin) shouldBe true }
        db.runbook.decide { release("system_user", p1) }
        db.reconcile()
        assertUnresolvedReady(db, expectedCount = 1L, registrations = mapOf("corp" to 1L))

        db.nameCredential(p1, "r3", "subject-witnessed")
        db.runbook.decide { release("system_user", p1) }
        db.reconcile()
        db.disposition(p1) shouldBe "CONFLICT_AMBIGUOUS_OWNER"
        db.runbook.decide { acceptPersonCredential(p1, "r3", "subject-witnessed") }
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
            db.disposition(p1) shouldBe "CONFLICT_DUPLICATE_CREDENTIAL"
            db.conflictDetail(p1) shouldBe UNKNOWN_WITNESS_DETAIL
            db.bindings() shouldBe emptyList()
        }
    }

    /** #1337 r16 H15 (C2T-1, Business V3): step 2 marks the link and V3 itself still refuses even without the step 2 mark. */
    @Test
    fun `H15 - unknown witness holds a Business link accepted pair in step 2 and in Business V3 itself`() {
        val db = v77("reconcile_h15_business_v3_1337")
        db.oidcProviderBeforeV78("r3", OTHER_ISSUER)
        db.migrateBusiness("1")
        val p1 = db.legacyUser(STAGED_EMAIL, "corp", "subject-witnessed")
        val admin = db.legacyUser("admin@example.test", "local", "admin@example.test")
        val link = db.legacyLink(db.businessHuman(), OTHER_ISSUER, "subject-old", "ACTIVE")
        db.migratePublic("78")
        db.oidcNamespace("r3", OTHER_ISSUER)
        db.jdbc.update("UPDATE business_auth.identity_links SET subject = 'subject-witnessed' WHERE id = ?", link) shouldBe 1
        db.startDirectorySteps(business = true).orEmpty() shouldContain "business_auth V3 backfill stopped"
        db.disposition(p1) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
        db.disposition(link) shouldBe "CONFLICT_AMBIGUOUS_OWNER"

        db.replica().use { it.resetIdentity(p1, admin) shouldBe true }
        db.runbook.decide {
            release("system_user", p1)
            acceptLinkCredential(link, OTHER_ISSUER, "subject-witnessed")
        }
        val stopped = db.startDirectorySteps(business = true).orEmpty()
        stopped shouldContain "business_auth V3 backfill stopped"
        stopped shouldContain "1 disputed row(s)"
        db.disposition(link) shouldBe "CONFLICT_DUPLICATE_CREDENTIAL"
        db.conflictDetail(link) shouldBe UNKNOWN_WITNESS_DETAIL
        db.bindings() shouldBe emptyList()

        // V3's own test: clear the step 2 mark back to STAGED by a plant and run V3 directly; V3 must still refuse.
        db.jdbc.update(
            "UPDATE public.auth_directory_inventory SET disposition = 'STAGED', conflict_detail = NULL WHERE source_id = ?",
            link,
        ) shouldBe 1
        val v3Failure = shouldThrow<Exception> { db.migrateBusiness("3") }
        val message = generateSequence<Throwable>(v3Failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() }
        message shouldContain "business_auth V3 backfill stopped"
        message shouldContain "1 disputed row(s)"
        db.bindings() shouldBe emptyList()
    }

    /** #1337 r16 H17: losing legacy registration rows after READY treats every legacy ID as unknown and binds nothing. */
    @Test
    fun `H17 - losing the legacy registration record after READY treats every legacy ID as unknown`() {
        val db = v77("reconcile_h17_record_lost_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        val person = db.legacyUser(STAGED_EMAIL, "corp", "subject-witnessed")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.oidcProvider("other", OTHER_ISSUER)

        // Delete the legacy registration record rows (simulating a partial restore that lost the table).
        db.jdbc.update("DELETE FROM public.auth_directory_legacy_registrations") shouldBe 1
        db.reconcile()
        db.legacyRegistrations() shouldBe emptyList()
        assertUnresolvedReady(db, expectedCount = 1L, registrations = mapOf("corp" to 1L))
        // Witnessed subject is now unknown: refused under every namespace.
        assertUnclaimable(db, ClaimTarget("other", OTHER_ISSUER), "subject-witnessed", formerOwner = null)

        // A released row is held unmapped rather than bound through the live registry.
        db.runbook.decide { release("system_user", person) }
        db.reconcile()
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.disposition(person) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
        db.conflictDetail(person) shouldBe "registration not in legacy registration record"
    }

    /** #1337 r16 H18: a staged row restored via block E resolves through the record, never a later provider under its ID. */
    @Test
    fun `H18 - a restored staged row resolves through the record and never a newcomer registered under its ID`() {
        val db = v77("reconcile_h18_restored_row_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        val recorded = db.legacyUser("recorded@example.test", "corp", "subject-recorded")
        val absent = db.legacyUser("absent@example.test", "gone", "subject-absent")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.reconcile()
        db.bindingsOf(recorded) shouldBe listOf("system:$recorded:$ISSUER:subject-recorded:ACTIVE")
        db.disposition(absent) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"

        // Edit corp's issuer and register an unrelated verified provider under `gone`.
        db.editOidcIssuer("corp", "https://edited.example")
        db.oidcProvider("gone", OTHER_ISSUER)
        db.jdbc.update("DELETE FROM public.auth_directory_inventory WHERE source_id IN (?, ?)", recorded, absent) shouldBe 2
        db.runbook.decide {
            restorePerson(recorded, "recorded@example.test", "corp", "subject-recorded")
            release("system_user", recorded)
            restorePerson(absent, "absent@example.test", "gone", "subject-absent")
            release("system_user", absent)
        }
        db.reconcile()
        db.disposition(recorded) shouldBe "RECONCILED"
        db.bindingsOf(recorded) shouldBe listOf("system:$recorded:$ISSUER:subject-recorded:ACTIVE")
        db.disposition(absent) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
        db.conflictDetail(absent) shouldBe "registration not in legacy registration record"
        db.bindingsOf(absent) shouldBe emptyList()
    }

    /** #1337 r16 H19: a complete restore after READY preserves the record rows, adds no new row, and keeps bindings/counts. */
    @Test
    fun `H19 - a complete restore after READY preserves the legacy registration record, bindings and counts`() {
        val db = v77("reconcile_h19_complete_restore_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        val bound = db.legacyUser("bound@example.test", "corp", "subject-bound")
        val unknown = db.legacyUser(STAGED_EMAIL, "gone", "subject-unknown")
        val admin = db.legacyUser("admin@example.test", "local", "admin@example.test")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.reconcile()
        db.replica().use { it.resetIdentity(unknown, admin) shouldBe true }
        db.runbook.decide { release("system_user", unknown) }
        db.reconcile()
        assertUnresolvedReady(db, expectedCount = 1L, registrations = mapOf("gone" to 1L))
        val savedRecord = db.legacyRegistrations()
        val savedBindings = db.bindings()

        val dump = db.checkpoint()
        try {
            db.restore(dump)
            db.oidcProvider("after-restore", OTHER_ISSUER)
            repeat(RESTARTS) {
                db.reconcile()
                db.legacyRegistrations() shouldBe savedRecord
                db.bindings() shouldBe savedBindings
                assertUnresolvedReady(db, expectedCount = 1L, registrations = mapOf("gone" to 1L))
            }
            db.bindingsOf(bound) shouldBe listOf("system:$bound:$ISSUER:subject-bound:ACTIVE")
        } finally {
            db.drop(dump)
        }
    }

    /**
     * #1337 r14 N3: a binding's revision is one of its own registration. A return through a reviewed alias at another revision
     * completes and leaves the stored pair alone, so the next start finds the namespace the pair names.
     */
    @Test
    fun `a return through an alias keeps the binding's own provider and revision and the next start is READY`() {
        val (db, person) = stagedPerson("alias_return", business = false)
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        val corp = db.provider("corp")
        val storedPair = {
            db.jdbc.queryForObject(
                "SELECT provider_id || '@' || provider_revision FROM public.auth_identity_bindings WHERE subject = 'subject-witnessed'",
                String::class.java,
            )
        }
        db.oauthAlias("corp-oauth", ISSUER)
        db.advance("corp-oauth")
        db.replica().use { replica ->
            replica.returningThrough(db.provider("corp-oauth"), 2L, ISSUER, "subject-witnessed").user.id shouldBe person
        }
        storedPair() shouldBe "$corp@1"
        db.reconcile()
        db.readiness() shouldBe "READY:-"

        // Control: the binding's own registration moved on, and a return through it stores the revision it proved.
        db.advance("corp")
        db.replica().use { it.returningThrough(corp, 2L, ISSUER, "subject-witnessed").user.id shouldBe person }
        storedPair() shouldBe "$corp@2"
        db.reconcile()
        db.readiness() shouldBe "READY:-"
    }

    /** A credential claimed after READY is not the checkpoint's: a restored staged row settles on it only by a decision. */
    @Test
    fun `a person who claimed a login after READY settles a restored row onto the binding they already have`() {
        val db = v77("reconcile_person_claimed_after_ready_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        val person = db.legacyUser(STAGED_EMAIL, "bootstrap", STAGED_EMAIL)
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.replica().use { it.federatedClaim(STAGED_EMAIL, db.provider("corp"), ISSUER, "subject-claimed") }
        val claimed = listOf("system:$person:$ISSUER:subject-claimed:ACTIVE")
        db.bindingsOf(person) shouldBe claimed
        val binding = db.bindingId(person)
        db.reconcile()
        withClue("a settled row is not compared") { db.readiness() shouldBe "READY:-" }

        db.jdbc.update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", person) shouldBe 1
        db.reconcile()
        db.readiness() shouldBe "HELD:legacy_inventory_missing"
        db.runbook.decide {
            restorePerson(person, STAGED_EMAIL, "bootstrap", STAGED_EMAIL)
            release("system_user", person)
        }
        db.reconcile()
        assertPersonHeld(db, person, staged = "bootstrap|$STAGED_EMAIL")
        db.bindingsOf(person) shouldBe claimed

        db.runbook.decide { acceptPersonCredential(person, "corp", "subject-claimed") }
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "READY:-"
            db.stagedRecord(person) shouldBe "RECONCILED|$person|bootstrap|$STAGED_EMAIL"
            db.bindingsOf(person) shouldBe claimed
            db.bindingId(person) shouldBe binding
            db.settledBinding(person) shouldBe binding
        }
    }

    /** The binding of the accepted credential stays for its owner, but the released placeholder no longer settles on it. */
    @Test
    fun `a placeholder row that still carries an old binding settles without it`() {
        val (db, person) = stagedPerson("person_old_binding", business = false)
        db.nameCredential(person, "corp", "subject-current")
        db.reconcile()
        db.runbook.decide { acceptPersonCredential(person, "corp", "subject-current") }
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        val binding = db.bindingId(person)
        db.settledBinding(person) shouldBe binding

        db.replica().use { it.resetIdentity(person, db.userId("control@example.test")) shouldBe true }
        db.runbook.decide { release("system_user", person) }
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "READY:-"
            db.stagedRecord(person) shouldBe "RECONCILED|$person|corp|subject-witnessed"
            db.settledBinding(person) shouldBe null
            db.bindingsOf(person).sorted() shouldBe
                listOf("system:$person:$ISSUER:subject-current:REVOKED", "system:$person:$ISSUER:subject-witnessed:REVOKED")
        }
    }

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false")
    fun `an accepted pair on a person without its own decision on record holds everything`(
        aboveRevisionOne: Boolean,
        audited: Boolean,
    ) {
        val (db, person) = stagedPerson("person_pair_${aboveRevisionOne}_$audited", business = false)
        db.nameCredential(person, "corp", "subject-current")
        val revision = if (aboveRevisionOne) "revision + 1" else "revision"
        db.jdbc.update(
            "UPDATE public.auth_directory_inventory SET decision_accepted_issuer = 'corp', " +
                "decision_accepted_subject = 'subject-current', decision_outcome = 'released', revision = $revision, " +
                "decision_revision = $revision, decision_previous_disposition = disposition, " +
                "decision_audit_id = gen_random_uuid() WHERE source_id = ? AND revision = 1 AND disposition = 'STAGED'",
            person,
        ) shouldBe 1
        if (audited) plantMatchingAudit(db, person)
        repeat(RESTARTS) {
            db.reconcile()
            db.readiness() shouldBe "HELD:repair_unaudited"
            db.stagedRecord(person) shouldBe "STAGED|$person|corp|subject-witnessed"
            db.bindings() shouldBe emptyList()
        }
    }

    @Test
    fun `an accepted pair on a person requires an explicit release outcome`() {
        val (db, person) = stagedPerson("person_pair_check", business = false)
        val pair = "decision_accepted_issuer = 'corp', decision_accepted_subject = 'subject-current'"
        val decision =
            "decision_audit_id = gen_random_uuid(), decision_previous_disposition = disposition, decision_revision = revision"
        listOf(pair, "$pair, $decision, decision_outcome = 'source_removed'").forEach { columns ->
            assertPairCheck(
                shouldThrow<DataAccessException> {
                    db.jdbc.update("UPDATE public.auth_directory_inventory SET $columns WHERE source_id = ?", person)
                },
            )
        }
        accepted(db, person) shouldBe "-|-"
        // Control: the same columns with the release outcome are admitted by the constraint.
        db.jdbc.update(
            "UPDATE public.auth_directory_inventory SET $pair, $decision, decision_outcome = 'released' WHERE source_id = ?",
            person,
        ) shouldBe 1
    }

    /**
     * The namespace an earlier pass stored belongs to the registration it judged. After a decision accepts a credential of an
     * unmapped registration, that namespace is never read together with the accepted subject, so it disputes nobody's credential.
     */
    @Test
    fun `an accepted credential of an unmapped registration does not dispute the same subject elsewhere`() {
        val db = v77("reconcile_person_stale_namespace_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        db.oidcProviderBeforeV78("other", OTHER_ISSUER)
        val moved = db.legacyUser(STAGED_EMAIL, "corp", "subject-shared")
        val rival = db.legacyUser("rival@example.test", "corp-oauth", "subject-shared")
        val waiting = db.legacyUser("waiting@example.test", "late-oauth", "subject-current")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.oauthAlias("corp-oauth", ISSUER)
        db.reconcile()
        listOf(moved, rival).forEach { db.disposition(it) shouldBe "CONFLICT_DUPLICATE_CREDENTIAL" }
        db.disposition(waiting) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"

        // Released while the person names another credential, the row is held; the decision then accepts that credential.
        db.nameCredential(moved, "other", "subject-current")
        db.runbook.decide { release("system_user", moved) }
        db.reconcile()
        db.disposition(moved) shouldBe "CONFLICT_AMBIGUOUS_OWNER"
        db.oauthAlias("late-oauth", ISSUER)
        db.runbook.decide {
            recordLegacyRegistration("late-oauth", db.provider("late-oauth"))
            acceptPersonCredential(moved, "other", "subject-current")
            release("system_user", waiting)
        }
        db.reconcile()
        db.stagedRecord(moved) shouldBe
            "CONFLICT_UNMAPPED_NAMESPACE|provider namespace not verified|$moved|corp|subject-shared"
        db.disposition(waiting) shouldBe "RECONCILED"
        db.bindings() shouldBe listOf("system:$waiting:$ISSUER:subject-current:ACTIVE")
    }

    /** The staged row is what names the login of a person without a directory reference: with no subject on it, nothing does. */
    @Test
    fun `a repaired person whose staged row names no subject is held and their own row stays as it was`() {
        val db = v77("reconcile_person_no_subject_1337")
        db.oidcProviderBeforeV78("corp", ISSUER)
        val person = db.legacyUser("no-at-sign", "corp", "subject-live")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.jdbc.update("UPDATE public.auth_directory_inventory SET raw_subject = NULL WHERE source_id = ?", person) shouldBe 1
        db.repair(person, correctedEmail = "ada.staged@example.test")
        repeat(RESTARTS) {
            db.reconcile()
            db.disposition(person) shouldBe "CONFLICT_UNREPRESENTABLE_CREDENTIAL"
            db.secondConnection().storedLogin(person) shouldBe "no-at-sign|corp|subject-live"
            db.bindings() shouldBe emptyList()
        }
    }

    /** One federated person staged by V78 as `corp` and `subject-witnessed`, an unchanged one beside them, two registrations. */
    private fun stagedPerson(
        name: String,
        business: Boolean,
    ): Pair<UpgradedInstallation, UUID> {
        val db = v77("reconcile_${name.replace('-', '_')}")
        db.oidcProviderBeforeV78("corp", ISSUER)
        db.oidcProviderBeforeV78("other", OTHER_ISSUER)
        if (business) db.migrateBusiness("1")
        val person = db.legacyUser(STAGED_EMAIL, "corp", "subject-witnessed")
        db.legacyUser("control@example.test", "corp", "subject-control")
        db.migratePublic("78")
        db.oidcNamespace("corp", ISSUER)
        db.oidcNamespace("other", OTHER_ISSUER)
        return db to person
    }

    /** The person's own row names this credential now: what a restore of `users`, or a sign-in since, leaves behind. */
    private fun UpgradedInstallation.nameCredential(
        person: UUID,
        provider: String,
        subject: String,
    ) = jdbc.update("UPDATE public.users SET provider = ?, provider_subject = ? WHERE id = ?", provider, subject, person) shouldBe 1

    private fun assertPersonHeld(
        db: UpgradedInstallation,
        person: UUID,
        staged: String = "corp|subject-witnessed",
        decided: String = "-|-",
    ) {
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.stagedRecord(person) shouldBe "CONFLICT_AMBIGUOUS_OWNER|$PERSON_CONTRADICTION|$person|$staged"
        accepted(db, person) shouldBe decided
    }

    /** The tombstone of [subject]: revoked for good in its former owner's name, on the owner's directory row when they have one. */
    private fun assertTombstone(
        db: UpgradedInstallation,
        owner: UUID,
        subject: String,
        identityOwned: Boolean,
    ) = db.jdbc.queryForMap(
        "SELECT b.state, b.ever_active, b.revoked_at IS NOT NULL AS ended, b.local_account_id, b.generation > 0 AS generated, " +
            "b.identity_id IS NOT DISTINCT FROM (SELECT i.id FROM public.auth_identities i WHERE i.local_account_id = ?) AS owned, " +
            "b.identity_id IS NOT NULL AS named FROM public.auth_identity_bindings b " +
            "WHERE b.subject = ? AND b.local_account_id = ?",
        owner,
        subject,
        owner,
    ) shouldBe
        mapOf(
            "state" to "REVOKED",
            "ever_active" to true,
            "ended" to true,
            "local_account_id" to owner,
            "generated" to true,
            "owned" to true,
            "named" to identityOwned,
        )

    private data class ClaimTarget(
        val registration: String,
        val namespaceValue: String,
        val namespaceKind: NamespaceKind = NamespaceKind.OIDC_ISSUER,
    )

    /**
     * The credential is refused through the real directory writer to a second System person, to a Business enrollment and to
     * [formerOwner], with no new row; an unwitnessed subject of the same registration is accepted.
     */
    private fun assertUnclaimable(
        db: UpgradedInstallation,
        registration: String,
        issuer: String,
        subject: String,
        formerOwner: String?,
    ) = assertUnclaimable(db, ClaimTarget(registration, issuer), subject, formerOwner)

    private fun assertUnclaimable(
        db: UpgradedInstallation,
        target: ClaimTarget,
        subject: String,
        formerOwner: String?,
        tag: String = "",
    ) = db.replica().use { replica ->
        val provider = db.provider(target.registration)
        val before = db.logins()
        val suffix = if (tag.isEmpty()) target.registration else "${target.registration}.$tag"
        listOfNotNull("newcomer.$suffix@example.test", formerOwner).forEach { email ->
            shouldThrow<DirectoryReservationConflictException> {
                replica.federatedClaim(email, provider, target.namespaceValue, subject, target.registration, target.namespaceKind)
            }.reasonCode shouldBe SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
        }
        replica
            .businessReservation(
                UUID.randomUUID(),
                "enrolled.$suffix@example.test",
                provider,
                target.namespaceValue,
                subject,
                target.namespaceKind,
            ).shouldBeInstanceOf<DirectoryReservationOutcome.Conflict>()
            .reasonCode shouldBe SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
        db.logins() shouldBe before
        val fresh = "subject-fresh-$suffix"
        val claimed =
            replica
                .federatedClaim(
                    "newcomer.$suffix@example.test",
                    provider,
                    target.namespaceValue,
                    fresh,
                    target.registration,
                    target.namespaceKind,
                ).user
        db.bindingsOf(claimed.id) shouldBe listOf("system:${claimed.id}:${target.namespaceValue}:$fresh:ACTIVE")
    }

    /** Deletes a person and their directory row and settles their staged row `source_removed`. */
    private fun removePerson(
        db: UpgradedInstallation,
        person: UUID,
    ) = db.runbook.decide {
        db.jdbc.update("UPDATE public.audit_log SET user_id = NULL WHERE user_id = ?", person)
        db.jdbc.update("DELETE FROM public.users WHERE id = ?", person) shouldBe 1
        db.jdbc.update("DELETE FROM public.auth_identities WHERE local_account_id = ?", person) shouldBe 1
        release("system_user", person, DirectoryRepairRunbook.SOURCE_REMOVED)
    }

    /** A person on unregistered `corp`, reset and released to `READY` so their witnessed credential is unresolved. */
    private fun unresolvedPerson(name: String): Pair<UpgradedInstallation, UUID> {
        val db = v77("reconcile_$name")
        val person = db.legacyUser(STAGED_EMAIL, "corp", "subject-witnessed")
        val admin = db.legacyUser("admin@example.test", "local", "admin@example.test")
        db.migratePublic("78")
        db.reconcile()
        db.disposition(person) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
        db.replica().use { it.resetIdentity(person, admin) shouldBe true }
        db.runbook.decide { release("system_user", person) }
        db.reconcile()
        return db to person
    }

    /** The directory stays `READY` with zero conflicts while reporting [expectedCount] in the audit row and §7.17 query. */
    private fun assertUnresolvedReady(
        db: UpgradedInstallation,
        expectedCount: Long,
        registrations: Map<String, Long>,
    ) {
        db.readinessDetails() shouldBe mapOf("phase" to "READY", "hold_reason" to null, "outstanding_conflicts" to 0L)
        db.latestReconciliationAudit() shouldBe
            mapOf("outcome" to "READY", "reason_code" to "finalized_ready", "unresolved_witnesses" to expectedCount)
        db.runbook.unresolvedWitnesses() shouldBe registrations
    }

    private fun UpgradedInstallation.userId(email: String): UUID =
        requireNotNull(jdbc.queryForObject("SELECT id FROM public.users WHERE email = ?", UUID::class.java, email))

    private fun UpgradedInstallation.bindingsOf(person: UUID): List<String> = bindings().filter { it.startsWith("system:$person:") }

    /** The active binding of the person; a tombstone they left is not it. */
    private fun UpgradedInstallation.bindingId(person: UUID): UUID =
        requireNotNull(
            jdbc.queryForObject(
                "SELECT id FROM public.auth_identity_bindings WHERE local_account_id = ? AND state = 'ACTIVE'",
                UUID::class.java,
                person,
            ),
        )

    /** The binding the staged row says it settled on. */
    private fun UpgradedInstallation.settledBinding(person: UUID): UUID? =
        jdbc.queryForObject("SELECT binding_id FROM public.auth_directory_inventory WHERE source_id = ?", UUID::class.java, person)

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
        const val ASCII_KEYS = 300
        val SURROGATES = 0xD800..0xDFFF

        /** The vectors whose live key is not ASCII, as [escape] writes them. */
        val HELD_VECTORS = listOf("JOS\\u00C9@EXAMPLE.COM", "\\u0130LKER@EXAMPLE.COM", "\\u0131lker@example.com").sorted()
        const val CONTRADICTION = "link credential differs from the staged credential"
        const val PERSON_CONTRADICTION = "person credential differs from the staged credential"
        const val UNKNOWN_WITNESS_DETAIL = "subject reserved by a witness whose provider is not known"
        const val OTHER_ISSUER = "https://other.example"
        const val STAGED_EMAIL = "ada.staged@example.test"
    }
}
