package co.datapipelines.config

import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

/**
 * The losses S1 to S11 of legacy rows the directory had already settled (#1337 r7 H1), on the installation of
 * [ProviderUpgradeStartupBed] with two links (`sub-x`, `sub-1`) and one federated person Z. Each loss is made by the
 * migration login, as a partial restore or an undrained writer would leave it.
 */
internal abstract class SettledLossStartupBed : ProviderUpgradeStartupBed() {
    enum class SettledLoss(
        val reason: String,
    ) {
        S1("legacy_inventory_missing"),
        S2("legacy_source_missing"),
        S5("inventory_conflicts_outstanding"),
        S6("legacy_source_missing"),
        S8("legacy_source_missing"),
        S9("legacy_inventory_missing"),
        S10("legacy_source_missing"),
        S11("legacy_source_missing"),
        ;

        /** Business was enabled, and the installation READY, when the loss happened. */
        val afterBusinessReady get() = this in setOf(S1, S2, S8)
        val takesPerson get() = this in setOf(S2, S6, S10)
    }

    /** What a loss took: the staged source it belongs to, its rows in restore order, and what the database held before. */
    protected class Lost(
        val sourceKind: String,
        val source: UUID,
        val staged: LegacyDirectoryCheckpoint.StagedCredential,
        val rows: List<LegacyDirectoryCheckpoint.CheckpointRow>,
        val before: List<String>,
        val heldBefore: String?,
    )

    protected fun prepareSettledLoss(
        url: String,
        person: UUID,
        loss: SettledLoss,
    ): Lost {
        val local = if (loss == SettledLoss.S11) legacySystemUser(url, "local@example.test", "local", "local@example.test") else null
        reachStateOf(url, loss)
        if (loss != SettledLoss.S8) dispositions(url, local ?: person) shouldBe listOf("RECONCILED")
        val checkpoint = checkpoint(url)
        val source = if (loss == SettledLoss.S8) linkNaming(url, "sub-1") else local ?: person
        val rows =
            when {
                loss == SettledLoss.S8 -> checkpoint.boundLink(source)
                local != null || loss.takesPerson -> checkpoint.person(source)
                else -> checkpoint.person(source).takeLast(1)
            }
        rows.map { it.table } shouldBe expectedTables(loss)
        val lost =
            Lost(
                sourceKind = if (loss == SettledLoss.S8) "business_identity_link" else "system_user",
                source = source,
                staged = checkpoint.stagedCredential(source),
                rows = rows,
                before = heldRows(url),
                heldBefore = held(url),
            )
        checkpoint.remove(rows)
        if (loss in setOf(SettledLoss.S5, SettledLoss.S6)) renameSecondLink(url, "sub-1", Z_SUBJECT)
        return lost
    }

    private fun reachStateOf(
        url: String,
        loss: SettledLoss,
    ) {
        if (loss == SettledLoss.S11) {
            flyway(url).target("78").load().migrate()
            return
        }
        if (loss == SettledLoss.S9) owner(url).execute("DROP SCHEMA business_auth CASCADE")
        boot(url, business = loss.afterBusinessReady)
        if (loss.afterBusinessReady || loss == SettledLoss.S9) phase(url) shouldBe "READY"
    }

    private fun expectedTables(loss: SettledLoss): List<String> =
        when (loss) {
            SettledLoss.S11 -> {
                listOf("public.auth_identities", "public.users")
            }

            SettledLoss.S8 -> {
                listOf("public.auth_identity_bindings", "business_auth.identity_links")
            }

            SettledLoss.S2, SettledLoss.S6, SettledLoss.S10 -> {
                listOf("public.auth_identities", "public.users", "public.auth_identity_bindings")
            }

            SettledLoss.S1, SettledLoss.S5, SettledLoss.S9 -> {
                listOf("public.auth_identity_bindings")
            }
        }

    protected fun renameSecondLink(
        url: String,
        from: String,
        to: String,
    ) {
        migrator(url).update("UPDATE business_auth.identity_links SET subject = ? WHERE subject = ?", to, from) shouldBe 1
    }

    protected fun checkpoint(url: String) = LegacyDirectoryCheckpoint(owner(url), migrator(url))

    protected fun linkNaming(
        url: String,
        subject: String,
    ): UUID =
        requireNotNull(
            owner(url).queryForObject("SELECT id FROM business_auth.identity_links WHERE subject = ?", UUID::class.java, subject),
        )

    /** Every person, directory row, binding and link with its ID, owner and login: what a restore must bring back. */
    protected fun heldRows(url: String): List<String> {
        val jdbc = owner(url)
        val links =
            if (relationExists(jdbc, "business_auth.identity_links")) {
                " UNION ALL SELECT concat_ws(':', 'link', id, principal_id, issuer, subject) FROM business_auth.identity_links"
            } else {
                ""
            }
        return jdbc
            .queryForList(
                "SELECT * FROM (SELECT concat_ws(':', 'person', id, auth_identity_id, email, provider, provider_subject) AS held " +
                    "FROM public.users WHERE kind = 'human' " +
                    "UNION ALL SELECT concat_ws(':', 'directory', id, side, local_account_id, normalized_email, state) " +
                    "FROM public.auth_identities " +
                    "UNION ALL SELECT concat_ws(':', 'binding', id, side, local_account_id, identity_id, subject, state) " +
                    "FROM public.auth_identity_bindings$links) rows ORDER BY held",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }
    }

    private fun relationExists(
        jdbc: JdbcTemplate,
        relation: String,
    ): Boolean = jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean::class.java, relation) == true

    protected fun messages(failure: Throwable?): String =
        generateSequence(failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

    protected companion object {
        const val Z_EMAIL = "person-z@example.test"
        const val Z_SUBJECT = "sub-z"
    }
}
