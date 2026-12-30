package co.datapipelines.pages

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class LiveQueryValidatorTest {
    private val workspaceId = UUID.randomUUID().toString()
    private val shapeJson =
        """
        {
          "name":"StaffSummary",
          "fields":[
            {"id":"name","label":"Name","type":"STRING","nullable":false},
            {"id":"title","label":"Title","type":"STRING","nullable":false},
            {"id":"salary","label":"Salary","type":"BIGDECIMAL","nullable":true,"display":{"money":"local"},"display_scale":2},
            {"id":"currency","label":"Currency","type":"STRING","nullable":true},
            {"id":"row_pay","label":"Row Pay","type":"BIGDECIMAL","nullable":true,"display":{"row":"currency"},"display_scale":2}
          ],
          "projections":{"public":["name","title","salary","currency","row_pay"],"editor":["name","title","salary","currency","row_pay"]}
        }
        """.trimIndent().toByteArray()

    private val directoryJson =
        """
        {
          "name":"Directory",
          "site":"community",
          "route":"/directory",
          "title":"Directory",
          "metadata":{"description":"Staff","index":true},
          "layout":"single-column@1",
          "theme":{"preset":"light","accent":"ocean"},
          "access_policy":"public-directory",
          "slots":{"main":[{"id":"staff","component":"table@1","binding":"people",
            "props":{"caption":"Staff","columns":[
              {"field":"name","label":"Name"},
              {"field":"title","label":"Title"},
              {"field":"salary","label":"Salary"},
              {"field":"row_pay","label":"Row Pay"}
            ]}}]},
          "parameters":{
            "title_filter":{"from":"query","type":"STRING","label":"Job","nullable":true,"choices":["Engineer","Manager"]},
            "free_text":{"from":"query","type":"STRING","label":"Note","nullable":true},
            "active":{"from":"query","type":"BOOLEAN","label":"Active","nullable":true},
            "min_id":{"from":"query","type":"INTEGER","label":"Min ID","nullable":true}
          },
          "bindings":{"people":{
            "pipeline":"people/staff-directory@3",
            "shape":"StaffSummary@1/public",
            "cardinality":"many",
            "required":true,
            "inputs":{
              "job":{"parameter":"title_filter"},
              "note":{"parameter":"free_text"},
              "active":{"parameter":"active"},
              "min_id":{"parameter":"min_id"}
            },
            "fields":{"name":"display_name","title":"job_title","salary":"salary_amt","currency":"curr_code","row_pay":"row_amt"},
            "paging":{"size":20,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}
          }}
        }
        """.trimIndent().toByteArray()

    private fun compileDirectory(domesticCurrency: String? = null): CompileResult.Compiled {
        val presentation = PagesPresentations.productionDefault(domesticCurrency)
        val shapePin = DesignPin("shape", "StaffSummary", 1, true, "a".repeat(64))
        val pipePin = DesignPin("pipeline", "people/staff-directory", 3, true, "b".repeat(64))
        val resolver =
            object : DesignResolver {
                override fun shape(
                    workspaceId: String,
                    reference: ObjectReference,
                ) = ShapeResolution.Resolved(shapePin, shapeJson)

                override fun pipeline(
                    workspaceId: String,
                    reference: ObjectReference,
                ) = PipelineResolution.Resolved(pipePin)
            }
        val reader =
            object : SourceReader {
                override fun describe(request: DescribeRequest) =
                    DescribeOutcome.Described(
                        callerKind = CallerKind.SQL,
                        parameters =
                            listOf(
                                PipelineParameter("job", PagesType.STRING, true),
                                PipelineParameter("note", PagesType.STRING, true),
                                PipelineParameter("active", PagesType.BOOLEAN, true),
                                PipelineParameter("min_id", PagesType.INTEGER, true),
                                PipelineParameter("start_row", PagesType.INTEGER, false),
                                PipelineParameter("fetch_rows", PagesType.INTEGER, false),
                            ),
                        evidence = setOf("start_row", "fetch_rows"),
                        columns =
                            listOf(
                                ColumnFact("staff_id", PagesType.INTEGER, false),
                                ColumnFact("display_name", PagesType.STRING, false),
                                ColumnFact("job_title", PagesType.STRING, false),
                                ColumnFact("salary_amt", PagesType.BIGDECIMAL, true),
                                ColumnFact("curr_code", PagesType.STRING, true),
                                ColumnFact("row_amt", PagesType.BIGDECIMAL, true),
                            ),
                    )

                override fun read(request: ReadRequest) = error("not used")
            }
        val result =
            Pages.compiler().compile(
                directoryJson,
                CompileContext(
                    workspaceId = workspaceId,
                    kind = DesignKind.PAGE,
                    operation = DesignOperation.VALIDATE,
                    origin = BodyOrigin.SUBMITTED,
                    limits = DesignLimits(),
                    resolver = resolver,
                    reader = reader,
                    presentation = presentation,
                ),
            )
        assertTrue(result is CompileResult.Compiled)
        return result as CompileResult.Compiled
    }

    @Test
    fun `validates canonical choices, empty nullable controls, free empty string, paging controls, and rejects invalid inputs`() {
        val compiled = compileDirectory("USD")
        val unfiltered = LiveQueryValidator.validate(compiled, emptyMap()) as LiveQueryValidationResult.Valid
        assertEquals(null, unfiltered.parameters["title_filter"])
        assertEquals(emptyMap<String, Int>(), unfiltered.pages)

        val valid =
            LiveQueryValidator.validate(
                compiled,
                mapOf(
                    "title_filter" to listOf("Engineer"),
                    "free_text" to listOf(""),
                    "active" to listOf(""),
                    "min_id" to listOf("42"),
                    "p_people" to listOf("2"),
                ),
            ) as LiveQueryValidationResult.Valid
        assertEquals(PagesValue.Text("Engineer"), valid.parameters["title_filter"])
        assertEquals(PagesValue.Text(""), valid.parameters["free_text"])
        assertEquals(null, valid.parameters["active"])
        assertEquals(PagesValue.Integral(42L), valid.parameters["min_id"])
        assertEquals(2, valid.pages["people"])

        val badChoice =
            LiveQueryValidator.validate(compiled, mapOf("title_filter" to listOf("CEO"))) as LiveQueryValidationResult.Invalid
        assertEquals("title_filter", badChoice.field)
        assertEquals(PagesErrorCodes.PAGE_INVALID_REQUEST, badChoice.code)

        val repeated =
            LiveQueryValidator.validate(
                compiled,
                mapOf("title_filter" to listOf("Engineer", "Manager")),
            ) as LiveQueryValidationResult.Invalid
        assertEquals("title_filter", repeated.field)

        val undeclared =
            LiveQueryValidator.validate(compiled, mapOf("bogus" to listOf("x"))) as LiveQueryValidationResult.Invalid
        assertEquals("bogus", undeclared.field)

        val badPage =
            LiveQueryValidator.validate(compiled, mapOf("p_people" to listOf("1001"))) as LiveQueryValidationResult.Invalid
        assertEquals("p_people", badPage.field)
    }

    @Test
    fun `validateDisplayedDescriptors checks row-currency siblings even when domestic currency is unset`() {
        val compiled = compileDirectory(domesticCurrency = null)
        val binding = PagesSourceDescriptors.from(compiled)!!.pipelineBinding("people")!!
        val presentation = PagesPresentations.productionDefault(null)

        val validSchema =
            listOf(
                ColumnFact("display_name", PagesType.STRING, false),
                ColumnFact("job_title", PagesType.STRING, false),
                ColumnFact("salary_amt", PagesType.BIGDECIMAL, true),
                ColumnFact("curr_code", PagesType.STRING, true),
                ColumnFact("row_amt", PagesType.BIGDECIMAL, true),
            )
        val okForPrivateProbe =
            PagesSourceDescriptors.validateDisplayedDescriptors(
                binding,
                validSchema,
                presentation,
                allowUnconfiguredLocalCurrency = true,
            ) as DescriptorValidationResult.Valid
        assertEquals(true, okForPrivateProbe.unmetLocalCurrency)
        assertEquals(4, okForPrivateProbe.descriptorsChecked)

        val badSiblingSchema =
            listOf(
                ColumnFact("display_name", PagesType.STRING, false),
                ColumnFact("job_title", PagesType.STRING, false),
                ColumnFact("salary_amt", PagesType.BIGDECIMAL, true),
                ColumnFact("curr_code", PagesType.INTEGER, true),
                ColumnFact("row_amt", PagesType.BIGDECIMAL, true),
            )
        val mismatch =
            PagesSourceDescriptors.validateDisplayedDescriptors(
                binding,
                badSiblingSchema,
                presentation,
                allowUnconfiguredLocalCurrency = true,
            )
        assertTrue(mismatch is DescriptorValidationResult.SchemaMismatch)
    }

    @Test
    fun `Unicode code point order places U+E000 before U+10000`() {
        val e000 = PagesValue.Text("\uE000")
        val u10000 = PagesValue.Text(String(Character.toChars(0x10000)))
        val cmp = PagesSourceDescriptors.compareOrderTuples(listOf(PagesType.STRING), listOf(e000), listOf(u10000))
        assertTrue(cmp < 0)
    }

    @Test
    @Suppress("LongMethod")
    fun `ReleaseProbe validates all pageable bindings required inputs upfront before dispatching binding 1`() {
        val pageJson =
            """
            {
              "name":"TwoBindingsProbe",
              "site":"community",
              "route":"/two-probe",
              "title":"Two Probe",
              "metadata":{"description":"Probe","index":true},
              "layout":"single-column@1",
              "theme":{"preset":"light","accent":"ocean"},
              "access_policy":"public-directory",
              "slots":{"main":[
                {"id":"t1","component":"table@1","binding":"first_ok",
                  "props":{"caption":"First","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}},
                {"id":"t2","component":"table@1","binding":"second_missing_req",
                  "props":{"caption":"Second","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}}
              ]},
              "parameters":{"filter_q":{"from":"query","type":"STRING","label":"Filter","nullable":true}},
              "bindings":{
                "first_ok":{
                  "pipeline":"people/ok@1","shape":"StaffSummary@1/public","cardinality":"many","required":true,
                  "inputs":{},"fields":{"name":"display_name","title":"job_title","salary":"salary_amt","currency":"curr_code","row_pay":"row_amt"},
                  "paging":{"size":2,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}
                },
                "second_missing_req":{
                  "pipeline":"people/needs-req@1","shape":"StaffSummary@1/public","cardinality":"many","required":false,
                  "inputs":{"req_job":{"parameter":"filter_q"}},
                  "fields":{"name":"display_name","title":"job_title","salary":"salary_amt","currency":"curr_code","row_pay":"row_amt"},
                  "paging":{"size":2,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}
                }
              }
            }
            """.trimIndent().toByteArray()
        val shapePin = DesignPin("shape", "StaffSummary", 1, true, "a".repeat(64))
        val okPin = DesignPin("pipeline", "people/ok", 1, true, "b".repeat(64))
        val reqPin = DesignPin("pipeline", "people/needs-req", 1, true, "c".repeat(64))
        val resolver =
            object : DesignResolver {
                override fun shape(
                    workspaceId: String,
                    reference: ObjectReference,
                ) = ShapeResolution.Resolved(shapePin, shapeJson)

                override fun pipeline(
                    workspaceId: String,
                    reference: ObjectReference,
                ) = PipelineResolution.Resolved(if (reference.name == "people/ok") okPin else reqPin)
            }
        var readCalls = 0
        val reader =
            object : SourceReader {
                override fun describe(request: DescribeRequest): DescribeOutcome {
                    val params =
                        mutableListOf(
                            PipelineParameter("start_row", PagesType.INTEGER, false),
                            PipelineParameter("fetch_rows", PagesType.INTEGER, false),
                        )
                    if (request.pipeline.name == "people/needs-req") {
                        params += PipelineParameter("req_job", PagesType.STRING, nullable = false)
                    }
                    return DescribeOutcome.Described(
                        callerKind = CallerKind.SQL,
                        parameters = params,
                        evidence = setOf("start_row", "fetch_rows"),
                        columns =
                            listOf(
                                ColumnFact("staff_id", PagesType.INTEGER, false),
                                ColumnFact("display_name", PagesType.STRING, false),
                                ColumnFact("job_title", PagesType.STRING, false),
                                ColumnFact("salary_amt", PagesType.BIGDECIMAL, true),
                                ColumnFact("curr_code", PagesType.STRING, true),
                                ColumnFact("row_amt", PagesType.BIGDECIMAL, true),
                            ),
                    )
                }

                override fun read(request: ReadRequest): ReadOutcome {
                    readCalls++
                    error("Binding 1 must not dispatch when binding 2 lacks a required probe input")
                }
            }
        val compiled =
            Pages.compiler().compile(
                pageJson,
                CompileContext(
                    workspaceId = workspaceId,
                    kind = DesignKind.PAGE,
                    operation = DesignOperation.RELEASE,
                    origin = BodyOrigin.SUBMITTED,
                    limits = DesignLimits(),
                    resolver = resolver,
                    reader = reader,
                    presentation = PagesPresentations.productionDefault("USD"),
                ),
            ) as CompileResult.Compiled
        val refusal = ReleaseProbe(reader).check(workspaceId, compiled)
        assertEquals(ProbeRefusal(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, "second_missing_req"), refusal)
        assertEquals(0, readCalls)
    }
}
