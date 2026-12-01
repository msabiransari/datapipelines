package co.datapipelines.mcp

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * REST is not the agent's surface (#164, the owner's ruling of 2026-10-02): an agent uses MCP for
 * everything, and the ONE REST call it makes by design is the visualization test screenshot upload,
 * credentialed by the single-use token `visualizations_test_submit` returns — never the API key.
 *
 * The served manual is where an agent would learn otherwise: a `curl` recipe with a key in a header,
 * a `Bearer` line, an `/api/v1/` path taught as a road. This guard reads the RENDERED set (narrative
 * and generated alike, the bytes the server serves — the [SkillHasNoDemoContentTest] posture) and
 * refuses any line that carries such a literal unless [ALLOWLIST] names it with the reason it is
 * there. A fifth recipe is red, naming the document and the line; an entry whose literal vanished is
 * red too (the presence floor), so the guard cannot pass on an empty or rewritten manual.
 */
class ServedManualRestSurfaceTest {
    private val docSet by lazy { DocSetTestSupport.renderedDocSet() }

    @Test
    fun `every REST or credential literal in the served manual is allowlisted with its reason`() {
        val docs = docSet.docs
        docs.size shouldBeGreaterThan MIN_DOCUMENTS // non-vacuity: the scan saw the real set

        val unexpected =
            docs.flatMap { doc ->
                doc.markdown.lines().mapIndexedNotNull { index, line ->
                    val found = SURFACE.findAll(residue(doc.name, line)).map { it.value }.toList()
                    if (found.isEmpty()) {
                        null
                    } else {
                        "${doc.name}.md:${index + 1}: ${found.joinToString()} — ${line.trim().take(MAX_QUOTE)}"
                    }
                }
            }

        withClue("a REST or credential literal outside the allowlist — an agent must be taught MCP, never a REST recipe") {
            unexpected.shouldBeEmpty()
        }
    }

    @Test
    fun `every allowlist entry is still present in its document - the guard cannot pass on an emptied manual`() {
        val byName = docSet.docs.associateBy { it.name }
        val missing =
            ALLOWLIST.filter { entry ->
                byName[entry.document]?.markdown?.let { entry.occurrence.containsMatchIn(it) } != true
            }
        withClue("an allowlisted literal vanished from its document: delete the entry or restore the sentence") {
            missing.map { "${it.document}.md: ${it.literal}" }.shouldBeEmpty()
        }
    }

    @Test
    fun `the allowlist states a reason for every entry and none repeats`() {
        ALLOWLIST.filter { it.why.isBlank() }.shouldBeEmpty()
        ALLOWLIST.map { it.document to it.literal }.let { it.size shouldBe it.toSet().size }
    }

    @Test
    fun `the pattern catches a key literal in any header spelling and leaves prose alone`() {
        val caught =
            listOf(
                "DP-API-Key: dpk_abc.def",
                "x-api-key: abc",
                "X-Api-Key=abc",
                "api_key=abc",
                "apikey: abc",
                "Authorization: bearer abc",
                "curl -s https://host/x",
                "CURL https://host/x",
                "dpk_DEMOPUBLIC42.SECRET",
                "GET /api/v1/executions/x",
                "POST /api/<anything>",
                "DP-Upload-Token: abc",
            )
        val ignored =
            listOf(
                "create the API key on the Keys page",
                "the /api-keys page lists them",
                "an API key is shown once",
                "the endpoint serves /api/finance/v1/revenue",
                "(`auth.api_key.invalid`)",
                "`api_key.create`, not yours",
            )
        assertEach(caught) { SURFACE.containsMatchIn(it) shouldBe true }
        assertEach(ignored) { SURFACE.containsMatchIn(it) shouldBe false }
    }

    /**
     * #1120 D8, r2 C5, r3 C5: the relay reference may name the key header and the four runtime route templates the host's
     * relay implements, and nothing else. Each allowance holds the WHOLE literal only, by [TOKEN_BEFORE] and
     * [TOKEN_AFTER]: a literal with any other neighbour is another token and stays refused. Every control goes through
     * [residue], the function the scan of the rendered set uses.
     */
    @Test
    fun `the relay reference's allowances admit the five whole literals and refuse every token that extends one`() {
        val relay = ALLOWLIST.filter { it.document == RELAY_DOC }
        relay.map { it.literal }.toSet() shouldBe RELAY_LITERALS
        relay.filterNot { it.wholeToken }.map { it.literal }.shouldBeEmpty()
        val refused =
            listOf(
                "`GET /api/v1/dashboards/{id}/runtime/configuration`",
                "`GET /api/v1/dashboards/{id}/runtime/config/raw`",
                "`POST /api/v1/dashboards/{id}/runtime/config:export`",
                "`POST /api/v1/dashboards/{id}/runtime/parameters/{name}`",
                "`POST /api/v1/dashboards/{id}/runtime/visualizations/{vid}`",
                "`POST /api/v1/dashboards/{id}/runtime/refreshes/{refresh}/abort-all`",
                "`GET /internal/api/v1/dashboards/{id}/runtime/config`",
                "send `X-DP-API-Key` upstream",
                "the relay serves `B/api/v1/dashboards/{id}/runtime/`",
                "GET /api/v1/dashboards/{id}/versions",
                "GET /api/v1/executions/{id}",
                "curl -H \"DP-API-Key: x\" https://dp.example/api/v1/dashboards/{id}/runtime/config",
                "Authorization: Bearer x",
                "x-api-key: abc",
            )
        assertEach(refused) { SURFACE.containsMatchIn(residue(RELAY_DOC, it)) shouldBe true }
        val admitted =
            listOf(
                "- R7: exactly these headers: `DP-API-Key`; `Accept`",
                "`GET /api/v1/dashboards/{id}/runtime/config`, `POST /api/v1/dashboards/{id}/runtime/parameters`,",
                "`POST /api/v1/dashboards/{id}/runtime/refreshes/{refresh}/abort`; `{id}`, `{refresh}` are UUID text",
            ) +
                RELAY_LITERALS.flatMap { literal ->
                    listOf(
                        "`$literal`",
                        "POST $literal here",
                        "the route is $literal",
                        "$literal; next",
                        "$literal, next",
                        "the route is $literal.",
                    )
                }
        assertEach(admitted) { SURFACE.containsMatchIn(residue(RELAY_DOC, it)) shouldBe false }
    }

    /**
     * #1120 r3 C5: the boundary is a list of what may stand beside a token, so no path character (RFC 3986 §3.3, plus the
     * `/ ? # { }` that delimit or template a path) and no header-name character (RFC 9110 §5.6.2) can be missing from
     * it. Every template continued or preceded by each path character, and the header name preceded by each header-name
     * character, is refused through [residue].
     */
    @Test
    fun `the relay reference's allowances refuse each path and header-name character beside a literal`() {
        val templates = RELAY_LITERALS.filter { it.startsWith("/") }
        templates.size shouldBe TEMPLATE_COUNT
        val refused =
            templates.flatMap { template ->
                PATH_CHARACTERS.flatMap { c -> listOf("$template${c}x", "x$c$template") }
            } +
                NAME_CHARACTERS.map { c -> "X$c$KEY_HEADER" } +
                listOf("${KEY_HEADER}_x", "$KEY_HEADER: x")
        assertEach(refused) { SURFACE.containsMatchIn(residue(RELAY_DOC, it)) shouldBe true }
    }

    /** What is left of [line] of [document] once that document's allowed occurrences are removed: the scan's one fold. */
    private fun residue(
        document: String,
        line: String,
    ): String = ALLOWLIST.filter { it.document == document }.fold(line) { rest, entry -> entry.occurrence.replace(rest, "") }

    private fun assertEach(
        samples: List<String>,
        check: (String) -> Unit,
    ) = assertSoftly { samples.forEach { sample -> withClue("sample: $sample") { check(sample) } } }

    /**
     * One allowlisted literal: the document that carries it, the text itself, and why an agent may read it. A
     * [wholeToken] entry admits the literal only where both neighbours are token boundaries ([TOKEN_BEFORE],
     * [TOKEN_AFTER]). Other entries admit any occurrence.
     */
    private data class Allowed(
        val document: String,
        val literal: String,
        val why: String,
        val wholeToken: Boolean = false,
    ) {
        /** The occurrences of [literal] this entry admits. */
        val occurrence: Regex =
            if (wholeToken) {
                Regex(TOKEN_BEFORE + Regex.escape(literal) + TOKEN_AFTER)
            } else {
                Regex(Regex.escape(literal))
            }
    }

    private companion object {
        const val MIN_DOCUMENTS = 15
        const val MAX_QUOTE = 90

        /** The agent's relay reference (#1120 D8). */
        const val RELAY_DOC = "dashboards-relay"

        /**
         * The token boundary before a whole literal: the start of the line, white space, or a backtick. Every other
         * neighbour continues the token. `*` and `_` are path and header-name characters, so emphasis marks beside a
         * literal are refused; the backtick is the one Markdown delimiter the reference uses there.
         */
        const val TOKEN_BEFORE = "(?<![^\\s`])"

        /**
         * The token boundary after a whole literal: the end of the line, white space, or a backtick; or one of `.`, `,`
         * and `;` that is itself followed by white space or the end of the line (a sentence's mark). Every other
         * neighbour continues the token.
         */
        const val TOKEN_AFTER = "(?=[\\s`]|[.,;](?:\\s|$)|$)"

        /** The key header's name, the one header literal the relay reference may carry. */
        const val KEY_HEADER = "DP-API-Key"

        /** The four R1 route templates among [RELAY_LITERALS]. */
        const val TEMPLATE_COUNT = 4

        /**
         * One of each kind of path character (RFC 3986 §3.3: a letter, a digit, `- . _ ~`, a percent escape's `%`,
         * `! $ & ' ( ) * + , ; =`, `:` and `@`) and the `/ ? # { }` that delimit or template a path.
         */
        val PATH_CHARACTERS = listOf("a", "Z", "0", "9") + "-._~%!$&'()*+,;=:@/?#{}".map { it.toString() }

        /** One of each kind of header-name character except the backtick (RFC 9110 §5.6.2's `tchar`). */
        val NAME_CHARACTERS = listOf("a", "Z", "0", "9") + "!#$%&'*+-.^_|~".map { it.toString() }

        /** The relay reference's whole allowance: the key header's name and the four complete R1 templates. */
        val RELAY_LITERALS =
            setOf(
                KEY_HEADER,
                "/api/v1/dashboards/{id}/runtime/config",
                "/api/v1/dashboards/{id}/runtime/parameters",
                "/api/v1/dashboards/{id}/runtime/visualizations",
                "/api/v1/dashboards/{id}/runtime/refreshes/{refresh}/abort",
            )

        /**
         * What teaches a REST call or a credential, case-insensitively: `curl`, an `Authorization: Bearer` line, a key
         * literal (`dpk_…`), an API-key header in any spelling (hyphenated or underscored, with or without a prefix —
         * never the prose words "API key", nor a dotted identifier such as `auth.api_key.invalid` or `api_key.create`),
         * the upload capability's header, and the REST path roots.
         */
        val SURFACE =
            Regex(
                "curl|bearer|dpk_|" +
                    "(?<![a-z0-9])(?<![a-z]\\.)(?:[a-z]+-)*api[-_]?key(?![a-z0-9-])(?!\\.[a-z])|" +
                    "dp-upload-token|/api/v1/|/api/<",
                RegexOption.IGNORE_CASE,
            )

        val ALLOWLIST =
            listOf(
                Allowed(
                    "datasources",
                    "DP-API-Key",
                    "how the agent's OWN client authenticates to /mcp — the MCP key's header, the one surface that key has",
                ),
                Allowed(
                    "datasources",
                    "Authorization: Bearer",
                    "the same key's second accepted header form on /mcp; the sentence says it works on /mcp and nowhere else",
                ),
                Allowed(
                    "datasources",
                    "dpk_<id>.<secret>",
                    "the key's placeholder shape, no value — the format the agent's client is configured with",
                ),
                Allowed(
                    "endpoints",
                    "curl -s http://localhost:8080/api/finance/v1/revenue/EMEA -H \"DP-API-Key: dpk_...\"",
                    "the APPLICATION's call with its own endpoint key, labelled as such in the sentence above it — never the agent's",
                ),
                Allowed(
                    "endpoints",
                    "POST /api/v1/endpoints/bindings  {\"api_key_id\": \"dpk_...\", \"path_prefix\": \"/finance/v1\", \"allow\": true}",
                    "#1111: the workspace ADMIN's one-time namespace opt-in, labelled as theirs in the sentence above it — no MCP " +
                        "tool writes it by design, so the agent can only say what to ask for",
                ),
                Allowed(
                    "core-error-codes",
                    "## Auth api_key",
                    "the generated error-code catalogue's group heading — the name of the auth.api_key family, not a recipe",
                ),
                Allowed(
                    "core-error-codes",
                    "§13#auth-api_key",
                    "the same group's anchor in the catalogue's source line — an error-code family name, not a recipe",
                ),
                Allowed(
                    "endpoints",
                    "/api/<category>/<version>/<path…>",
                    "the PUBLISHED endpoint's URL shape — what an application is given, explained so the agent can describe it",
                ),
                Allowed(
                    "endpoints-tools",
                    "/api/<category>/<version>/<path>",
                    "generated from the endpoints_create description: the URL the published endpoint is served at",
                ),
                Allowed(
                    "lake-tools",
                    "POST /api/v1/datasources/{name}/tables/import",
                    "generated from a shipped tool description: names the REST route the MCP tool mirrors; the tool is the surface",
                ),
                Allowed(
                    "lake-tools",
                    "POST /api/v1/datasources/{name}/tables:",
                    "generated from a shipped tool description: names the REST route the MCP tool mirrors; the tool is the surface",
                ),
                Allowed(
                    "lake-tools",
                    "DELETE /api/v1/datasources/{name}/tables/{namespace}/{table}",
                    "generated from a shipped tool description: names the REST route the MCP tool mirrors; the tool is the surface",
                ),
                Allowed(
                    "dashboards",
                    "/api/v1/visualizations|dashboards/import",
                    "names the import route as a workspace-admin verb the agent does not call, not a recipe",
                ),
                Allowed(
                    "dashboards",
                    "DP-Upload-Token",
                    "the header NAME of the single-use upload capability: the ONE REST call an agent makes, audited, never a key",
                ),
                Allowed(
                    "dashboards-errors",
                    "not accepted on API-key requests",
                    "the error reference quotes workspace.header_forbidden's wire sentence verbatim — a refusal read, no header to set",
                ),
                Allowed(
                    RELAY_DOC,
                    "DP-API-Key",
                    "a relay rule names the header the host's backend sends; the agent writes the code and never holds the key",
                    wholeToken = true,
                ),
                Allowed(
                    RELAY_DOC,
                    "/api/v1/dashboards/{id}/runtime/config",
                    "R1: the configuration read the host's relay implements and forwards — a route the host serves, not a call",
                    wholeToken = true,
                ),
                Allowed(
                    RELAY_DOC,
                    "/api/v1/dashboards/{id}/runtime/parameters",
                    "R1: the parameter evaluation the host's relay implements and forwards — a route the host serves, not a call",
                    wholeToken = true,
                ),
                Allowed(
                    RELAY_DOC,
                    "/api/v1/dashboards/{id}/runtime/visualizations",
                    "R1: the refresh stream the host's relay implements and forwards — a route the host serves, not a call",
                    wholeToken = true,
                ),
                Allowed(
                    RELAY_DOC,
                    "/api/v1/dashboards/{id}/runtime/refreshes/{refresh}/abort",
                    "R1: the refresh abort the host's relay implements and forwards — a route the host serves, not a call",
                    wholeToken = true,
                ),
            )
    }
}
