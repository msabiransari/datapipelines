package co.datapipelines.config

import co.datapipelines.MetadataLogins
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.sql.SQLException
import java.util.UUID

/** Continues ProviderRegistryUpgradeStartupTest at U20 with a disposable partial-restore fixture for each loss. */
internal class ProviderRegistryInventoryCompletenessStartupTest : SettledLossStartupBed() {
    @ParameterizedTest(name = "U20 {0}")
    @EnumSource(Loss::class)
    fun `U20 - neither binder uses an incomplete inventory`(loss: Loss) {
        val url = prepared("provider_inventory_${loss.name.lowercase()}", listOf(issuerX, issuerX))
        val person = legacySystemUser(url, "person-x@example.test", PROVIDER_X, "sub-x")
        legacySystemUser(url, "person-z@example.test", PROVIDER_X, "sub-z")
        val twins =
            if (loss == Loss.D) {
                listOf(
                    legacySystemUser(url, "Twin@example.test", "local", "Twin@example.test"),
                    legacySystemUser(url, "twin@example.test", "local", "twin@example.test"),
                )
            } else {
                emptyList()
            }
        val link = firstLink(url)
        val principal = principalOf(url, link)
        flyway(url).target("78").load().migrate()
        applyLoss(url, loss, person, link, principal)
        if (loss == Loss.D) {
            dispositions(url, *twins.toTypedArray()) shouldBe List(2) { "CONFLICT_DUPLICATE_EMAIL" }
        }
        if (loss == Loss.E) {
            count(owner(url), "public.auth_directory_inventory WHERE source_kind = 'system_user'") shouldBe 2L
        }

        assertAll(
            "row $loss",
            { assertRepeatedStarts(url, loss, business = false) },
            { assertRepeatedStarts(url, loss, business = true) },
        )
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a restored revision one pair stops Business V3 on both starts`(audited: Boolean) {
        val url = prepared("provider_pair_$audited", listOf(issuerX))
        val link = firstLink(url)
        flyway(url).target("78").load().migrate()
        val jdbc = migrator(url)
        jdbc.update("UPDATE business_auth.identity_links SET subject = 'sub-restored' WHERE id = ?", link) shouldBe 1
        // Simulate a partial restore of block G over the initial checkpoint, with or without its matching record.
        jdbc.update(
            "UPDATE public.auth_directory_inventory SET disposition = 'CONFLICT_AMBIGUOUS_OWNER' WHERE source_id = ?",
            link,
        ) shouldBe 1
        runbook(url).decide { acceptLinkCredential(link, issuerX, "sub-restored") }
        jdbc.update(
            "UPDATE public.auth_directory_inventory SET revision = 1, decision_revision = 1 WHERE source_id = ?",
            link,
        ) shouldBe 1
        val audit = "WHERE id = (SELECT decision_audit_id FROM public.auth_directory_inventory WHERE source_id = ?)"
        if (audited) {
            jdbc.update(
                "UPDATE public.auth_directory_audit SET before_revision = 0, after_revision = 1, " +
                    "details_json = jsonb_set(details_json, '{released_revision}', '1') $audit",
                link,
            ) shouldBe 1
        } else {
            jdbc.update("DELETE FROM public.auth_directory_audit $audit", link) shouldBe 1
        }

        repeat(2) {
            val failure = shouldThrow<Exception> { boot(url, business = true) }
            messages(failure) shouldContain "business_auth V3 backfill stopped: incomplete legacy inventory"
            businessVersions(url) shouldContainExactly listOf("1", "2")
            held(url) shouldBe "HELD:repair_unaudited:expected=0/1:conflicts=1"
            dispositions(url, link) shouldBe listOf("STAGED")
            bindings(url) shouldBe emptyList()
            val raw = "SELECT raw_issuer || '|' || raw_subject FROM public.auth_directory_inventory"
            jdbc.queryForObject(raw, String::class.java) shouldBe "$issuerX|sub-x"
        }
    }

    /** #1337 r13 M2 through the real start-up guard: the contradiction outlives every start until a decision accepts the pair. */
    @Test
    fun `a person who names another credential than the staged one holds every start until a decision accepts it`() {
        val url = prepared("provider_person_contradiction", listOf(issuerX))
        val person = legacySystemUser(url, Z_EMAIL, PROVIDER_X, Z_SUBJECT)
        flyway(url).target("78").load().migrate()
        migrator(url).update("UPDATE public.users SET provider_subject = 'sub-restored' WHERE id = ?", person) shouldBe 1
        val staged = LegacyDirectoryCheckpoint(owner(url), migrator(url)).stagedCredential(person)

        listOf(false, true, true).forEach { business ->
            withClue("Business=$business") {
                // Only a disputed link stops Business V3; a disputed person stays unbound beside it.
                boot(url, business = business)
                held(url) shouldContain "HELD:inventory_conflicts_outstanding:"
                dispositions(url, person) shouldBe listOf("CONFLICT_AMBIGUOUS_OWNER")
                LegacyDirectoryCheckpoint(owner(url), migrator(url)).stagedCredential(person) shouldBe staged
                bindings(url).filter { ":$person:" in it || ":system:" in it } shouldBe emptyList()
            }
        }

        runbook(url).decide { acceptPersonCredential(person, PROVIDER_X, "sub-restored") }
        repeat(2) {
            boot(url, business = true)
            phase(url) shouldBe "READY"
            // The credential V78 found keeps its key: the accepted one is active, the witnessed one is a tombstone.
            bindings(url).filter { ":$person:" in it }.map { it.substringAfter(':') } shouldContainExactlyInAnyOrder
                listOf("system:$person:sub-restored:ACTIVE", "system:$person:$Z_SUBJECT:REVOKED")
            LegacyDirectoryCheckpoint(owner(url), migrator(url)).stagedCredential(person) shouldBe staged
        }
    }

    private fun assertRepeatedStarts(
        url: String,
        loss: Loss,
        business: Boolean,
    ) = assertAll(
        "row $loss with Business enabled=$business",
        { assertStart(url, loss, business, "first start") },
        { assertStart(url, loss, business, "restart") },
    )

    private fun assertStart(
        url: String,
        loss: Loss,
        business: Boolean,
        attempt: String,
    ) {
        val result = runCatching { boot(url, business = business) }
        val messages = messages(result.exceptionOrNull())
        assertAll(
            attempt,
            {
                if (business) {
                    messages shouldContain "business_auth V3 backfill stopped: incomplete legacy inventory"
                } else {
                    result.getOrThrow()
                }
            },
            {
                val expected = if (business) listOf("1", "2") else listOf("1")
                businessVersions(url) shouldContainExactly expected
            },
            { assertNoLegacyBindings(url) },
            { phase(url) shouldBe "HELD" },
            {
                if (loss in setOf(Loss.A, Loss.B, Loss.C)) {
                    owner(url).queryForObject("SELECT hold_reason FROM public.auth_directory_readiness", String::class.java) shouldBe
                        "legacy_inventory_missing"
                }
            },
        )
    }

    private fun assertNoLegacyBindings(url: String) {
        val bound =
            count(
                owner(url),
                "public.auth_directory_inventory WHERE (disposition = 'RECONCILED' AND binding_id IS NOT NULL) " +
                    "OR disposition = 'QUARANTINED_NO_EMAIL'",
            )
        assertAll(
            "persisted binding state",
            { bindings(url) shouldBe emptyList() },
            { bound shouldBe 0L },
        )
    }

    private fun firstLink(url: String): UUID =
        requireNotNull(
            owner(url).queryForObject("SELECT id FROM business_auth.identity_links WHERE subject = 'sub-x'", UUID::class.java),
        )

    private fun applyLoss(
        url: String,
        loss: Loss,
        person: UUID,
        link: UUID,
        principal: UUID,
    ) {
        val jdbc = migrator(url)
        when (loss) {
            Loss.A, Loss.D -> {
                jdbc.update("DELETE FROM public.users WHERE id = ?", person) shouldBe 1
                jdbc.update("DELETE FROM public.auth_identities WHERE local_account_id = ?", person) shouldBe 1
            }

            Loss.B, Loss.C -> {
                jdbc.update("DELETE FROM business_auth.identity_links WHERE id = ?", link) shouldBe 1
            }

            Loss.E -> {
                // Only the staged row is lost.
            }
        }
        val removed = if (loss in setOf(Loss.B, Loss.C)) link else person
        jdbc.update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", removed) shouldBe 1

        if (loss == Loss.C) {
            jdbc.update(
                "INSERT INTO business_auth.identity_links (id, principal_id, issuer, subject, status) " +
                    "VALUES (?, ?, ?, 'sub-new', 'ACTIVE')",
                UUID.randomUUID(),
                principal,
                issuerX,
            ) shouldBe 1
        }
        if (loss == Loss.E) {
            withClue("an accepted removal replaces the count but cannot replace the original staged ID") {
                val replacement = UUID.randomUUID()
                runbook(url).decide {
                    restorePerson(replacement, "replacement@example.test", PROVIDER_X, "sub-replacement")
                    release("system_user", replacement, DirectoryRepairRunbook.SOURCE_REMOVED)
                }
            }
        }
    }

    @Test
    fun `U21 r1 - restoring the undisputed owner preserves their original directory ID`() {
        val url = prepared("provider_inventory_r1", listOf(issuerX, issuerX))
        val person = legacySystemUser(url, Z_EMAIL, PROVIDER_X, Z_SUBJECT)
        flyway(url).target("78").load().migrate()
        val checkpoint = LegacyDirectoryCheckpoint(owner(url), migrator(url))
        val staged = checkpoint.stagedCredential(person)
        val saved = checkpoint.removePerson(person)

        assertHeldUntilRestored(url)

        checkpoint.restore(saved)
        restorePersonInventory(url, person, staged, DirectoryRepairRunbook.RELEASED)
        boot(url, business = true)

        held(url) shouldBe "READY:-:expected=1/2:conflicts=0"
        owner(url).queryForObject(
            "SELECT concat_ws(':', local_account_id, identity_id, state) " +
                "FROM public.auth_identity_bindings WHERE subject = ?",
            String::class.java,
            Z_SUBJECT,
        ) shouldBe "$person:${saved.first().id}:ACTIVE"
        businessDispositions(url) shouldBe List(2) { "QUARANTINED_NO_EMAIL" }
    }

    @ParameterizedTest(name = "U22 r2 restore {0}")
    @EnumSource(DisputedSource::class)
    fun `U22 r2 - restoring either source restores the original dispute before an audited award`(source: DisputedSource) {
        val url = prepared("provider_inventory_r2_${source.name.lowercase()}", listOf(issuerX, issuerX))
        val person = legacySystemUser(url, X_EMAIL, PROVIDER_X, X_SUBJECT)
        legacySystemUser(url, Z_EMAIL, PROVIDER_X, Z_SUBJECT)
        val link = firstLink(url)
        flyway(url).target("78").load().migrate()
        val checkpoint = LegacyDirectoryCheckpoint(owner(url), migrator(url))
        val staged = checkpoint.stagedCredential(if (source == DisputedSource.PERSON) person else link)
        val principal = principalOf(url, link)
        val saved =
            when (source) {
                DisputedSource.PERSON -> checkpoint.removePerson(person)
                DisputedSource.LINK -> listOf(checkpoint.removeLink(link))
            }

        boot(url, business = false)
        assertNoLegacyBindings(url)
        phase(url) shouldBe "HELD"

        checkpoint.restore(saved)
        restoreDisputedInventory(url, source, person, link, staged)
        val dispute = shouldThrow<Exception> { boot(url, business = true) }
        messages(dispute) shouldContain "1 disputed row(s)"
        dispositions(url, person, link) shouldBe List(2) { "CONFLICT_DUPLICATE_CREDENTIAL" }
        bindings(url).none { ":$X_SUBJECT:" in it } shouldBe true
        businessVersions(url) shouldContainExactly listOf("1", "2")

        award(url, source, person, link)
        boot(url, business = true)

        phase(url) shouldBe "READY"
        businessVersions(url) shouldContainExactly listOf("1", "2", "3", "4", "5", "6", "7")
        val expectedOwner =
            when (source) {
                DisputedSource.PERSON -> "business:$principal:$X_SUBJECT:QUARANTINED"
                DisputedSource.LINK -> "system:$person:$X_SUBJECT:ACTIVE"
            }
        bindings(url).filter { ":$X_SUBJECT:" in it }.map { it.substringAfter(':') } shouldBe listOf(expectedOwner)
    }

    @Test
    fun `U23 r3 - a verified removal settles only the original staged row`() {
        val url = prepared("provider_inventory_r3", listOf(issuerX, issuerX))
        val person = legacySystemUser(url, Z_EMAIL, PROVIDER_X, Z_SUBJECT)
        flyway(url).target("78").load().migrate()
        val checkpoint = LegacyDirectoryCheckpoint(owner(url), migrator(url))
        val staged = checkpoint.stagedCredential(person)
        checkpoint.removePerson(person)

        assertHeldUntilRestored(url)

        restorePersonInventory(url, person, staged, DirectoryRepairRunbook.SOURCE_REMOVED)
        boot(url, business = true)

        held(url) shouldBe "READY:-:expected=1/2:conflicts=0"
        owner(url).queryForObject(
            "SELECT disposition || ':' || conflict_detail FROM public.auth_directory_inventory WHERE source_id = ?",
            String::class.java,
            person,
        ) shouldBe "RECONCILED:source_removed"
        bindings(url).none { ":$Z_SUBJECT:" in it } shouldBe true
        businessDispositions(url) shouldBe List(2) { "QUARANTINED_NO_EMAIL" }
    }

    @Test
    fun `U24 - only the migration role can evaluate the inventory predicate`() {
        val url = prepared("provider_inventory_privilege", listOf(issuerX))
        flyway(url).target("78").load().migrate()
        val query =
            "SELECT f.is_complete FROM public.auth_directory_readiness r " +
                "CROSS JOIN LATERAL public.auth_directory_inventory_facts(r, FALSE) f"
        migrator(url).queryForObject(query, Boolean::class.java) shouldBe true

        val runtime = JdbcTemplate(DriverManagerDataSource(url, MetadataLogins.RUNTIME, postgres.password))
        val refusal = shouldThrow<DataAccessException> { runtime.queryForObject(query, Boolean::class.java) }
        (refusal.mostSpecificCause as SQLException).sqlState shouldBe "42501"
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(SettledLoss::class)
    fun `a settled loss holds startup and restart before any further binding`(loss: SettledLoss) {
        val url = prepared("settled_loss_${loss.name.lowercase()}", listOf(issuerX, issuerX))
        val person = legacySystemUser(url, Z_EMAIL, PROVIDER_X, Z_SUBJECT)
        prepareSettledLoss(url, person, loss)
        val before = bindingIds(url)
        val stagedBefore = recordedBindings(url)
        val modes =
            when (loss) {
                SettledLoss.S11 -> listOf(false, true)
                SettledLoss.S9 -> listOf(false)
                else -> listOf(true)
            }
        assertAll(
            loss.name,
            modes.flatMap { business ->
                listOf("first start", "restart").map { attempt ->
                    { assertSettledLoss(url, loss, business, before, stagedBefore, attempt) }
                }
            },
        )
    }

    private fun assertSettledLoss(
        url: String,
        loss: SettledLoss,
        business: Boolean,
        before: Set<String>,
        stagedBefore: Set<String>,
        attempt: String,
    ) {
        if (loss == SettledLoss.S5 && attempt == "first start") boot(url, business = false)
        val result = runCatching { boot(url, business = business) }
        assertAll(
            "$loss $attempt Business=$business",
            {
                if (business && loss in setOf(SettledLoss.S5, SettledLoss.S6, SettledLoss.S10, SettledLoss.S11)) {
                    messages(result.exceptionOrNull()) shouldContain "business_auth V3 backfill stopped"
                    businessVersions(url) shouldContainExactly listOf("1", "2")
                } else {
                    result.getOrThrow()
                }
            },
            { (bindingIds(url) - before) shouldBe emptySet() },
            { (recordedBindings(url) - stagedBefore) shouldBe emptySet() },
            { phase(url) shouldBe "HELD" },
            { held(url) shouldContain ":${loss.reason}:" },
        )
    }

    private fun bindingIds(url: String): Set<String> = bindings(url).map { it.substringBefore(':') }.toSet()

    private fun recordedBindings(url: String): Set<String> =
        owner(url)
            .queryForList(
                "SELECT source_kind || ':' || source_id || ':' || binding_id " +
                    "FROM public.auth_directory_inventory WHERE binding_id IS NOT NULL",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }
            .toSet()

    private fun assertHeldUntilRestored(url: String) {
        boot(url, business = false)
        assertNoLegacyBindings(url)
        phase(url) shouldBe "HELD"
        val failure = shouldThrow<Exception> { boot(url, business = true) }
        messages(failure) shouldContain "business_auth V3 backfill stopped: incomplete legacy inventory"
        assertNoLegacyBindings(url)
        businessVersions(url) shouldContainExactly listOf("1", "2")
    }

    private fun restorePersonInventory(
        url: String,
        person: UUID,
        staged: LegacyDirectoryCheckpoint.StagedCredential,
        outcome: String,
    ) = runbook(url).decide {
        restorePerson(person, requireNotNull(staged.email), staged.issuer, staged.subject)
        release("system_user", person, outcome)
    }

    private fun restoreDisputedInventory(
        url: String,
        source: DisputedSource,
        person: UUID,
        link: UUID,
        staged: LegacyDirectoryCheckpoint.StagedCredential,
    ) = when (source) {
        DisputedSource.PERSON -> {
            restorePersonInventory(url, person, staged, DirectoryRepairRunbook.RELEASED)
        }

        DisputedSource.LINK -> {
            runbook(url).decide {
                restoreLink(link, staged.owner, staged.issuer, staged.subject)
                release("business_identity_link", link)
            }
        }
    }

    private fun award(
        url: String,
        source: DisputedSource,
        person: UUID,
        link: UUID,
    ) = runbook(url).decide {
        when (source) {
            DisputedSource.PERSON -> {
                awardToBusiness(person)
                release("system_user", person)
                release("business_identity_link", link)
            }

            DisputedSource.LINK -> {
                awardToSystem(link)
                release("business_identity_link", link, DirectoryRepairRunbook.SOURCE_REMOVED)
                release("system_user", person)
            }
        }
    }

    private fun businessDispositions(url: String): List<String> =
        owner(url)
            .queryForList(
                "SELECT disposition FROM public.auth_directory_inventory WHERE source_kind = 'business_identity_link'",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }

    enum class DisputedSource { PERSON, LINK }

    private companion object {
        const val X_EMAIL = "person-x@example.test"
        const val X_SUBJECT = "sub-x"
    }

    enum class Loss { A, B, C, D, E }
}
