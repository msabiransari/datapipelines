package co.datapipelines.config

import co.datapipelines.MetadataLogins
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.sql.SQLException
import java.util.UUID

/** Continues ProviderRegistryUpgradeStartupTest at U20 with a disposable partial-restore fixture for each loss. */
internal class ProviderRegistryInventoryCompletenessStartupTest : ProviderUpgradeStartupBed() {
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
        businessVersions(url) shouldContainExactly listOf("1", "2", "3")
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

    private fun prepareSettledLoss(
        url: String,
        person: UUID,
        loss: SettledLoss,
    ) {
        val jdbc = migrator(url)
        when (loss) {
            SettledLoss.S11 -> {
                val local = legacySystemUser(url, "local@example.test", "local", "local@example.test")
                flyway(url).target("78").load().migrate()
                dispositions(url, local) shouldBe listOf("RECONCILED")
                removeSettledPerson(jdbc, local)
            }

            SettledLoss.S8 -> {
                boot(url, business = true)
                phase(url) shouldBe "READY"
                jdbc.update("DELETE FROM business_auth.identity_links WHERE subject = 'sub-1'") shouldBe 1
                jdbc.update("DELETE FROM public.auth_identity_bindings WHERE subject = 'sub-1'") shouldBe 1
            }

            else -> {
                if (loss == SettledLoss.S9) owner(url).execute("DROP SCHEMA business_auth CASCADE")
                val business = loss in setOf(SettledLoss.S1, SettledLoss.S2)
                boot(url, business = business)
                if (business || loss == SettledLoss.S9) phase(url) shouldBe "READY"
                dispositions(url, person) shouldBe listOf("RECONCILED")
                jdbc.update("DELETE FROM public.auth_identity_bindings WHERE subject = ?", Z_SUBJECT) shouldBe 1
                if (loss in setOf(SettledLoss.S2, SettledLoss.S6, SettledLoss.S10)) removeSettledPerson(jdbc, person)
                if (loss in setOf(SettledLoss.S5, SettledLoss.S6)) {
                    jdbc.update("UPDATE business_auth.identity_links SET subject = ? WHERE subject = 'sub-1'", Z_SUBJECT) shouldBe 1
                }
            }
        }
    }

    private fun removeSettledPerson(
        jdbc: JdbcTemplate,
        person: UUID,
    ) {
        jdbc.update("DELETE FROM public.users WHERE id = ?", person) shouldBe 1
        jdbc.update("DELETE FROM public.auth_identities WHERE local_account_id = ?", person) shouldBe 1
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
            ).toSet()

    enum class SettledLoss(val reason: String) {
        S1("legacy_inventory_missing"),
        S2("legacy_source_missing"),
        S5("inventory_conflicts_outstanding"),
        S6("legacy_source_missing"),
        S8("legacy_source_missing"),
        S9("legacy_inventory_missing"),
        S10("legacy_source_missing"),
        S11("legacy_source_missing"),
    }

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
        owner(url).queryForList(
            "SELECT disposition FROM public.auth_directory_inventory WHERE source_kind = 'business_identity_link'",
            String::class.java,
        )

    private fun messages(failure: Throwable?): String = generateSequence(failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

    enum class DisputedSource { PERSON, LINK }

    private companion object {
        const val X_EMAIL = "person-x@example.test"
        const val Z_EMAIL = "person-z@example.test"
        const val X_SUBJECT = "sub-x"
        const val Z_SUBJECT = "sub-z"
    }

    enum class Loss { A, B, C, D, E }
}
