package co.datapipelines.config

import co.datapipelines.MetadataLogins
import co.datapipelines.SharedPostgres
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.dao.DataAccessException
import java.sql.SQLException
import java.util.UUID

/**
 * The two ways out of a hold for a lost legacy row (#1337 r7 H3, H4 and r8 J2, J4), on the real start-up path: the verified
 * restore, row by row or of the complete checkpoint, and the audited removal. The losses are those of
 * [ProviderRegistryInventoryCompletenessStartupTest]; every state is read from a second connection.
 */
internal class ProviderRegistryLossRecoveryStartupTest : SettledLossStartupBed() {
    @ParameterizedTest(name = "restore {0}")
    @EnumSource(SettledLoss::class, names = ["S5"], mode = EnumSource.Mode.EXCLUDE)
    fun `the verified restore of what was lost returns every original owner and ID`(loss: SettledLoss) {
        val url = prepared("loss_restore_${loss.name.lowercase()}", listOf(issuerX, issuerX))
        val person = legacySystemUser(url, Z_EMAIL, PROVIDER_X, Z_SUBJECT)
        val lost = prepareSettledLoss(url, person, loss)
        val business = loss != SettledLoss.S9
        runCatching { boot(url, business = business) }
        phase(url) shouldBe "HELD"

        if (loss == SettledLoss.S6) renameSecondLink(url, Z_SUBJECT, "sub-1")
        checkpoint(url).restore(lost.rows)
        if (loss == SettledLoss.S6) acceptRestoredLink(url, "sub-1")
        boot(url, business = business)

        if (loss.afterBusinessReady || loss == SettledLoss.S9) {
            held(url) shouldBe lost.heldBefore
            heldRows(url) shouldContainExactly lost.before
        } else {
            val people = if (loss == SettledLoss.S11) 2 else 1
            held(url) shouldBe "READY:-:expected=$people/2:conflicts=0"
            heldRows(url) shouldContainAll lost.before
        }
    }

    /**
     * S6 renamed the second link while a boot watched, so that boot held the link's row: the link no longer named the
     * credential the inventory staged (#1337 r11 D4). Putting the link back does not release it; only the audited decision
     * of runbook block G naming the restored pair does.
     */
    private fun acceptRestoredLink(
        url: String,
        subject: String,
    ) {
        val link = linkNaming(url, subject)
        val disposition =
            owner(url).queryForObject(
                "SELECT disposition FROM public.auth_directory_inventory WHERE source_kind = 'business_identity_link' AND source_id = ?",
                String::class.java,
                link,
            )
        disposition shouldBe "CONFLICT_AMBIGUOUS_OWNER"
        val issuer = owner(url).queryForObject("SELECT issuer FROM business_auth.identity_links WHERE id = ?", String::class.java, link)
        runbook(url).decide { acceptLinkCredential(link, requireNotNull(issuer), subject) }
    }

    @ParameterizedTest(name = "removal {0}")
    @EnumSource(SettledLoss::class, names = ["S2", "S8", "S10", "S11"])
    fun `the audited removal settles a settled row whose source is gone for good`(loss: SettledLoss) {
        val url = prepared("loss_removal_${loss.name.lowercase()}", listOf(issuerX, issuerX))
        val person = legacySystemUser(url, Z_EMAIL, PROVIDER_X, Z_SUBJECT)
        val lost = prepareSettledLoss(url, person, loss)
        val principal = principalOf(url, linkNaming(url, "sub-x"))

        // A release that does not say the source was removed is not that decision.
        runbook(url).decide { release(lost.sourceKind, lost.source) }
        runCatching { boot(url, business = true) }
        held(url) shouldContain "HELD:legacy_source_missing:"

        runbook(url).decide { release(lost.sourceKind, lost.source, DirectoryRepairRunbook.SOURCE_REMOVED) }
        boot(url, business = true)

        phase(url) shouldBe "READY"
        settled(url, lost.source) shouldBe "RECONCILED:source_removed:${lost.staged.owner}:${lost.staged.issuer}:${lost.staged.subject}"
        val everyOwner =
            listOf(
                "business:$principal:sub-1:QUARANTINED",
                "business:$principal:sub-x:QUARANTINED",
                "system:$person:$Z_SUBJECT:ACTIVE",
            )
        val remaining = everyOwner.filterNot { it.contains(":${lost.staged.subject}:") }
        bindings(url).map { it.substringAfter(':') } shouldContainExactly remaining
        heldRows(url).none { lost.source.toString() in it } shouldBe true
    }

    @ParameterizedTest(name = "H4 {0}")
    @EnumSource(ReleasedRow::class)
    fun `a staged row lost after its source was bound settles onto the binding it had`(row: ReleasedRow) {
        val url = prepared("loss_h4_${row.name.lowercase()}", listOf(issuerX, issuerX))
        val person = legacySystemUser(url, Z_EMAIL, PROVIDER_X, Z_SUBJECT)
        boot(url, business = true)
        phase(url) shouldBe "READY"
        val source = if (row == ReleasedRow.PERSON) person else linkNaming(url, "sub-1")
        val staged = checkpoint(url).stagedCredential(source)
        val before = heldRows(url)
        val settledBefore = settledBinding(url, source)

        migrator(url).update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", source) shouldBe 1
        boot(url, business = true)
        held(url) shouldContain "HELD:legacy_inventory_missing:"

        runbook(url).decide {
            if (row == ReleasedRow.PERSON) {
                restorePerson(source, requireNotNull(staged.email), staged.issuer, staged.subject)
                release("system_user", source)
            } else {
                restoreLink(source, staged.owner, staged.issuer, staged.subject)
                release("business_identity_link", source)
            }
        }
        boot(url, business = true)

        held(url) shouldBe "READY:-:expected=1/2:conflicts=0"
        settledBinding(url, source) shouldBe settledBefore
        heldRows(url) shouldContainExactly before
    }

    @Test
    fun `S12 - a disputed person is never re-inserted alone and the complete checkpoint brings them back`() {
        val url = prepared("loss_s12", listOf(issuerX, issuerX))
        legacySystemUser(url, Z_EMAIL, PROVIDER_X, Z_SUBJECT)
        val disputed = legacySystemUser(url, "missing-at-sign", "local", "missing-at-sign")
        boot(url, business = false)
        held(url) shouldContain "HELD:inventory_conflicts_outstanding:"
        val original = personRow(url, disputed)
        val twin = copyOf(url, "loss_s12_twin")
        val dump = dump(url)
        val before = heldRows(url)

        migrator(url).update("DELETE FROM public.users WHERE id = ?", disputed) shouldBe 1
        val lost = heldRows(url)
        repeat(2) { boot(url, business = false).also { assertStillLost(url, lost) } }
        repeat(2) {
            val refusal = shouldThrow<Exception> { boot(url, business = true) }
            messages(refusal) shouldContain "business_auth V3 backfill stopped"
            businessVersions(url) shouldContainExactly listOf("1", "2")
            assertStillLost(url, lost)
        }
        refusedInsert { migrator(url).update(RESTORE_PERSON, original) } shouldBe "23514:chk_users_human_auth_identity"
        assertStillLost(url, lost)

        restoreDump(url, dump)
        heldRows(url) shouldContainExactly before
        listOf(false, true).forEach { business ->
            withClue("the next start with Business=$business") {
                boot(url, business = business)
                boot(twin, business = business)
                held(url) shouldBe held(twin)
                held(url) shouldContain "HELD:inventory_conflicts_outstanding:"
                personRow(url, disputed) shouldBe original
                stagedRows(url, before) shouldContainExactly stagedRows(twin, before)
                bindingOwners(url, before) shouldContainExactly bindingOwners(twin, before)
            }
        }
        personRow(url, disputed) shouldContain "\"auth_identity_id\": null"
        shouldThrow<DataAccessException> { legacySystemUser(url, "direct@example.test", "local", "direct") }
            .let { (it.mostSpecificCause as SQLException).sqlState } shouldBe "23514"
    }

    @Test
    fun `S13 - a lost V1 link takes the same provider after V2 as an intact link`() {
        val url = prepared("loss_s13", listOf(issuerX, issuerX))
        legacySystemUser(url, Z_EMAIL, PROVIDER_X, Z_SUBJECT)
        boot(url, business = false)
        businessVersions(url) shouldContainExactly listOf("1")
        val link = linkNaming(url, "sub-1")
        val known = heldRows(url)
        val originalLink = known.single { it.startsWith("link:$link:") }
        val row =
            requireNotNull(
                owner(url).queryForObject(
                    "SELECT to_jsonb(l)::text FROM business_auth.identity_links l WHERE id = ?",
                    String::class.java,
                    link,
                ),
            )
        val checkpoint = LegacyDirectoryCheckpoint.CheckpointRow("business_auth.identity_links", link, row)
        val twin = copyOf(url, "loss_s13_twin")
        checkpoint.remove(migrator(url))
        val lost = heldRows(url)
        val lostStaged = stagedRows(url, known)

        repeat(2) {
            val refusal = shouldThrow<Exception> { boot(url, business = true) }
            messages(refusal) shouldContain "business_auth V3 backfill stopped"
            businessVersions(url) shouldContainExactly listOf("1", "2")
            assertStillLost(url, lost)
            stagedRows(url, known) shouldContainExactly lostStaged
        }
        val refusal = shouldThrow<DataAccessException> { checkpoint.restore(migrator(url)) }
        (refusal.mostSpecificCause as SQLException).sqlState shouldBe "23502"
        assertStillLost(url, lost)

        runbook(url).decide { restoreV1Link(row) shouldBe 1 }
        held(url) shouldContain "HELD:legacy_source_missing:"
        boot(twin, business = true)
        boot(url, business = true)
        val finalRows = heldRows(url)
        val finalStaged = stagedRows(url, finalRows)
        repeat(2) {
            held(url) shouldBe held(twin)
            phase(url) shouldBe "READY"
            businessVersions(url) shouldContainExactly listOf("1", "2", "3", "4", "5", "6", "7")
            heldRows(url) shouldContainExactly finalRows
            finalRows.single { it.startsWith("link:$link:") } shouldBe originalLink
            restoredV1LinkProvider(url, link) shouldBe restoredV1LinkProvider(twin, link)
            stagedRows(url, known) shouldContainExactly stagedRows(twin, known)
            bindingOwners(url, known) shouldContainExactly bindingOwners(twin, known)
            stagedRows(url, finalRows) shouldContainExactly finalStaged
            if (it == 0) boot(url, business = true)
        }
    }

    private fun restoredV1LinkProvider(
        url: String,
        link: UUID,
    ): UUID =
        requireNotNull(
            owner(url).queryForObject("SELECT provider_id FROM business_auth.identity_links WHERE id = ?", UUID::class.java, link),
        )

    private fun assertStillLost(
        url: String,
        lost: List<String>,
    ) {
        held(url) shouldContain "HELD:legacy_source_missing:"
        heldRows(url) shouldContainExactly lost
    }

    private fun settled(
        url: String,
        source: UUID,
    ): String? =
        owner(url).queryForObject(
            "SELECT concat_ws(':', disposition, conflict_detail, owner_id, raw_issuer, raw_subject) " +
                "FROM public.auth_directory_inventory WHERE source_id = ?",
            String::class.java,
            source,
        )

    private fun settledBinding(
        url: String,
        source: UUID,
    ): String? =
        owner(url).queryForObject(
            "SELECT concat_ws('|', disposition, conflict_detail, owner_id, binding_id, namespace_kind, namespace_value, raw_subject) " +
                "FROM public.auth_directory_inventory WHERE source_id = ? AND binding_id IS NOT NULL",
            String::class.java,
            source,
        )

    private fun personRow(
        url: String,
        person: UUID,
    ): String? = owner(url).queryForObject("SELECT to_jsonb(u)::text FROM public.users u WHERE id = ?", String::class.java, person)

    /** The staged rows; a binding that did not exist in [known] has a random ID, so it is named only as new. */
    private fun stagedRows(
        url: String,
        known: List<String>,
    ): List<String> =
        owner(url)
            .queryForList(
                "SELECT concat_ws('|', COALESCE(binding_id::text, '-'), source_kind, source_id, owner_id, identity_id, disposition, " +
                    "conflict_detail, revision) FROM public.auth_directory_inventory ORDER BY source_kind, source_id",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }
            .map { nameUnknown(it, known) }

    private fun bindingOwners(
        url: String,
        known: List<String>,
    ): List<String> =
        owner(url)
            .queryForList(
                "SELECT concat_ws('|', id, side, local_account_id, subject, state) FROM public.auth_identity_bindings ORDER BY subject",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }
            .map { nameUnknown(it, known) }

    private fun nameUnknown(
        row: String,
        known: List<String>,
    ): String {
        val binding = row.substringBefore('|')
        return if (binding == "-" || known.any { it.startsWith("binding:$binding:") }) row else "new|" + row.substringAfter('|')
    }

    private fun refusedInsert(insert: () -> Unit): String {
        val cause = shouldThrow<DataAccessException>(insert).mostSpecificCause as SQLException
        return cause.sqlState + ":" + CONSTRAINT.find(cause.message.orEmpty())?.groupValues?.get(1)
    }

    private fun databaseOf(url: String) = url.substringAfterLast('/').substringBefore('?')

    /** A second database with the same rows and IDs. The template must have no open connection. */
    private fun copyOf(
        url: String,
        name: String,
    ): String {
        val copy = url.substringBeforeLast('/') + "/$name"
        SharedPostgres.ownerJdbc.execute("DROP DATABASE IF EXISTS \"$name\" WITH (FORCE)")
        SharedPostgres.ownerJdbc.execute("CREATE DATABASE \"$name\" TEMPLATE \"${databaseOf(url)}\"")
        MetadataLogins.provision(copy, postgres.username, postgres.password)
        return copy
    }

    private fun dump(url: String): String {
        val file = "/tmp/${databaseOf(url)}.dump"
        inContainer("pg_dump", "-U", postgres.username, "-Fc", "-f", file, databaseOf(url))
        return file
    }

    private fun restoreDump(
        url: String,
        dump: String,
    ) {
        databaseOf(url) shouldBe dump.substringAfterLast('/').removeSuffix(".dump")
        inContainer("pg_restore", "-U", postgres.username, "--clean", "--if-exists", "--create", "--exit-on-error", "-d", "postgres", dump)
    }

    private fun inContainer(vararg command: String) {
        val result = postgres.execInContainer(*command)
        withClue("${command.first()}: ${result.stderr.take(ERROR_CHARS)}") { result.exitCode shouldBe 0 }
    }

    enum class ReleasedRow { PERSON, LINK }

    private companion object {
        const val ERROR_CHARS = 2_000
        const val RESTORE_PERSON = "INSERT INTO public.users SELECT * FROM jsonb_populate_record(NULL::public.users, CAST(? AS jsonb))"
        val CONSTRAINT = Regex("violates check constraint \"([a-z_]+)\"")
    }
}
