package co.datapipelines.web.parity

import co.datapipelines.auth.PromotionProperties
import co.datapipelines.web.pipelines.PromotionService
import java.util.UUID

/**
 * A sending and a receiving server with one six-family workspace between them (#1290 A2). What each object is there for:
 *
 * - `lib`, `a`, `b`: two templates tied across releases (`b@2` imports `a@1` imports `b@1`), sent as one step;
 * - `shape`: a script template whose contract and tests are in its hash, and whose `implements` sidecar is not;
 * - `body`: a script template hashed over the exact text of its fixture; `fraction`: one whose fixture is written `3.10`, a
 *   spelling the wire's reader does not keep;
 * - `region`: a parameter set with a constant release and one whose selector runs on a datasource;
 * - `orders`: three releases, two pinned templates, a recorded `caller_output`; `renamed`: a release bearing another name;
 * - `unrunnable`: a set whose selector fails where it is received;
 * - `bars`, `scaled`, `board`: a chart, one that pins a script template, and a dashboard pinning a set, a pipeline and the
 *   chart; `people_board`: a dashboard with an end-user lookup, whose template it pins too;
 * - `own_orders`: a pipeline that reads the end user, the source of `people_board`;
 * - `GET` and `POST` of one path, and a route today's grammar refuses;
 * - `loop_a`/`loop_b`: two templates importing each other; `lake`: a pipeline reading a lake table.
 */
internal class ParityScene(
    legacy: Boolean = false,
) : AutoCloseable {
    private val receiver = ParityDeployment("uat", PromotionProperties(serverKey = KEY), authoring = false)
    val target = ParityTarget(legacy = legacy) { receiver }
    private val sender = ParityDeployment("dev", properties(target.url), authoring = true)

    val source: ParityDeployment get() = sender
    val destination: ParityDeployment get() = receiver
    val service: PromotionService get() = sender.bean()

    init {
        listOf(sender, receiver).forEach {
            val content = ParityContent(it)
            content.people()
            content.workspace(if (it === sender) SOURCE else TARGET, WORKSPACE)
            content.datasource(if (it === sender) SOURCE else TARGET)
        }
        templates(ParityContent(sender))
        artifacts(ParityContent(sender))
    }

    private fun templates(content: ParityContent) {
        content.template(SOURCE, "$ROOT/lib.ftl", 1, "<#macro noop></#macro>", library = true)
        content.template(SOURCE, "$ROOT/b.ftl", 1, "<#macro b></#macro>", library = true)
        content.template(SOURCE, "$ROOT/a.ftl", 1, "<#macro a></#macro>", library = true, imports = listOf("$ROOT/b.ftl" to 1))
        content.template(SOURCE, "$ROOT/b.ftl", 2, "<#macro b></#macro><#-- 2 -->", library = true, imports = listOf("$ROOT/a.ftl" to 1))
        content.template(SOURCE, "$ROOT/read.sql", 1, "SELECT 1 AS n", imports = listOf("$ROOT/lib.ftl" to 1))
        content.template(SOURCE, "$ROOT/read.sql", 2, "SELECT 2 AS n")
        content.template(
            SOURCE,
            "$ROOT/choices.sql",
            1,
            "SELECT v AS \"value\", d AS \"display_value\", FALSE AS \"is_default\" FROM regions ORDER BY 1",
        )
        content.template(
            SOURCE,
            "$ROOT/broken.sql",
            1,
            "SELECT nope AS \"value\", d AS \"display_value\", FALSE AS \"is_default\" FROM regions",
        )
        content.template(SOURCE, "$ROOT/shape.jsonata", 1, SHAPE_BODY, script = SHAPE)
        content.template(SOURCE, "$ROOT/body.jsonata", 1, BODY_KEYS, script = BODY)
        content.template(SOURCE, "$ROOT/fraction.jsonata", 1, SHAPE_BODY, script = shape("3.10"))
        content.template(SOURCE, "$ROOT/scaled.jsonata", 1, SCALED_BODY, script = SCALED)
        content.template(SOURCE, "$ROOT/match.sql", 1, "<#macro search>:search</#macro>", library = true)
        content.template(SOURCE, "$ROOT/people.sql", 1, PEOPLE, imports = listOf("$ROOT/match.sql" to 1))
        content.implementedFact(SOURCE, "$ROOT/shape.jsonata", 1)
        content.template(SOURCE, "$ROOT/loop_a.ftl", 1, "<#macro x></#macro>", library = true, imports = listOf("$ROOT/loop_b.ftl" to 1))
        content.template(SOURCE, "$ROOT/loop_b.ftl", 1, "<#macro y></#macro>", library = true, imports = listOf("$ROOT/loop_a.ftl" to 1))
    }

    private fun artifacts(content: ParityContent) {
        content.parameterSet(SOURCE, "$ROOT/region", 1, set(""""constants":[{"value":"EMEA","display_value":"EMEA","is_default":true}]"""))
        content.parameterSet(
            SOURCE,
            "$ROOT/region",
            2,
            set(""""template":{"id":"$ROOT/choices.sql","version":1},"datasource":"${ParityContent.DATASOURCE}""""),
        )
        content.parameterSet(
            SOURCE,
            "$ROOT/unrunnable",
            1,
            set(""""template":{"id":"$ROOT/broken.sql","version":1},"datasource":"${ParityContent.DATASOURCE}""""),
        )
        content.pipeline(SOURCE, "$ROOT/orders", 1, read("$ROOT/read.sql", 1), COLUMNS)
        content.pipeline(SOURCE, "$ROOT/orders", 2, read("$ROOT/read.sql", 1), COLUMNS)
        content.pipeline(SOURCE, "$ROOT/orders", 3, read("$ROOT/read.sql", 2), COLUMNS)
        content.pipeline(SOURCE, "$ROOT/own_orders", 1, read("$ROOT/read.sql", 1), COLUMNS, parameters = END_USER)
        content.pipeline(SOURCE, "$ROOT/renamed", 1, read("$ROOT/read.sql", 2), bodyName = "$ROOT/before")
        content.pipeline(SOURCE, "$ROOT/parent", 1, child("$ROOT/orders", 2))
        content.pipeline(SOURCE, "$ROOT/of_renamed", 1, child("$ROOT/renamed", 1))
        content.pipeline(SOURCE, "$ROOT/lake", 1, read("$ROOT/read.sql", 2))
        content.lakeReference(SOURCE, "$ROOT/lake", "$ROOT/read.sql")
        content.visualization(SOURCE, "$ROOT/bars", 1, CHART)
        content.visualization(SOURCE, "$ROOT/scaled", 1, SCALED_CHART)
        content.dashboard(SOURCE, "$ROOT/board", 1, BOARD)
        content.dashboard(SOURCE, "$ROOT/people_board", 1, PEOPLE_BOARD)
        content.endpoint(SOURCE, "GET" to "/parity/v1/orders", "$ROOT/orders")
        content.endpoint(SOURCE, "POST" to "/parity/v1/orders", "$ROOT/orders")
        content.endpoint(SOURCE, "GET" to "/legacy", "$ROOT/orders")
    }

    override fun close() {
        sender.close()
        target.close()
        receiver.close()
    }

    companion object {
        const val KEY = "parity-server-key-not-a-secret"
        const val WORKSPACE = "parity"
        const val ROOT = "test/parity"
        val SOURCE: UUID = UUID.fromString("00000000-0000-4000-8000-0000000000a1")
        val TARGET: UUID = UUID.fromString("00000000-0000-4000-8000-0000000000b2")

        fun properties(url: String) =
            PromotionProperties(target = PromotionProperties.Target(baseUrl = url, serverKey = KEY), inventoryCacheTtlSeconds = 3600)

        private const val COLUMNS = """[{"name":"month","type":"DATE"},{"name":"amount","type":"DECIMAL"}]"""

        fun read(
            template: String,
            version: Int,
        ) = """[{"id":"read","description":"","type":"DQL","source":"${ParityContent.DATASOURCE}",""" +
            """"template":{"id":"$template","version":$version},"output":{"target":"caller"},"depends_on":[]}]"""

        fun child(
            pipeline: String,
            version: Int,
        ) = """[{"id":"child","description":"","type":"PIPELINE","pipeline":{"name":"$pipeline","version":$version},""" +
            """"output":{"target":"tempdb","table":"stg_child"},"depends_on":[]}]"""

        fun set(source: String) =
            """{"display_name":"Region","description":"parity","parameters":[{"name":"region","label":"Region","type":"STRING",""" +
                """"kind":"SELECT","cardinality":"SINGLE","required":true,"source":{$source}}]}"""

        const val CHART =
            """{"display_name":"Bars","description":"parity","renderer":{"kind":"chart","version":"1"},
                "inputs":{"revenue":{"columns":[{"name":"month","type":"DATE","nullable":false},
                                                {"name":"amount","type":"DECIMAL","nullable":false}]}},
                "config":{"title":{"text":"Revenue"},"mark":{"type":"bar"},
                          "encoding":{"x":{"field":"month","type":"temporal","sort":"ascending"},
                                      "y":{"field":"amount","type":"quantitative","aggregate":"sum"}}},
                "bindings":{"amount":"amount","month":"month"},
                "tests":{"cases":[{"name":"one","fixtures":{"revenue":[{"month":"2026-01-01","amount":10.5}]},
                                   "assertions":[{"kind":"rendered"}]}]}}"""

        const val BOARD =
            """{"display_name":"Board","description":"parity","parameter_set":{"name":"$ROOT/region","version":1},
                "sources":[{"name":"rows","pipeline":{"name":"$ROOT/orders","version":1}}],
                "visualizations":[{"name":"chart","type":"visualization","visualization":{"name":"$ROOT/bars","version":1},
                                   "inputs":{"revenue":{"source":"rows"}}}],
                "layout":{"grid":[{"name":"chart","x":0,"y":0,"w":6,"h":4}]}}"""

        /** [CHART] over a script template's output, which the release pins. */
        private val SCALED_CHART =
            CHART
                .replace(
                    "\"config\":",
                    "\"transform\":{\"template\":{\"name\":\"$ROOT/scaled.jsonata\",\"version\":1}," +
                        "\"inputs\":{\"rows\":\"revenue\"}},\"config\":",
                )

        /** [BOARD] with a search for its end user, whose template it pins: the target prepares the lookup before it saves. */
        private val PEOPLE_BOARD =
            BOARD.replace("$ROOT/orders", "$ROOT/own_orders").dropLast(1) +
                ",\"end_user_lookup\":{\"template\":{\"id\":\"$ROOT/people.sql\",\"version\":1}," +
                "\"datasource\":\"${ParityContent.DATASOURCE}\"}}"
        private const val END_USER = """{"end_user_id":{"type":"STRING","required":true}}"""
        private const val PEOPLE =
            "SELECT v AS \"value\", d AS \"display_value\" FROM regions" +
                " WHERE <@lib.search/> IS NOT NULL ORDER BY v"
        private const val SCALED_BODY = """[ inputs.rows.{ "month": month, "amount": amount * 2 } ]"""
        private val SCALED =
            ParityContent.ScriptColumns(
                contract =
                    """{"mode":"table","inputs":{"rows":{"kind":"table","columns":[{"name":"month","type":"DATE"},
                       {"name":"amount","type":"DECIMAL","precision":12,"scale":2}]}},
                       "output":{"kind":"table","columns":[{"name":"month","type":"DATE"},
                       {"name":"amount","type":"DECIMAL","precision":12,"scale":2}]}}""",
                invariants = "[]",
                tests = """[{"name":"empty","input":{"inputs":{"rows":[]}},"expect":{"output":[]}}]""",
            )
        private const val BODY_KEYS = "\$join(\$keys(inputs.order), ',')"
        private const val SHAPE_BODY = """[ inputs.days.{ "day": day, "rainy": precipitation_mm >= 2.5 } ]"""
        private val SHAPE = shape("3.5")

        /** A body input: its fixture's member order and spelling are in the hash beside the ordinary value. */
        private val BODY =
            ParityContent.ScriptColumns(
                contract = """{"mode":"value","inputs":{"order":{"kind":"body"}},"output":{"kind":"value","type":"STRING"}}""",
                invariants = "[]",
                tests =
                    """[{"name":"order","input":{"inputs":{"order":{"zeta":0.5,"alpha":[3,2,1],"mid":{"z":1,"b":2.25}}}},
                         "expect":{"output":"zeta,alpha,mid"}}]""",
            )

        private fun shape(rain: String) =
            ParityContent.ScriptColumns(
                contract =
                    """{"mode":"table","inputs":{"days":{"kind":"table","columns":[{"name":"day","type":"STRING"},
                       {"name":"precipitation_mm","type":"DECIMAL","precision":6,"scale":2}]}},
                       "output":{"kind":"table","columns":[{"name":"day","type":"STRING"},{"name":"rainy","type":"BOOLEAN"}]}}""",
                invariants = "[]",
                tests =
                    """[{"name":"empty","input":{"inputs":{"days":[]}},"expect":{"output":[]}},
                        {"name":"wet","input":{"inputs":{"days":[{"day":"2026-01-02","precipitation_mm":$rain}]}},
                         "expect":{"output":[{"day":"2026-01-02","rainy":true}]}}]""",
            )
    }
}
