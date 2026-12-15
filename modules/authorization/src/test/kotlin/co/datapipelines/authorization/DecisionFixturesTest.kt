package co.datapipelines.authorization

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DecisionFixturesTest {
    private val cases = ContractJson.fixture("cases.json")
    private val standalone = operations("standalone.json")
    private val business = operations("business.json")

    @Test
    fun `all wire examples conform to their versioned schemas`() {
        assertEquals(emptyList<Any>(), ContractJson.schema("fixtures.schema.json").validate(cases))
        val baseline = ContractJson.fixture("system-baseline.json")
        assertEquals(emptyList<Any>(), ContractJson.schema("baseline.schema.json").validate(baseline))
        assertEquals(1, cases.path("writer_contract_version").intValue())
        assertEquals(1, cases.path("schema_version").intValue())
    }

    @Test
    fun `decoded claims refuse legacy fields and null or widened tenant scope`() {
        val changes =
            mapOf<String, (ObjectNode) -> Unit>(
                "app_id" to { it.put("app_id", "retired") },
                "context_version" to { it.put("context_version", 1) },
                "permissions" to { it.putArray("permissions").add("record.read") },
                "tenant_id" to { it.putNull("tenant_id") },
                "business with tenant" to { it.put("scope", "business") },
                "audience list" to { it.putArray("aud").add("https://contract.example.test") },
            )
        val schema = ContractJson.schema("fixtures.schema.json")
        for ((name, change) in changes) {
            val modified = cases.deepCopy<JsonNode>()
            val browser = modified.path("cases").first { it.text("case_id") == "browser-record" }
            change(browser.path("claims").path("claims") as ObjectNode)
            assertTrue(schema.validate(modified).isNotEmpty(), name)
        }
    }

    @Test
    fun `each caller has a positive and negative result with matching safe evidence`() {
        val scenarios = cases.path("cases")
        assertEquals(8, scenarios.groupBy { it.text("caller_kind") }.size)
        for ((kind, group) in scenarios.groupBy { it.text("caller_kind") }) {
            assertEquals(setOf("allowed", "denied"), group.map { it.text("outcome") }.toSet(), kind)
        }
        scenarios.forEach(::assertDecision)
    }

    @Test
    fun `standalone has named System workloads and no Business entries or private hooks`() {
        assertTrue(standalone.keys.containsAll(setOf("dashboard.read", "promotion.receive", "schedule.dispatch", "maintenance.reconcile")))
        assertFalse(standalone.values.any { it.policy.kind == "business" || it.purpose.internalEdge != "none" })
        assertTrue(business.keys.containsAll(standalone.keys))
        assertTrue(business.getValue("business_auth/read_role_permissions").policy.channels == setOf("internal"))
        assertFalse(business.values.any { it.policy.kind == "business" && "agent" in it.policy.channels })
    }

    @Test
    fun `delegation and acting keep the verified caller and subject separately bound`() {
        val operation = business.getValue("record.read")
        val delegated = cases.path("cases").first { it.text("case_id") == "delegated-allowed" }
        val acting = cases.path("cases").first { it.text("case_id") == "acting-use" }
        val service = cases.path("cases").first { it.text("case_id") == "service-allowed" }
        val safeAuthFailure = DecisionOutcome.Denied(401, "application.invalid_token")
        val safeDenial = DecisionOutcome.Denied(403, "application.not_allowed")
        val delegatedRequest = request(delegated, operation)
        val actingRequest = request(acting, operation)
        val serviceRequest = request(service, operation)
        assertEquals(
            safeAuthFailure,
            DecisionContract.decide(operation, delegatedRequest.copy(identity = delegatedRequest.identity.copy(subjectId = null))),
        )
        assertEquals(
            safeAuthFailure,
            DecisionContract.decide(operation, actingRequest.copy(identity = actingRequest.identity.copy(callerId = "unbound"))),
        )
        assertEquals(
            safeDenial,
            DecisionContract.decide(operation, serviceRequest.copy(identity = serviceRequest.identity.copy(actorId = "borrowed"))),
        )
    }

    @Test
    fun `removing the test tool channel leaves the browser and service on the same operation and policy pins`() {
        val original = business.getValue("record.read")
        val enabled = original.copy(policy = original.policy.copy(channels = original.policy.channels + "agent"))
        val tool = cases.path("cases").first { it.text("case_id") == "same-version-test-tool" }
        val browser = cases.path("cases").first { it.text("case_id") == "browser-record" }
        val service = cases.path("cases").first { it.text("case_id") == "service-allowed" }
        assertEquals(original.pin, enabled.pin)
        assertEquals(original.policy.pin, enabled.policy.pin)
        assertEquals(original.policy.action, enabled.policy.action)
        assertEquals(DecisionOutcome.Allowed, DecisionContract.decide(enabled, request(tool, enabled)))
        assertEquals(DecisionOutcome.Denied(403, "application.not_allowed"), DecisionContract.decide(original, request(tool, original)))
        for (case in listOf(browser, service)) {
            assertEquals(DecisionOutcome.Allowed, DecisionContract.decide(original, request(case, original)))
        }
    }

    @Test
    fun `create clone import generated helper and pinned versions cannot omit or weaken policy`() {
        val underlying = business.getValue("record.read")
        for (origin in listOf("create", "clone", "import", "generated_helper", "pinned_version")) {
            val version = if (origin == "pinned_version") 2 else 1
            val operation = underlying.copy(pin = VersionPin(origin, version))
            assertEquals(listOf(origin), operationsWithoutPolicy(listOf(OperationRegistration(origin, null))), origin)
            val pinned = operationsWithoutPolicy(listOf(OperationRegistration(origin, underlying.policy.pin.id)))
            assertEquals(emptyList<String>(), pinned, origin)
            assertTrue(preservesUnderlyingPolicy(operation, underlying), origin)
            val public = operation.copy(policy = operation.policy.copy(callerKinds = setOf("anonymous")))
            assertFalse(preservesUnderlyingPolicy(public, underlying), origin)
            val changedAction = operation.copy(policy = operation.policy.copy(action = "record.write"))
            assertFalse(preservesUnderlyingPolicy(changedAction, underlying), origin)
        }
    }

    private fun assertDecision(case: JsonNode) {
        val key = case.text("case_id")
        val original = business.getValue(case.text("operation_id"))
        val operation =
            if (key == "same-version-test-tool") {
                original.copy(policy = original.policy.copy(channels = original.policy.channels + "agent"))
            } else {
                original
            }
        assertEquals(operation.policy.pin, VersionPin(case.text("policy_id"), case.path("policy_version").asInt()), key)
        val result = DecisionContract.decide(operation, request(case, operation))
        val audit = case.path("audit")
        val telemetry = case.path("telemetry")
        assertEquals(case.text("correlation_id"), audit.text("correlation_id"), key)
        assertEquals(case.text("decision_id"), audit.text("decision_id"), key)
        assertEquals(case.text("operation_id"), telemetry.text("operation_id"), key)
        assertEquals(case.text("outcome"), audit.text("outcome"), key)
        assertEquals(case.text("outcome"), telemetry.text("outcome"), key)
        assertEquals(case.path("status"), telemetry.path("status"), key)
        if (result is DecisionOutcome.Denied) {
            assertEquals(case.path("status").asInt(), result.status, key)
            assertEquals(case.text("denial_code"), result.code, key)
            assertTrue(case.path("output").isNull && !case.path("effect").asBoolean(), key)
        } else {
            assertEquals("allowed", case.text("outcome"), key)
            assertTrue(case.path("output").isObject, key)
        }
    }

    private fun request(
        case: JsonNode,
        operation: OperationContract,
    ) = DecisionRequest(
        operation = VersionPin(case.text("operation_id"), case.path("version").asInt()),
        resource =
            operation.resource.copy(
                pin = VersionPin(case.text("resource_id"), case.path("resource_version").asInt()),
                audience = case.path("verification").text("audience"),
            ),
        action = case.text("action"),
        purpose = case.text("purpose"),
        scope = AuthorityScope(case.text("scope"), case.nullable("workspace_id"), case.nullable("tenant_id")),
        identity = identity(case),
        evidence = evidence(case),
    )

    private fun identity(case: JsonNode): DecisionIdentity {
        val evidence = case.path("verification")
        return DecisionIdentity(
            callerKind = case.text("caller_kind"),
            callerId = case.nullable("caller_id"),
            subjectId = case.nullable("subject_id"),
            actorId = case.nullable("actor_id"),
            subjectActions = evidence.path("actions").map { it.asText() }.toSet(),
            actorEligible = evidence.path("actor_eligible").asBoolean(),
            channel = case.text("channel"),
            verified = evidence.path("verified").asBoolean(),
        )
    }

    private fun evidence(case: JsonNode): DecisionEvidence {
        val facts = case.path("verification")
        val presented = AuthorityRevisions(session = 1L, context = 2L, grant = 3L, policy = 4L)
        val current =
            when (facts.text("revisions")) {
                "session" -> presented.copy(session = 2L)
                "context" -> presented.copy(context = 3L)
                "grant" -> presented.copy(grant = 4L)
                "policy" -> presented.copy(policy = 5L)
                else -> presented
            }
        return DecisionEvidence(
            credentialRevisions = presented,
            currentRevisions = current,
            dependenciesAvailable = facts.path("available").asBoolean(),
            eligible = case.path("eligibility").asBoolean(),
            pageProof = facts.text("page_proof"),
            expiredResult = facts.path("expired").asBoolean(),
        )
    }

    private fun operations(file: String): Map<String, OperationContract> =
        ContractJson
            .fixture(file)
            .path("operations")
            .map(CatalogCodec::decode)
            .associateBy { it.pin.id }

    private fun JsonNode.text(field: String) = path(field).asText()

    private fun JsonNode.nullable(field: String) = path(field).takeIf(JsonNode::isTextual)?.asText()
}
