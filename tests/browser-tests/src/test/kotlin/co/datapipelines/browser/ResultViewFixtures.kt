package co.datapipelines.browser

import com.microsoft.playwright.Page
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import java.sql.DriverManager

/**
 * [ExecutionHistoryBrowserTest]'s published reads and the synthetic client that pages them (#1288). Seeding goes
 * through the product's own routes from inside the signed-in page, as in [PublishedMutationCaptureFixtures]; the client
 * is a script this class adds to that page, so every read is a real browser fetch with the caller's key alone.
 *
 * The reads: `orders` (240 rows, as slow as [delaySeconds] says) and `people`, the domain page — one transport row that
 * holds fifty people and the business cursor of the next fifty.
 */
class ResultViewFixtures(
    private val page: Page,
    private val suffix: String,
) {
    private val database = "view1288_$suffix"
    private val datasource = "view1288-$suffix"
    private val sourceUrl = SharedBrowserE2e.jdbcUrl.substringBefore("?").substringBeforeLast("/") + "/$database"
    private val root = "/view1288$suffix/v1"

    fun seed() {
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { c ->
            c.createStatement().use { it.execute("""CREATE DATABASE "$database"""") }
        }
        source("CREATE TABLE orders (id INTEGER PRIMARY KEY)")
        source("INSERT INTO orders SELECT g FROM generate_series(1, $ROWS) g")
        source("CREATE TABLE delay (seconds DOUBLE PRECISION NOT NULL)")
        source("INSERT INTO delay VALUES (0)")
        registerSource()
        val parameters = """{"after_id":{"type":"INTEGER","default":0},"n":{"type":"INTEGER","default":$ROWS}}"""
        publish(
            "orders",
            "SELECT o.id FROM orders o, (SELECT pg_sleep((SELECT seconds FROM delay))) s WHERE o.id > :after_id ORDER BY o.id LIMIT :n",
            parameters,
        )
        publish(
            "people",
            "SELECT string_agg(p.id::text, ',' ORDER BY p.id) AS people, max(p.id) AS next_cursor " +
                "FROM (SELECT id FROM orders WHERE id > :after_id ORDER BY id LIMIT 50) p WHERE :n > 0",
            parameters,
        )
    }

    /** Mints a key for every read here and gives the page the client that uses it. */
    fun openClient() {
        val minted = send("POST", "/api/v1/auth/api-keys", """{"name":"view1288-reader","kind":"endpoint","bindings":[]}""")
        val keyId = field(minted, "id")
        send("POST", "/api/v1/endpoints/bindings", """{"api_key_id":"$keyId","path_prefix":"$root","method":"GET"}""")
        page.evaluate(CLIENT, mapOf("key" to field(minted, "key"), "root" to "/api$root"))
    }

    /** Opens a view in the client: the original read with its typed inputs, then nothing until a page is shown. */
    fun open(
        read: String,
        inputs: Map<String, Int> = emptyMap(),
        continuation: Boolean = false,
    ): Map<String, Any?> =
        evaluate(
            "(a) => resultView.open(a.read, a.inputs, a.continuation)",
            mapOf("read" to read, "inputs" to inputs, "continuation" to continuation),
        )

    /** Shows one transport page of the open view; what the reader then sees, and the requests it took. */
    fun show(
        offset: Int,
        limit: Int,
    ): Map<String, Any?> = evaluate("(a) => resultView.show(a.offset, a.limit)", mapOf("offset" to offset, "limit" to limit))

    /** The client's own context moved on (another workspace, role or acting session) since the view was opened. */
    fun changeContext() {
        page.evaluate("() => { resultView.context += 1; }")
    }

    /** The content of [executionId] reaches its expiry: the binding says so and the bytes are gone. */
    fun expire(executionId: String) {
        metadata("UPDATE execution_result_references SET expires_at = now() - interval '1 second' WHERE execution_id = '$executionId'")
        val deleted =
            SharedBrowserE2e.redis.execInContainer("redis-cli", "DEL", "dp:result:$executionId:rows", "dp:result:$executionId:meta")
        withClue(deleted.stderr) { deleted.stdout.trim() shouldBe "2" }
    }

    /** Withdraws the key's grant: the scope both kinds of continuation were opened under is gone. */
    fun withdrawGrant() = metadata("DELETE FROM endpoint_key_bindings WHERE path_prefix = '$root'")

    fun delaySeconds(seconds: Int) = source("UPDATE delay SET seconds = $seconds")

    private fun registerSource() {
        val form =
            mapOf(
                "name" to datasource,
                "displayName" to "Result views",
                "dialect" to "POSTGRES",
                "jdbcUrl" to sourceUrl,
                "credentialKind" to "password",
                "username" to SharedBrowserE2e.username,
                "password" to SharedBrowserE2e.password,
                "description" to "#1288 browser source",
            ) + SharedBrowserE2e.SOURCE_DATASOURCE_POOL_FIELDS
        send("POST", "/partials/datasources", form = form)
    }

    private fun publish(
        read: String,
        sql: String,
        parameters: String,
    ) {
        val template = "test/view1288_${suffix}_$read.sql"
        val created =
            send(
                "POST",
                "/api/v1/templates",
                """{"id":"$template","dialect":"POSTGRES","display_name":"$read","description":"#1288 fixture","imports":[],""" +
                    """"body":"$sql"}""",
            )
        send("POST", "/api/v1/templates/release", """{"name":"$template"}""", ifMatch = field(created, "body_hash"))
        val pipeline = "test/view1288_${suffix}_$read"
        val node =
            """{"id":"read","description":"reads","type":"DQL","source":"$datasource","template":{"id":"$template","version":1},""" +
                """"output":{"target":"caller"},"depends_on":[]}"""
        val saved =
            send(
                "POST",
                "/api/v1/pipelines",
                """{"name":"$pipeline","display_name":"$read","description":"#1288 fixture","parameters":$parameters,"nodes":[$node]}""",
            )
        send("POST", "/api/v1/pipelines/${uuidOf(saved)}/release", ifMatch = field(saved, "body_hash"))
        val endpoint =
            uuidOf(
                send(
                    "POST",
                    "/api/v1/endpoints",
                    """{"path":"$root/$read","method":"GET","pipeline":"$pipeline","pipeline_version":1,"timeout_seconds":1}""",
                ),
            )
        val hash = field(send("GET", "/api/v1/endpoints/$endpoint/versions/1"), "body_hash")
        send("POST", "/api/v1/endpoints/$endpoint/release", ifMatch = hash)
    }

    private fun source(sql: String) = execute(sourceUrl, sql)

    private fun metadata(sql: String) = execute(SharedBrowserE2e.jdbcUrl, sql)

    private fun execute(
        url: String,
        sql: String,
    ) {
        DriverManager.getConnection(url, SharedBrowserE2e.username, SharedBrowserE2e.password).use { c ->
            c.createStatement().use { it.execute(sql) }
        }
    }

    private fun uuidOf(body: String): String =
        requireNotNull(Regex(""""id"\s*:\s*"([0-9a-f-]{36})"""").find(body)) { "no entity id in the answer" }.groupValues[1]

    private fun field(
        body: String,
        name: String,
    ): String = requireNotNull(Regex(""""$name"\s*:\s*"([^"]+)"""").find(body)) { "no $name in the answer" }.groupValues[1]

    @Suppress("UNCHECKED_CAST")
    private fun evaluate(
        script: String,
        argument: Map<String, Any?>,
    ): Map<String, Any?> = page.evaluate(script, argument) as Map<String, Any?>

    /** One seeding call from inside the signed-in page; it must succeed. */
    private fun send(
        method: String,
        url: String,
        body: String? = null,
        ifMatch: String? = null,
        form: Map<String, String>? = null,
    ): String {
        val answer =
            evaluate(
                """async (args) => {
                  const csrf = document.cookie.match(/(?:^|;\s*)dp_csrf=([^;]*)/);
                  const headers = {'DP-CSRF-Token': csrf ? decodeURIComponent(csrf[1]) : '',
                                   'Content-Type': args.form ? 'application/x-www-form-urlencoded' : 'application/json'};
                  if (args.ifMatch) headers['If-Match'] = args.ifMatch;
                  const payload = args.form ? new URLSearchParams(args.form) : args.body ?? undefined;
                  const res = await fetch(args.url, {method: args.method, credentials: 'same-origin', headers, body: payload});
                  return {status: res.status, body: await res.text()};
               }""",
                mapOf("method" to method, "url" to url, "body" to body, "ifMatch" to ifMatch, "form" to form),
            )
        val status = (answer["status"] as Number).toInt()
        // Never the body: the mint's answer carries a credential.
        withClue("$method $url") { (status in SUCCESSFUL) shouldBe true }
        return answer["body"] as String
    }

    private companion object {
        const val ROWS = 240
        val SUCCESSFUL = 200..299

        /**
         * The client contract of the published reads, as a page would write it. A view is one original read plus the
         * pages shown from its execution. An expired page is refreshed by asking the ORIGINAL question once more and
         * opening the same page of the new execution — and only then: never after a denial, when the client's context
         * moved on, or for a continuation of a business cursor. Nothing else here sends a request by itself.
         */
        val CLIENT =
            """
            (setup) => {
              const state = document.createElement('p');
              state.id = 'result-view-state';
              document.body.appendChild(state);
              const get = async (url) => {
                resultView.requests.push(url.replace(setup.root, ''));
                const res = await fetch(url, {credentials: 'omit', cache: 'no-store', headers: {'DP-API-Key': setup.key}});
                const text = await res.text();
                const json = text ? JSON.parse(text) : {};
                return {status: res.status, body: json, code: json.error ? json.error.code : null};
              };
              const ask = async (view) => {
                const query = new URLSearchParams(view.inputs).toString();
                const answer = await get(setup.root + '/' + view.read + (query ? '?' + query : ''));
                if (answer.status !== 200 && answer.status !== 202) return answer;
                const accepted = answer.status === 202;
                // A key pages its run under the path it called (rest-api 19.3), not under the framework's routes.
                const status = setup.root + '/' + view.read + '/executions/' + answer.body.execution_id;
                const run = {id: answer.body.execution_id, url: status + '/result', followed: accepted,
                             rows: answer.body.rows, hasMore: answer.body.has_more};
                while (accepted) {
                  const polled = await get(status);
                  const state = (polled.body.data || polled.body).status;
                  if (state === 'SUCCESS') break;
                  if (state !== 'RUNNING') return {status: polled.status, code: polled.code || state};
                  await new Promise((done) => setTimeout(done, 200));
                }
                return {status: 200, run};
              };
              const seen = (view, status, code) => ({
                status, code, execution: view.run ? view.run.id : null, followed: view.run ? view.run.followed : false,
                rows: view.run ? view.run.rows : null, hasMore: view.run ? view.run.hasMore : null,
                pages: view.pages, shown: view.shown, notice: state.textContent, requests: resultView.requests.splice(0)});
              window.resultView = {
                context: 1, requests: [], view: null,
                async open(read, inputs, continuation) {
                  const view = {read, inputs, continuation, context: resultView.context, pages: {}, shown: null, run: null};
                  resultView.view = view;
                  state.textContent = '';
                  const answer = await ask(view);
                  view.run = answer.run;
                  return seen(view, answer.status, answer.code);
                },
                async show(offset, limit) {
                  const view = resultView.view;
                  const read = () => get(view.run.url + '?offset=' + offset + '&limit=' + limit);
                  let answer = await read();
                  const expired = answer.status === 410 && answer.code === 'result.expired';
                  if (expired && !view.continuation && view.context === resultView.context) {
                    const again = await ask(view);
                    if (again.status !== 200) return seen(view, again.status, again.code);
                    view.run = again.run;
                    view.pages = {};
                    state.textContent = 'Refreshed';
                    answer = await read();
                  }
                  if (answer.status === 200) {
                    view.shown = answer.body.data.rows.map((row) => row[0]);
                    view.pages[offset] = view.shown.length;
                  }
                  return seen(view, answer.status, answer.code);
                },
              };
            }
            """.trimIndent()
    }
}
