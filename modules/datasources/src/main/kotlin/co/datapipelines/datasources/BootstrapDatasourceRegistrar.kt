package co.datapipelines.datasources

import co.datapipelines.typesystem.DatapipelinesException
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import java.nio.file.Path
import java.util.UUID

/**
 * The registrar's view of the dp-lake seed (089 §E), as a port — the module sits BELOW the
 * registry service (`application`), so it declares the question and `web` answers it with the
 * one validated import path. [NONE] keeps the registrar constructible without the lake wiring
 * (tests, and every pre-089 caller).
 */
fun interface BootstrapLakeTableSeeder {
    /**
     * Seeds [datasource]'s registry from [import], attributed to [actor]
     * (`lake_tables.registered_by`). Runs through the idempotent import, so the per-boot re-run
     * the registrar gives it is a no-op rather than a duplicate or a failure. A failure
     * propagates: the registrar's fail-fast rule covers the seed exactly as it covers the row.
     */
    fun seed(
        datasource: Datasource,
        import: BootstrapLakeImport,
        actor: UUID,
    )

    companion object {
        val NONE =
            BootstrapLakeTableSeeder { _, _, _ ->
                // An entry carrying a seed against a registrar wired with NONE is a wiring bug,
                // not input — the reader only produces the block for LAKE entries.
                error("a bootstrap entry declared a lake-table seed but no BootstrapLakeTableSeeder is wired")
            }
    }
}

/**
 * Applies a bootstrap datasources file once per startup (sample-data design §6,
 * datasources.md §8A): **create-if-absent by `name`, never update.**
 *
 * ## The three rules that make this safe to run on every boot
 *
 * 1. **Never update.** An existing row is left byte-untouched and logged at INFO — even a
 *    soft-deleted one ([DatasourceRepository.existsIncludingDeleted], because `name` is the
 *    primary key so a soft-deleted name is permanently taken), and even one an operator has
 *    edited into a different shape. That is the operator's guarantee: a restart never reverts
 *    their change, and a datasource they deleted never resurrects itself.
 * 2. **Fail-fast, one entry at a time.** Entries are applied in file order; each runs the FULL
 *    §9 validation — test pool build included, because it is [DatasourceRegistry.save] doing the
 *    work, not a startup-only shortcut — and is written before the next is attempted. The first
 *    failure aborts startup. That is deliberate: a half-registered demo is worse than a loud
 *    one, and rule 1 makes the retry idempotent, so fail-fast costs nothing on the way back up.
 * 3. **Credential desync is reconciled by CONNECTING — never by preferring a source**
 *    (added 2026-09-03 for the 2026-09-02 incident; datasources.md §8A.3). For an entry whose
 *    row already exists AND whose file credential differs from the stored one:
 *      - the STORED credential authenticates → the row is left byte-untouched. Rule 1 stands:
 *        the operator's edit works, so it is kept.
 *      - the stored one does NOT authenticate and the FILE's does → **the credential alone is
 *        updated** — not the name, not the display name, not the URL, not the properties, not
 *        the readonly flag — and `event=datasource.bootstrap_credential_resynced` is logged at
 *        WARN naming the datasource.
 *      - neither authenticates → the row is left alone and
 *        `event=datasource.bootstrap_credential_broken` is logged at ERROR naming the
 *        datasource and the environment variable an operator would change. Startup does NOT
 *        fail: the app has to boot for the operator to be able to fix the row. The ERROR line
 *        is the loud part.
 *      - the stored ciphertext cannot be DECRYPTED (wrong master key, a row restored from
 *        another deployment) → the row is left alone and
 *        `event=datasource.bootstrap_credential_unreadable` is logged at ERROR naming the
 *        config key. A credential that could not be READ is not one that failed a LOGIN, and
 *        overwriting it would paper over a key problem every other datasource shares.
 *
 *    ### Why rule 3 is not "always update"
 *
 *    Because that would revert an operator's edit on every boot, which is precisely what rule
 *    1 exists to prevent. Rule 3 is the NARROW exception, and its narrowness is entirely in
 *    the fact that a probe — not a preference — decides. It fires only on a difference, writes
 *    only on a proven failure paired with a proven success, and writes only one column.
 *
 *    ### What went wrong without it
 *
 *    `sample-trips` was registered on 2026-08-30. `SAMPLE_PG_PASSWORD` later changed; the
 *    sample database's role got the NEW password at the next load, the stored row kept the
 *    OLD one, and nothing compared them. Every multi-node demo pipeline failed at CONNECT with
 *    `password authentication failed for user "dp_demo_ro"` while the datasources screen
 *    showed the datasource as fine — listing does not connect. A clean-machine rehearsal
 *    cannot see this class of defect at all: it only exists on the upgrade path.
 *
 * ## 089 §E — the dp-lake seed
 *
 * A LAKE entry may carry a registry seed (`tables:` inline or an `import_manifest:` URL —
 * [BootstrapDatasourceEntry]). After the entry's row is in place — registered, kept under rule
 * 1, or kept after losing the first-boot race — the registrar hands the seed to
 * [BootstrapLakeTableSeeder], `web`'s adapter over the registry service's idempotent import, so
 * every boot re-asserts the registry without duplicating it. A soft-deleted row is never seeded
 * (rule 1's deletion promise covers the tables). A seed failure propagates under rule 2: a
 * demo whose lake datasource has no tables is half-registered, and half-registered is worse
 * than loud.
 *
 * Nothing here logs a credential: entries are named by `name` and `dialect` only, the rule-3
 * lines name an environment variable and never its value, and [Datasource.toString] redacts
 * the password even if one reached a log line by accident.
 */
class BootstrapDatasourceRegistrar(
    private val registry: DatasourceRegistry,
    private val repository: DatasourceRepository,
    private val reader: BootstrapDatasourceFileReader = BootstrapDatasourceFileReader(),
    private val lakeSeeder: BootstrapLakeTableSeeder = BootstrapLakeTableSeeder.NONE,
) {
    private val log = LoggerFactory.getLogger(BootstrapDatasourceRegistrar::class.java)

    /**
     * Registers every entry of [path] that does not already exist, attributing each to [actor]
     * (`datasources.created_by`).
     *
     * @return what happened, for the caller's startup log and for tests.
     * @throws BootstrapDatasourceFileException when the file cannot be read or is invalid.
     * @throws DatasourceValidationException when an entry fails §9 validation.
     */
    fun register(
        path: Path,
        actor: UUID,
    ): Summary {
        val entries = reader.read(path)
        val registered = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val resynced = mutableListOf<String>()
        val broken = mutableListOf<String>()
        val lakeSeeded = mutableListOf<String>()
        val deferred = sortedMapOf<String, String>()
        entries.forEach { entry ->
            // #1349 A2: an entry is one indivisible definition write over its owner and grantees. A workspace-scoped Pages
            // refusal defers the whole entry and its dependent lake seed; independent entries continue.
            try {
                registerEntry(entry, actor, Outcomes(registered, skipped, resynced, broken, lakeSeeded))
            } catch (refusal: DatapipelinesException) {
                if (refusal.code !in Summary.PAGES_REFUSALS) throw refusal
                deferred[entry.datasource.name] = refusal.code
                listOf(registered, skipped, resynced, broken, lakeSeeded).forEach { it.remove(entry.datasource.name) }
            }
        }
        this.deferred = deferred.keys.toSet()
        if (deferred.isNotEmpty()) {
            log.warn(
                "event=datasource.bootstrap_deferred entries={} codes={} names={} " +
                    "message=\"bootstrap entries deferred by a Pages workspace hold or unavailable continuity; nothing of " +
                    "them was written. After reconciliation or recovery of the workspaces, restart to rerun them\"",
                deferred.size,
                deferred.values.toSortedSet().joinToString(","),
                deferred.keys.joinToString(","),
            )
        }
        log.info(
            "event=datasource.bootstrap_complete file={} registered={} skipped={} resynced={} broken={} lake_seeded={}",
            path,
            registered.size,
            skipped.size,
            resynced.size,
            broken.size,
            lakeSeeded.size,
        )
        return Summary(
            registered = registered,
            skipped = skipped,
            resynced = resynced,
            broken = broken,
            lakeSeeded = lakeSeeded,
            deferred = deferred.keys.toList(),
        )
    }

    /** The entry names the last [register] pass deferred (#1349 A2); a new demo workspace waits while any is. */
    @Volatile
    var deferred: Set<String> = emptySet()
        private set

    private class Outcomes(
        val registered: MutableList<String>,
        val skipped: MutableList<String>,
        val resynced: MutableList<String>,
        val broken: MutableList<String>,
        val lakeSeeded: MutableList<String>,
    )

    private fun registerEntry(
        entry: BootstrapDatasource,
        actor: UUID,
        outcomes: Outcomes,
    ) {
        val registered = outcomes.registered
        val skipped = outcomes.skipped
        val datasource = entry.datasource
        if (repository.existsIncludingDeleted(datasource.name)) {
            skipped += datasource.name
            log.info(
                "event=datasource.bootstrap_skipped name={} reason=already_present " +
                    "message=\"a datasource with this name already exists (soft-deleted rows count); " +
                    "bootstrap never updates an existing row\"",
                datasource.name,
            )
            // Rule 3: the row stays the operator's, but a credential that no longer
            // authenticates is not an edit worth preserving. Only a difference gets here,
            // and only a probe decides what happens next.
            reconcileCredential(entry, outcomes.resynced, outcomes.broken)
        } else {
            try {
                registry.save(datasource, actor)
                registered += datasource.name
                log.info(
                    "event=datasource.bootstrap_registered name={} dialect={} readonly={} scope=global",
                    datasource.name,
                    datasource.dialect.wire,
                    datasource.isReadonly,
                )
            } catch (duplicate: DuplicateKeyException) {
                // Two instances bootstrapping one fresh database race here: both pass the
                // existence check, one wins the insert. Losing is the EXPECTED outcome on a
                // multi-instance first boot — the row the winner wrote is exactly what rule 1
                // ("never update") says to keep, so the loser behaves as if the row had
                // already been there. Same catch-and-reread shape as LocalPasswordService.
                skipped += datasource.name
                log.info(
                    "event=datasource.bootstrap_skipped name={} reason=concurrent_registration " +
                        "message=\"another instance registered this datasource first; keeping its row\"",
                    datasource.name,
                )
                log.debug("bootstrap lost the race for {}", datasource.name, duplicate)
            }
        }
        seedLakeRegistry(entry, actor, outcomes.lakeSeeded)
    }

    /**
     * 089 §E — the dp-lake seed for one entry, AFTER its row is in place. It runs whether the
     * entry registered, skipped or lost the race: the import is idempotent, and a datasource the
     * registrar keeps (rule 1) is still owed its registry — a boot that skips the seed because
     * the row already existed would strand a deployment whose first boot registered the
     * datasource but failed before the import. The ONE case it does not run: the row is
     * soft-deleted. The operator deleted the datasource; rule 1's "a datasource they deleted
     * never resurrects itself" covers its lake tables too.
     */
    private fun seedLakeRegistry(
        entry: BootstrapDatasource,
        actor: UUID,
        lakeSeeded: MutableList<String>,
    ) {
        val import = entry.lakeImport ?: return
        val datasource = entry.datasource
        if (!repository.exists(datasource.name)) {
            log.info(
                "event=datasource.bootstrap_lake_seed_skipped name={} reason=soft_deleted " +
                    "message=\"the datasource row is soft-deleted; its lake-table seed is not applied\"",
                datasource.name,
            )
            return
        }
        lakeSeeder.seed(datasource, import, actor)
        lakeSeeded += datasource.name
        log.info("event=datasource.bootstrap_lake_seeded name={}", datasource.name)
    }

    /**
     * Rule 3 for one already-present entry: compare, and when the two credentials differ, let
     * [DatasourceRegistry.resyncBootstrapCredential] decide by connecting.
     *
     * The comparison itself lives in the registry (the encryptor is there); this method owns
     * the LOG, because only the file reader knows which environment variable an operator would
     * change — and the ERROR line is useless without it.
     */
    private fun reconcileCredential(
        entry: BootstrapDatasource,
        resynced: MutableList<String>,
        broken: MutableList<String>,
    ) {
        val name = entry.datasource.name
        val fileCredential = entry.datasource.secret ?: return
        when (registry.resyncBootstrapCredential(name, fileCredential)) {
            CredentialResync.RESYNCED -> {
                resynced += name
                log.warn(
                    "event=datasource.bootstrap_credential_resynced name={} env_key={} " +
                        "message=\"the stored credential no longer authenticates and the bootstrap file's does; " +
                        "the credential alone was updated — no other column was touched\"",
                    name,
                    entry.credentialEnvKey ?: "<literal>",
                )
            }

            CredentialResync.BOTH_FAILED -> {
                broken += name
                log.error(
                    "event=datasource.bootstrap_credential_broken name={} env_key={} " +
                        "message=\"neither the stored credential nor the bootstrap file's authenticates; " +
                        "the row was left unchanged. Fix the environment variable named here (or the " +
                        "database role it belongs to) and restart, or correct the datasource in the UI\"",
                    name,
                    entry.credentialEnvKey ?: "<literal>",
                )
            }

            CredentialResync.STORED_UNREADABLE -> {
                broken += name
                log.error(
                    "event=datasource.bootstrap_credential_unreadable name={} " +
                        "message=\"the stored credential could not be decrypted — datapipelines.db.encryption-key is " +
                        "not the key this row was written with. The row was left unchanged; a resync may only replace " +
                        "a credential that FAILED a login, never one it could not read\"",
                    name,
                )
            }

            CredentialResync.MANAGED_ROW -> {
                log.warn(
                    "event=datasource.bootstrap_managed_name name={} " +
                        "message=\"a bootstrap entry names the managed lake datasource; configuration owns that row, " +
                        "so the entry was skipped and its credential ignored. Rename the entry or datapipelines.lake.name\"",
                    name,
                )
            }

            CredentialResync.METADATA_TARGET_FORBIDDEN,
            CredentialResync.STORED_WORKS,
            CredentialResync.CREDENTIAL_MATCHES,
            CredentialResync.NO_LIVE_ROW,
            CredentialResync.NOT_APPLICABLE,
            -> {
                // Deliberately silent. METADATA_TARGET_FORBIDDEN is reported once, by the start-up inventory
                // (#1236) — a second line here would say the same thing about the same row. STORED_WORKS is rule 1
                // doing its job, CREDENTIAL_MATCHES
                // is the ordinary boot, NO_LIVE_ROW is a soft-deleted row staying deleted, and
                // NOT_APPLICABLE is a registry with no ciphertext — none of them is news, and
                // the bootstrap_skipped line above already said the row was kept.
            }
        }
    }

    /** Names only — never entities, so a summary cannot become the log line that leaks a secret. */
    data class Summary(
        val registered: List<String>,
        val skipped: List<String>,
        /** Rule 3: rows whose credential alone was replaced because the stored one had stopped working. */
        val resynced: List<String> = emptyList(),
        /** Rule 3: rows where NEITHER credential authenticates — left untouched, logged at ERROR. */
        val broken: List<String> = emptyList(),
        /** 089 §E: entries whose dp-lake seed ran (registered, skipped or race-lost — never soft-deleted). */
        val lakeSeeded: List<String> = emptyList(),
        /** #1349 A2: entries deferred whole by a Pages workspace refusal; a restart after recovery reruns them. */
        val deferred: List<String> = emptyList(),
    ) {
        companion object {
            /** The B 439 workspace-scoped refusals (page.recovery_hold, page.unavailable) that defer one entry. */
            val PAGES_REFUSALS = setOf("page.recovery_hold", "page.unavailable")
        }
    }
}
