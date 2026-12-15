package co.datapipelines.authorization

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

class CatalogValidatorTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `bundled standalone and Business projections validate with exact output`() {
        for (name in listOf("standalone.json", "business.json")) {
            val body = requireNotNull(ContractJson.resource(name))
            val count =
                ContractJson.mapper
                    .readTree(body)
                    .path("operations")
                    .size()
            assertEquals(Answer(0, "OK schema_version=1 writer_contract_version=1 operations=$count\n", ""), invoke(body), name)
        }
    }

    @Test
    fun `invalid projections return an exact first diagnostic without quoting content`() {
        val fixtures =
            mapOf(
                "missing-tool-policy" to "/operations/0/policy_id policy",
                "normalized-route-clash" to "/operations/1/route duplicate",
                "pre-role-misclassified" to "/operations/0/pre_role purpose",
                "resource-pin-missing" to "/operations/0/resource_version pin",
                "private-parent-version-missing" to "/operations/1/parent_version pin",
                "workspace-null" to "/operations/0/workspace_id scope",
                "workspace-missing" to "/operations/0/workspace_id scope",
                "workspace-populated" to "/operations/0/workspace_id scope",
                "public-policy-null" to "/operations/0/policy_id policy",
                "resource-null" to "/operations/0/resource_id pin",
                "unsupported-version" to "/schema_version version",
                "unsupported-writer-version" to "/writer_contract_version version",
                "remote-projection-reference" to "/operations/0/input_schema schema",
                "reserved-overlap" to "/operations/0/action policy",
            )
        for ((name, diagnostic) in fixtures) {
            assertEquals(Answer(1, "", "INVALID $diagnostic\n"), invoke(requireNotNull(ContractJson.resource("invalid/$name.json"))), name)
        }
    }

    @Test
    fun `empty malformed trailing and non UTF-8 documents fail closed`() {
        for (value in listOf("", " ", "{\"", "{} {}", "\uFEFF{}")) {
            assertEquals(Answer(1, "", "INVALID / json\n"), invoke(value))
        }
        assertEquals(Answer(1, "", "INVALID / duplicate\n"), invoke("""{"schema_version":1,"schema_version":2}"""))
        val path = Files.write(temporary.resolve("bytes.json"), byteArrayOf(0xc3.toByte(), 0x20))
        assertEquals(Answer(1, "", "INVALID / json\n"), run(arrayOf("--catalog", path.toString())))
    }

    @Test
    fun `bad arguments and unreadable input have usage exit code`() {
        val expected = Answer(2, "", "USAGE --catalog <file>\n")
        assertEquals(expected, run(emptyArray()))
        assertEquals(expected, run(arrayOf("--wrong", "catalog")))
        assertEquals(expected, run(arrayOf("--catalog", temporary.resolve("absent").toString())))
        assertEquals(expected, run(arrayOf("--catalog", temporary.toString())))
    }

    @Test
    fun `same path can have distinct methods and aliases cannot duplicate a normalized binding`() {
        val source = ContractJson.fixture("standalone.json").path("operations")[0]
        val first = CatalogCodec.decode(source)
        val otherMethod = first.copy(pin = VersionPin("record.write", 1), route = first.route.copy(method = "POST"))
        assertEquals(emptyList<ContractViolation>(), CatalogChecks.validate("standalone", listOf(first, otherMethod)))

        val firstTemplate = first.copy(route = first.route.copy(template = "/api/system/v1/demo/v1/{id:[0-9]{2}}/"))
        val aliasOwner =
            otherMethod.copy(route = OperationRoute("get", "/api/system/v1/demo/v1/other", listOf("/api/system/v1/demo/v1/{key}")))
        assertEquals(
            listOf(ContractViolation("/operations/1/aliases/0", "duplicate")),
            CatalogChecks.validate("standalone", listOf(firstTemplate, aliasOwner)),
            "dashboard.read and record.write alias",
        )
        assertNull(CatalogCodec.validate(ContractJson.fixture("standalone.json")))
    }

    @Test
    fun `Business publication uses its version and cannot claim a reserved category`() {
        val operations = ContractJson.fixture("business.json").path("operations").map(CatalogCodec::decode)
        val record = operations.first { it.pin.id == "record.read" }
        val templates =
            listOf(
                "/api/business/v1/records/v2/inspect",
                "/api/business/v1/records/inspect",
                "/api/business/v1/roles/v1/inspect",
            )
        for (template in templates) {
            val changed = record.copy(route = record.route.copy(template = template))
            assertEquals(
                listOf(ContractViolation("/operations/0/route", "purpose")),
                CatalogChecks.validate("business", listOf(changed)),
                template,
            )
        }
        val reader = operations.first { it.pin.id == "business_auth/read_role_permissions" }
        val broken = reader.copy(route = reader.route.copy(template = "wrong-registration"))
        val issues = CatalogChecks.validate("business", operations - reader + broken)
        assertEquals(listOf(ContractViolation("/operations/${operations.lastIndex}/route", "pin")), issues)
    }

    private fun invoke(body: String): Answer {
        val file = Files.writeString(temporary.resolve("catalog.json"), body)
        return run(arrayOf("--catalog", file.toString()))
    }

    private fun run(args: Array<String>): Answer {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = CatalogValidator.run(args, PrintStream(out, false, Charsets.UTF_8), PrintStream(err, false, Charsets.UTF_8))
        return Answer(exit, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private data class Answer(
        val exit: Int,
        val stdout: String,
        val stderr: String,
    )
}
