package co.datapipelines.integration

import co.datapipelines.application.oauth.IssuerKeyCommand
import co.datapipelines.application.oauth.IssuerKeyOutcome
import co.datapipelines.auth.oauth.OauthSide
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.jdbc.core.JdbcTemplate
import java.util.Base64
import java.util.UUID

/**
 * The System signing keys of a running pair (#1239 §A.1). They change only as the host command will change them: a command
 * accepted with fresh host evidence, and the recovery turn of a server that applies it.
 */
internal class OauthLiveKeys(
    private val pair: OauthLivePair,
    private val owner: JdbcTemplate,
) {
    fun rows(): Int = requireNotNull(owner.queryForObject("SELECT count(*) FROM public.oauth_signing_keys", Int::class.java))

    /** Puts a new signer in place of [kid], which keeps verifying what it signed. */
    fun rotate(kid: String) {
        val command = rotation(kid)
        submit(command)
        pair.one.recover()
        status(command).shouldBeInstanceOf<IssuerKeyOutcome.Applied>()
    }

    fun rotation(kid: String): IssuerKeyCommand =
        IssuerKeyCommand.Rotate(UUID.randomUUID(), pair.script.deployment, OauthSide.SYSTEM, kid, revision(kid), REASON)

    fun revocation(kid: String): IssuerKeyCommand =
        IssuerKeyCommand.Revoke(UUID.randomUUID(), pair.script.deployment, OauthSide.SYSTEM, kid, revision(kid), REASON)

    fun submit(command: IssuerKeyCommand): IssuerKeyOutcome =
        pair.one.runtime.issuerKeys
            .submit(command, pair.script.evidence.fresh(), UUID.randomUUID().toString())

    fun status(command: IssuerKeyCommand): IssuerKeyOutcome =
        pair.two.runtime.issuerKeys
            .status(command, pair.script.evidence.fresh())

    private fun revision(kid: String): Long =
        requireNotNull(owner.queryForObject("SELECT revision FROM public.oauth_signing_keys WHERE kid = ?", Long::class.java, kid))

    companion object {
        private const val REASON = "live_test"
        private val KID = Regex("\"kid\"\\s*:\\s*\"([^\"]+)\"")

        /** The key a resource token says it was signed with. */
        fun kidOf(token: String): String {
            val header = String(Base64.getUrlDecoder().decode(token.substringBefore('.')), Charsets.UTF_8)
            return requireNotNull(KID.find(header)) { "the token names no key" }.groupValues[1]
        }
    }
}
