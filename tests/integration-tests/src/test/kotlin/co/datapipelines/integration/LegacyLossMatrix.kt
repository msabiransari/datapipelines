package co.datapipelines.integration

import co.datapipelines.integration.LossCondition.ADDRESS_DUPLICATE
import co.datapipelines.integration.LossCondition.ADDRESS_RESERVED
import co.datapipelines.integration.LossCondition.ADDRESS_UNREPRESENTABLE
import co.datapipelines.integration.LossCondition.CREDENTIAL_DUPLICATE
import co.datapipelines.integration.LossCondition.CREDENTIAL_UNREPRESENTABLE
import co.datapipelines.integration.LossCondition.NAMESPACE_DISPUTED
import co.datapipelines.integration.LossCondition.NAMESPACE_UNMAPPED
import co.datapipelines.integration.LossCondition.PLAIN
import co.datapipelines.integration.LossCondition.REPAIR_NAMES_ANOTHER_LOGIN
import co.datapipelines.integration.LossCondition.SOURCE_REMOVED
import co.datapipelines.integration.LossKind.FEDERATED
import co.datapipelines.integration.LossKind.LINK
import co.datapipelines.integration.LossKind.LOCAL
import co.datapipelines.integration.LossRow.BINDING
import co.datapipelines.integration.LossRow.DIRECTORY
import co.datapipelines.integration.LossRow.SOURCE
import co.datapipelines.integration.LossRow.STAGED
import co.datapipelines.integration.LossStage.AFTER_V78
import co.datapipelines.integration.LossStage.BUSINESS_OFF
import co.datapipelines.integration.LossStage.BUSINESS_ON
import co.datapipelines.integration.LossStage.NO_BUSINESS
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import java.util.UUID

/** Which staged row loses something. */
internal enum class LossKind { LOCAL, FEDERATED, LINK }

/** How far the installation had come: V78 alone, one start with Business off or on, or one start without a Business schema. */
internal enum class LossStage(
    val hasBusiness: Boolean,
) {
    AFTER_V78(true),
    BUSINESS_OFF(true),
    BUSINESS_ON(true),
    NO_BUSINESS(false),
}

/** What the staged row says at the loss. [onlyPersons]: a link has no address and is never repaired by blocks A and B. */
internal enum class LossCondition(
    val disposition: String?,
    val markedByV78: Boolean = false,
    val onlyPersons: Boolean = false,
    val keepsReference: Boolean = true,
) {
    PLAIN(null, markedByV78 = true),
    ADDRESS_RESERVED("CONFLICT_RESERVED_EMAIL", markedByV78 = true, onlyPersons = true, keepsReference = false),
    ADDRESS_UNREPRESENTABLE("CONFLICT_UNREPRESENTABLE_EMAIL", markedByV78 = true, onlyPersons = true, keepsReference = false),
    ADDRESS_DUPLICATE("CONFLICT_DUPLICATE_EMAIL", markedByV78 = true, onlyPersons = true, keepsReference = false),
    CREDENTIAL_UNREPRESENTABLE("CONFLICT_UNREPRESENTABLE_CREDENTIAL", markedByV78 = true, onlyPersons = true, keepsReference = false),
    REPAIR_NAMES_ANOTHER_LOGIN("CONFLICT_DUPLICATE_CREDENTIAL", onlyPersons = true, keepsReference = false),
    CREDENTIAL_DUPLICATE("CONFLICT_DUPLICATE_CREDENTIAL"),
    NAMESPACE_UNMAPPED("CONFLICT_UNMAPPED_NAMESPACE"),
    NAMESPACE_DISPUTED("CONFLICT_DISPUTED_NAMESPACE"),
    SOURCE_REMOVED("RECONCILED"),
}

/** The rows the rule reads for one staged row (#1337 r7 H6). */
internal enum class LossRow { STAGED, SOURCE, DIRECTORY, BINDING }

/** One installation at the moment of the loss. */
internal data class LossState(
    val kind: LossKind,
    val stage: LossStage,
    val condition: LossCondition,
) {
    private val bound get() = condition == PLAIN && kind != LOCAL && (stage == BUSINESS_ON || (kind == FEDERATED && stage != AFTER_V78))

    /** The rows that exist, from the design alone; the bed proves it against the database. */
    val rows: Set<LossRow> =
        when {
            condition == SOURCE_REMOVED -> {
                setOf(STAGED)
            }

            else -> {
                setOfNotNull(
                    STAGED,
                    SOURCE,
                    DIRECTORY.takeIf { kind != LINK && condition.keepsReference },
                    BINDING.takeIf { bound },
                )
            }
        }

    val disposition: String =
        condition.disposition ?: when {
            kind == LOCAL -> "RECONCILED"
            !bound -> "STAGED"
            kind == LINK -> "QUARANTINED_NO_EMAIL"
            else -> "RECONCILED"
        }

    /** READY needs every dispute decided and, with a Business schema, one start with Business on. */
    val phase: String =
        if ((condition == PLAIN || condition == SOURCE_REMOVED) && stage in setOf(BUSINESS_ON, NO_BUSINESS)) "READY" else "HELD"

    /** Business off, and on where a Business schema exists. */
    val nextPasses: List<Boolean> = if (stage.hasBusiness) listOf(false, true) else listOf(false)

    val losses: List<Set<LossRow>> =
        (1 until (1 shl rows.size)).map { mask -> rows.filterIndexed { index, _ -> mask and (1 shl index) != 0 }.toSet() }

    override fun toString() = "$kind/$stage/$condition"
}

internal object LegacyLossMatrix {
    /** Why this combination cannot exist, or null when the shipped scripts can produce it. */
    fun unreachable(state: LossState): String? {
        val (kind, stage, condition) = state
        return when {
            kind == LINK && stage == NO_BUSINESS -> {
                "a link needs a Business schema"
            }

            stage == AFTER_V78 && !condition.markedByV78 -> {
                "only a reconciliation pass writes this disposition"
            }

            kind == LINK && condition.onlyPersons -> {
                "a link has no address and no repaired login"
            }

            kind == LOCAL && condition in
                setOf(
                    CREDENTIAL_UNREPRESENTABLE,
                    NAMESPACE_UNMAPPED,
                    NAMESPACE_DISPUTED,
                    CREDENTIAL_DUPLICATE,
                )
            -> {
                "a local login has no external credential to judge"
            }

            kind == LINK && stage == BUSINESS_OFF && condition in setOf(NAMESPACE_UNMAPPED, NAMESPACE_DISPUTED) -> {
                "the script judges a link's namespace only from Business V2 on"
            }

            else -> {
                null
            }
        }
    }

    val product: List<LossState> =
        LossKind.entries.flatMap { kind ->
            LossStage.entries.flatMap { stage -> LossCondition.entries.map { LossState(kind, stage, it) } }
        }
    val states: List<LossState> = product.filter { unreachable(it) == null }
}

/** The subject of a case and the installation it lives in, beside owners of every kind who lose nothing. */
internal class LossInstallation(
    val db: UpgradedInstallation,
    val source: UUID,
)

/** Builds each [LossState] with the shipped scripts, from copies of two databases that stand before V78. */
internal class LegacyLossBed {
    private val withBusiness by lazy { beforeV78("business", hasBusiness = true) }
    private val withoutBusiness by lazy { beforeV78("no_business", hasBusiness = false) }

    fun build(state: LossState): LossInstallation {
        val before = if (state.stage.hasBusiness) withBusiness else withoutBusiness
        val db = before.copyTo("loss_state_${state.kind}_${state.stage}_${state.condition}".lowercase())
        val source = if (state.kind == LINK) link(db, state.condition) else person(db, state)
        db.migratePublic("78")
        db.oidcNamespace(CORP, issuer(CORP))
        db.oauthAlias(ALIAS, issuer(CORP))
        db.disputedNamespace(DISPUTED, issuer(DISPUTED))
        decide(db, state, source)
        when (state.stage) {
            AFTER_V78 -> Unit
            BUSINESS_OFF, NO_BUSINESS -> db.startDirectorySteps(business = false)
            BUSINESS_ON -> db.startDirectorySteps(business = true)
        }
        withClue(state) {
            db.disposition(source) shouldBe state.disposition
            db.readiness()?.substringBefore(':') shouldBe state.phase
        }
        return LossInstallation(db, source)
    }

    private fun beforeV78(
        name: String,
        hasBusiness: Boolean,
    ): UpgradedInstallation {
        val ref = SharedE2e.scratchDatabase("loss_before_v78_$name")
        MetadataLogins.provision(ref.jdbcUrl, ref.username, ref.password)
        val db = UpgradedInstallation(ref).also { it.migratePublic("77") }
        listOf(CORP, UNMAPPED, DISPUTED).forEach { db.oidcProviderBeforeV78(it, issuer(it)) }
        db.legacyUser("bystander.local@example.test", "local", BYSTANDER_LOGIN)
        db.legacyUser("bystander@example.test", CORP, "sub-bystander")
        if (hasBusiness) {
            db.migrateBusiness("1")
            db.legacyLink(db.businessHuman(), issuer(CORP), "sub-bystander-link", "ACTIVE")
        }
        return db
    }

    private fun link(
        db: UpgradedInstallation,
        condition: LossCondition,
    ): UUID {
        val provider =
            when (condition) {
                NAMESPACE_UNMAPPED -> UNMAPPED
                NAMESPACE_DISPUTED -> DISPUTED
                else -> CORP
            }
        if (condition == CREDENTIAL_DUPLICATE) db.legacyUser("rival@example.test", CORP, SUBJECT)
        return db.legacyLink(db.businessHuman(), issuer(provider), SUBJECT, "ACTIVE")
    }

    private fun person(
        db: UpgradedInstallation,
        state: LossState,
    ): UUID {
        val email =
            when (state.condition) {
                ADDRESS_RESERVED, REPAIR_NAMES_ANOTHER_LOGIN -> "subject@keys.invalid"
                ADDRESS_UNREPRESENTABLE -> "missing-at-sign"
                ADDRESS_DUPLICATE -> "Subject@Example.test"
                else -> "subject@example.test"
            }
        if (state.condition == ADDRESS_DUPLICATE) db.legacyUser("subject@example.test", "local", "subject@example.test")
        if (state.condition == CREDENTIAL_DUPLICATE) db.legacyUser("rival@example.test", ALIAS, SUBJECT)
        if (state.kind == LOCAL) return db.legacyUser(email, "local", email)
        return when (state.condition) {
            NAMESPACE_UNMAPPED -> db.legacyUser(email, UNMAPPED, SUBJECT)
            NAMESPACE_DISPUTED -> db.legacyUser(email, DISPUTED, SUBJECT)
            CREDENTIAL_UNREPRESENTABLE -> db.legacyUser(email, CORP, "  ")
            else -> db.legacyUser(email, CORP, SUBJECT)
        }
    }

    /** The two conditions an operator's decision produces; the next pass judges them. */
    private fun decide(
        db: UpgradedInstallation,
        state: LossState,
        source: UUID,
    ) {
        when (state.condition) {
            REPAIR_NAMES_ANOTHER_LOGIN -> {
                db.runbook.decide {
                    address(source, "subject@example.test")
                    if (state.kind == LOCAL) {
                        stagedCredential(source, "local", BYSTANDER_LOGIN)
                    } else {
                        stagedCredential(source, CORP, "sub-bystander")
                    }
                    release("system_user", source)
                }
            }

            SOURCE_REMOVED -> {
                if (state.kind == LINK) {
                    db.jdbc.update("DELETE FROM business_auth.identity_links WHERE id = ?", source) shouldBe 1
                } else {
                    db.jdbc.update("DELETE FROM public.users WHERE id = ?", source) shouldBe 1
                    db.jdbc.update("DELETE FROM public.auth_identities WHERE local_account_id = ?", source) shouldBe 1
                }
                db.runbook.decide { release(state.kind.sourceKind, source, DirectoryRepairRunbook.SOURCE_REMOVED) }
            }

            else -> {}
        }
    }

    private companion object {
        const val CORP = "corp"
        const val ALIAS = "corp-oauth"
        const val UNMAPPED = "corp-unmapped"
        const val DISPUTED = "corp-disputed"
        const val SUBJECT = "sub-subject"
        const val BYSTANDER_LOGIN = "bystander.local@example.test"

        fun issuer(registration: String) = "https://$registration.example"
    }
}

internal val LossKind.sourceKind get() = if (this == LINK) "business_identity_link" else "system_user"

/**
 * The directory steps of one start in the order of `MetadataLoginGuard`: Business V2, the reconciliation, Business V3, the
 * reconciliation; with Business off the reconciliation alone. What stopped Business V3, or null.
 */
internal fun UpgradedInstallation.startDirectorySteps(business: Boolean): String? {
    if (!business) return null.also { reconcile() }
    migrateBusiness("2")
    reconcile()
    val stopped = runCatching { migrateBusiness("3") }.exceptionOrNull()
    if (stopped == null) reconcile()
    return stopped?.let { failure -> generateSequence(failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() } }
}
