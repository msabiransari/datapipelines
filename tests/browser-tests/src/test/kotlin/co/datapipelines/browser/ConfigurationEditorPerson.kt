package co.datapipelines.browser

import com.microsoft.playwright.Page
import com.microsoft.playwright.options.Cookie
import java.util.UUID

/** One signed-in person in a browser of their own: where the sign-in landed, and the cookies it left, to be put back at will. */
internal class ConfigurationEditorPerson(
    val id: UUID,
    val page: Page,
) {
    val landing: String = page.url()
    private val session: List<Cookie> = page.context().cookies()

    /**
     * Puts the person's cookies in place, with [token] in place of their own session if one is given. A refused session loses
     * its cookie, so each probe calls this again. Nothing is cleared first: the open page may ask at any moment.
     */
    fun wears(token: String? = null) {
        val worn =
            session.map { own ->
                Cookie(own.name, if (token != null && own.name == SESSION) token else own.value)
                    .setDomain(own.domain)
                    .setPath(own.path)
                    .setHttpOnly(own.httpOnly)
                    .setSecure(own.secure)
                    .setSameSite(own.sameSite)
            }
        page.context().addCookies(worn)
    }

    fun leavesSession() = page.context().clearCookies()

    fun signedAgain(
        host: ConfigurationEditorHost,
        vararg claims: Pair<String, Any>,
    ): String = host.signedAgain(session.single { it.name == SESSION }.value, claims.toMap())

    companion object {
        const val SESSION = "dp_session"
    }
}
