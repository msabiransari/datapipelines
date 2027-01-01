package co.datapipelines.application.oauth

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.auth.oauth.SignInPin
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.authorization.SystemUseTarget
import co.datapipelines.authorization.WriteChannel
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/**
 * #1239 round 3: what the sign-in record proofs on [LocalSignInApps] ask of the two applications and read back from the
 * shared database: codes, grant verdicts at use, attempt states, a turn of the closure worker, and what a member signed in
 * without a code holds when a factor change ends it.
 */
internal class LocalSignInChecks(
    val apps: LocalSignInApps,
) {
    private val world = apps.world

    /**
     * What a member signed in without a code holds: a pending attempt, a live grant and its record, and by id every row that
     * record had then: the [spent] code, the [unspent] one, the one open [family] and its one live originating [authority].
     */
    inner class Holdings(
        val member: UUID,
        val record: UUID,
        val grant: String,
        val locator: String,
        val cookie: String,
    ) {
        val spent: UUID = only("oauth_codes", "CONSUMED")
        val unspent: UUID = only("oauth_codes", "ISSUED")
        val family: UUID = only("oauth_families", "OPEN")
        val authority: UUID = only("oauth_system_origin_authorities", "LIVE")

        private fun only(
            table: String,
            state: String,
        ): UUID =
            withClue("the one $state row of $table") {
                val ids =
                    world.owner.queryForList(
                        "SELECT id FROM public.$table WHERE ceremony_id = ? AND state = ?",
                        UUID::class.java,
                        record,
                        state,
                    )
                ids.size shouldBe 1
                requireNotNull(ids.single())
            }

        /** The rows of this record in [table], whichever they are now, each id with [columns]. */
        private fun rows(
            table: String,
            columns: String,
        ): Map<UUID, String> =
            world.owner
                .query(
                    "SELECT id, concat_ws(' ', $columns) FROM public.$table WHERE ceremony_id = ?",
                    { row, _ -> row.getObject(1, UUID::class.java) to row.getString(2) },
                    record,
                ).toMap()

        /**
         * Everything above is closed with [cause] (a reset or a replacement) by the factor change that retired [retired], under
         * the member's one settled receipt of that change, whose trigger is a factor reset either way. The rows are the very ones
         * [holdings] found, each with its own end: none is missing, none was spent instead, and the record gained no other. They
         * are read by the record, so a later sign-in is not counted.
         */
        fun ended(
            retired: Int,
            cause: String = "factor_reset",
        ) {
            apps.record(record).let {
                it["state"] shouldBe "CLOSED"
                it["close_cause"] shouldBe cause
            }
            attemptState(locator) shouldBe "REFUSED"
            withClue("the codes of the record") {
                rows("oauth_codes", "state") shouldBe mapOf(spent to "CONSUMED", unspent to "CLOSED")
            }
            withClue("the family of the record") {
                rows("oauth_families", "state, close_cause") shouldBe mapOf(family to "CLOSED factor_changed")
            }
            withClue("the originating authority of the record") {
                rows("oauth_system_origin_authorities", "state, end_cause") shouldBe mapOf(authority to "ENDED factor_changed")
            }
            receipts(member) shouldBe listOf("factor_reset $retired SETTLED")
        }
    }

    /** Signs [member] in without a code from a waiting request, which stays bound and pending, and takes a grant and a code. */
    fun holdings(member: UUID): Holdings {
        val waiting =
            apps.local.replica.backend
                .authorize(world.authorizeRequest(), null)
                .shouldBeInstanceOf<AuthorizeOutcome.LoginRequired>()
        val session = apps.local.signInWithoutCode(member, waiting.locator).shouldNotBeNull()
        val presented = apps.local.presented(session.jwt).shouldNotBeNull()
        val grant =
            world.bearer(
                apps.local.replica.backend
                    .token(world.codeRequest(code(apps.local, presented)), CORRELATION),
            )
        code(apps.local, presented)
        attemptState(waiting.locator) shouldBe "PENDING"
        return Holdings(member, presented.pin.ceremonyId, grant, waiting.locator, session.jwt)
    }

    /** Each receipt of [member]'s factor changes as `trigger retired-epoch state`. */
    fun receipts(member: UUID): List<String?> =
        world.owner.queryForList(
            "SELECT trigger_kind || ' ' || retired_factor_epoch || ' ' || state FROM public.oauth_revocations " +
                "WHERE subject_user_id = ? ORDER BY created_at",
            String::class.java,
            member,
        )

    /** Makes every waiting receipt of [member] due now, as its retry delay running out would. */
    fun due(member: UUID) {
        world.owner.update(
            "UPDATE public.oauth_revocations SET next_attempt_at = clock_timestamp() - INTERVAL '1 second', " +
                "lease_until = CASE WHEN lease_id IS NULL THEN NULL ELSE clock_timestamp() - INTERVAL '1 second' END " +
                "WHERE subject_user_id = ? AND state <> 'SETTLED'",
            member,
        )
    }

    /** One turn of the closure worker over the System receipts. */
    fun settle() {
        world.fixture.assembly
            .oauthMaintenance(listOf(OauthRevocationRepository(world.fixture.jdbc, OauthSide.SYSTEM)))
            .runOnce()
    }

    /** A member signed in with MFA at epoch 1, admitted by both applications: the untouched control of every cross-mode step. */
    inner class Sibling {
        val member: UUID = apps.member().also { apps.factor(it, epoch = 1) }
        private val signIn =
            PresentedSignIn(SignInPin(member, SharedPostgres.openSignIn(world.owner, member), 1), LoginMethod.PWD, null, null)
        val grant: String =
            world.bearer(
                apps.local.replica.backend
                    .token(world.codeRequest(code(apps.local, signIn)), CORRELATION),
            )

        fun admittedByBoth() =
            apps.both.forEach { withClue("sibling at ${it.mode}") { verify(it, grant).shouldBeInstanceOf<SystemGrantVerdict.Active>() } }
    }

    fun code(
        at: LocalSignInApps.App,
        signIn: PresentedSignIn,
    ): String =
        at.replica.backend
            .authorize(world.authorizeRequest(), signIn)
            .shouldBeInstanceOf<AuthorizeOutcome.Code>()
            .code

    fun grant(
        at: LocalSignInApps.App,
        signIn: PresentedSignIn,
    ): String = world.bearer(at.replica.backend.token(world.codeRequest(code(at, signIn)), CORRELATION))

    fun verify(
        at: LocalSignInApps.App,
        bearer: String,
    ): SystemGrantVerdict =
        SystemGrantVerification(at.replica.parts).verify(
            bearer,
            SystemOauthWorld.RESOURCE,
            SystemUseTarget(world.workspace, "dashboard-1", 1, WriteChannel.REST, "dashboard.op"),
            SystemOauthWorld.READ,
        )

    fun attemptState(locator: String): String? =
        world.owner
            .queryForList(
                "SELECT state FROM public.oauth_attempts WHERE locator_digest = ?",
                String::class.java,
                OpaqueSecrets.locatorDigest(locator),
            ).singleOrNull()

    companion object {
        const val CORRELATION = "local-sign-in"
    }
}
