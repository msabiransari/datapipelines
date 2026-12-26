package co.datapipelines.pages

import java.util.concurrent.atomic.AtomicInteger

/**
 * The Pages-only fixtures of #1347: a resolver over in-memory shapes and pipelines, a source reader whose describe
 * facts and read outcomes are set per case and which counts every call, and the bodies of behavior record §4.
 * P2 and P6 reuse them through the selectors named in the handback.
 */
object PagesFixtures {
    const val WORKSPACE: String = "ws-synthetic"

    val STAFF_SUMMARY: String =
        """
        {"name":"StaffSummary","fields":[
          {"id":"name","label":"الاسم","type":"STRING","nullable":false},
          {"id":"title","label":"المسمى","type":"STRING","nullable":false}],
         "projections":{"public":["name","title"],"editor":["name","title"]}}
        """.trimIndent()

    val FAQ_ENTRY: String =
        """
        {
          "name":"FaqEntry",
          "fields":[
            {"id":"question","label":"السؤال","type":"STRING","nullable":false,"max_length":200},
            {"id":"answer","label":"الإجابة","type":"STRING","nullable":false,"control":"multiline"},
            {"id":"editor_note","label":"ملاحظة المحرر","type":"STRING","nullable":true}
          ],
          "projections":{"public":["question","answer"],"editor":["question","answer","editor_note"]}
        }
        """.trimIndent()

    /** The Directory page of behavior record §4, verbatim. */
    val DIRECTORY: String =
        """
        {
          "name":"Directory","site":"community","route":"/directory","title":"دليل الموظفين",
          "metadata":{"description":"أسماء الموظفين ومسمياتهم الوظيفية","index":true},
          "logo":{"site_asset":"brand-logo","alt":"دليل المجتمع"},"layout":"single-column@1",
          "theme":{"preset":"light","accent":"ocean"},"access_policy":"public-directory",
          "slots":{"main":[{"id":"staff","component":"table@1","binding":"people",
            "props":{"caption":"الموظفون","columns":[{"field":"name","label":"الاسم"},{"field":"title","label":"المسمى"}]}}]},
          "parameters":{"title_filter":{"from":"query","type":"STRING","label":"المسمى الوظيفي","nullable":true,"choices":["مهندس","مدير"]}},
          "bindings":{"people":{"pipeline":"people/staff-directory@3","shape":"StaffSummary@1/public",
            "cardinality":"many","required":true,"inputs":{"job":{"parameter":"title_filter"}},"fields":{"name":"display_name","title":"job_title"},
            "paging":{"size":20,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}}},
          "demo":{"inputs":{"title_filter":"مهندس"},
            "rows":{"people":[{"name":"موظف تجريبي","title":"مهندس"}]}}
        }
        """.trimIndent()

    val DETAIL: String =
        """
        {
          "name":"StaffDetail","site":"community","route":"/directory/{person}","title":"Staff member",
          "metadata":{"description":"One staff member and the team","index":true},
          "layout":"single-column@1","theme":{"preset":"light","accent":"ocean"},"access_policy":"public-directory",
          "slots":{"main":[
            {"id":"card","component":"table@1","binding":"profile",
              "props":{"caption":"Profile","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}},
            {"id":"staff","component":"table@1","binding":"people",
              "props":{"caption":"Team","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}}]},
          "parameters":{
            "person":{"from":"path","type":"STRING","nullable":false},
            "title_filter":{"from":"query","type":"STRING","label":"Job title","nullable":true,"choices":["engineer","manager"]}},
          "bindings":{
            "profile":{"type":"staff","records":"StaffSummary@1/public","cardinality":"one","required":true,"slug_parameter":"person"},
            "people":{"pipeline":"people/staff-directory@3","shape":"StaffSummary@1/public",
              "cardinality":"many","required":true,"inputs":{"job":{"parameter":"title_filter"}},"fields":{"name":"display_name","title":"job_title"},
              "paging":{"size":20,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}}}
        }
        """.trimIndent()

    /** A static page: one heading, passive text and navigation, no bindings or parameters. */
    fun staticPage(
        route: String = "/about",
        extraMain: String = "",
    ): String =
        """
        {"name":"About","site":"community","route":"$route","title":"About us",
         "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[
           {"id":"intro","component":"heading@1","props":{"text":"Welcome"}},
           {"id":"body","component":"text@1","props":{"text":"Use {{ x }} and <b>literal</b>"}},
           {"id":"block","component":"passive-html@1","props":{"html":"<p>Read <a href=\"/faq\">the FAQ</a></p>"}},
           {"id":"nav","component":"navigation@1","props":{"links":[{"label":"Home","path":"/"}]}}$extraMain]},
         "parameters":{},"bindings":{}}
        """.trimIndent()

    fun bytes(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    fun pin(
        family: String,
        name: String,
        version: Int,
        released: Boolean = true,
    ) = DesignPin(family, name, version, released, "d".repeat(64))

    /** Resolves the shapes and pipelines it holds; [unavailable] makes every lookup a provider outage. */
    class Resolver(
        private val shapes: Map<String, Pair<String, Boolean>> =
            mapOf("StaffSummary@1" to (STAFF_SUMMARY to true), "FaqEntry@1" to (FAQ_ENTRY to true)),
        private val pipelines: Map<String, Boolean> = mapOf("people/staff-directory@3" to true),
        private val unavailable: Boolean = false,
    ) : DesignResolver {
        override fun shape(
            workspaceId: String,
            reference: ObjectReference,
        ): ShapeResolution {
            if (unavailable) return ShapeResolution.Unavailable
            val (body, released) = shapes["${reference.name}@${reference.version}"] ?: return ShapeResolution.NotFound
            return ShapeResolution.Resolved(pin("other", reference.name, reference.version, released), bytes(body))
        }

        override fun pipeline(
            workspaceId: String,
            reference: ObjectReference,
        ): PipelineResolution {
            if (unavailable) return PipelineResolution.Unavailable
            val released = pipelines["${reference.name}@${reference.version}"] ?: return PipelineResolution.NotFound
            return PipelineResolution.Resolved(pin("other", reference.name, reference.version, released))
        }
    }

    /** The Directory pipeline as SQL with both paging inputs read and a recorded caller output. */
    val DIRECTORY_FACTS: DescribeOutcome.Described =
        DescribeOutcome.Described(
            callerKind = CallerKind.SQL,
            parameters =
                listOf(
                    PipelineParameter("job", PagesType.STRING, nullable = true),
                    PipelineParameter("start_row", PagesType.INTEGER, nullable = false),
                    PipelineParameter("fetch_rows", PagesType.INTEGER, nullable = false),
                ),
            evidence = setOf("job", "start_row", "fetch_rows"),
            columns =
                listOf(
                    ColumnFact("staff_id", PagesType.INTEGER, nullable = false),
                    ColumnFact("display_name", PagesType.STRING, nullable = false),
                    ColumnFact("job_title", PagesType.STRING, nullable = false),
                ),
        )

    /** A source reader whose answers are fixed per case; it counts describes and executions (reads). */
    class Reader(
        var describeOutcome: DescribeOutcome = DIRECTORY_FACTS,
        var readOutcome: () -> ReadOutcome = { error("No read outcome for this case") },
    ) : SourceReader {
        val describes = AtomicInteger()
        val executions = AtomicInteger()

        override fun describe(request: DescribeRequest): DescribeOutcome {
            describes.incrementAndGet()
            return describeOutcome
        }

        override fun read(request: ReadRequest): ReadOutcome {
            executions.incrementAndGet()
            return readOutcome()
        }
    }

    fun context(
        operation: DesignOperation = DesignOperation.SAVE,
        origin: BodyOrigin = BodyOrigin.SUBMITTED,
        kind: DesignKind = DesignKind.PAGE,
        limits: DesignLimits = DesignLimits(),
        resolver: DesignResolver = Resolver(),
        reader: SourceReader = Reader(),
        presentation: PagesPresentation = PagesPresentations.productionDefault(null),
    ) = CompileContext(WORKSPACE, kind, operation, origin, limits, resolver, reader, presentation)
}
