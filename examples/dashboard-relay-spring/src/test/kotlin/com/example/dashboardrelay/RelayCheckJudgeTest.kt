package com.example.dashboardrelay

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * The judge of the checking tool's rounds ([RelayCheckJudge]), fed reports of its own: the shapes of the tool's real
 * reports (`relay-check/round-a-shape.json` and `round-b-shape.json`: the ids and statuses of a run against this relay,
 * R16's text, the incomplete reasons and the exit code), and each with one thing changed.
 */
class RelayCheckJudgeTest {
    private val json = JsonMapper.builder().build()

    private fun shape(name: String): JsonNode = json.readTree(javaClass.getResourceAsStream("/relay-check/$name-shape.json"))

    private fun subcheck(
        report: JsonNode,
        id: String,
    ): ObjectNode = report.get("rules").values().flatMap { it.get("subchecks").values() }.single { it.get("id").stringValue() == id } as ObjectNode

    @Test
    fun `round A of the real shape is accepted`() {
        assertThat(RelayCheckJudge.roundA(shape("round-a"))).isEmpty()
    }

    @Test
    fun `round A refuses R16's slower PASS, at the next writes, naming R16`() {
        val report = shape("round-a")
        subcheck(report, "R16").put("text", NEXT_WRITES)
        assertThat(RelayCheckJudge.roundA(report)).singleElement().asString().startsWith("R16 passed")
    }

    @Test
    fun `round A refuses a FAIL subcheck`() {
        val report = shape("round-a")
        subcheck(report, "R14.headers-first").put("status", "FAIL")
        assertThat(RelayCheckJudge.roundA(report)).contains("R14.headers-first FAIL")
    }

    @Test
    fun `round A refuses a second incomplete reason`() {
        val report = shape("round-a")
        (report.get("incomplete_reasons") as ArrayNode).add("R18.retained has no observation record to judge")
        assertThat(RelayCheckJudge.roundA(report)).singleElement().asString().startsWith("incomplete_reasons are")
    }

    @Test
    fun `round A refuses an UNVERIFIED subcheck other than the connect timer`() {
        val report = shape("round-a")
        subcheck(report, "R10.stream-idle").put("status", "UNVERIFIED")
        assertThat(RelayCheckJudge.roundA(report)).containsExactly("R10.stream-idle is UNVERIFIED")
    }

    @Test
    fun `round A refuses a SKIP and a connect timer that is not UNVERIFIED`() {
        val report = shape("round-a")
        subcheck(report, "S2.allowed-paths").put("status", "SKIP")
        subcheck(report, "R9.connect-timer").put("status", "PASS")
        assertThat(RelayCheckJudge.roundA(report)).containsExactlyInAnyOrder("S2.allowed-paths is SKIP", "R9.connect-timer is PASS")
    }

    @Test
    fun `round A refuses a named stream subcheck that is MANUAL, and an exit code other than 1`() {
        val report = shape("round-a")
        subcheck(report, "R18.retained").put("status", "MANUAL")
        (report as ObjectNode).put("exit_code", 0)
        assertThat(RelayCheckJudge.roundA(report)).containsExactlyInAnyOrder("R18.retained is MANUAL, not PASS", "exit_code is 0, expected 1")
    }

    @Test
    fun `round B of the real shape is accepted, and a connect timer that did not pass is refused`() {
        assertThat(RelayCheckJudge.roundB(shape("round-b"))).isEmpty()
        val report = shape("round-b")
        subcheck(report, "R9.connect-timer").put("status", "FAIL")
        assertThat(RelayCheckJudge.roundB(report)).containsExactly("R9.connect-timer FAIL", "R9.connect-timer is FAIL, not PASS")
    }

    @Test
    fun `round A refuses a report without the end user's MANUAL row, or with it at another status`() {
        assertThat(RelayCheckJudge.roundA(shape("round-a"))).isEmpty()
        val removed = shape("round-a")
        removeSubcheck(removed, "R7.end-user")
        assertThat(RelayCheckJudge.roundA(removed)).containsExactly("R7.end-user is missing, not MANUAL")
        val passed = shape("round-a")
        subcheck(passed, "R7.end-user").put("status", "PASS")
        assertThat(RelayCheckJudge.roundA(passed)).containsExactly("R7.end-user is PASS, not MANUAL")
    }

    @Test
    fun `round B refuses a report without the end user's MANUAL row, or with it at another status`() {
        assertThat(RelayCheckJudge.roundB(shape("round-b"))).isEmpty()
        val removed = shape("round-b")
        removeSubcheck(removed, "R7.end-user")
        assertThat(RelayCheckJudge.roundB(removed)).containsExactly("R7.end-user is missing, not MANUAL")
        val passed = shape("round-b")
        subcheck(passed, "R7.end-user").put("status", "PASS")
        assertThat(RelayCheckJudge.roundB(passed)).containsExactly("R7.end-user is PASS, not MANUAL")
    }

    private fun removeSubcheck(
        report: JsonNode,
        id: String,
    ) {
        val lists = report.get("rules").values().map { it.get("subchecks") as ArrayNode }
        val list = lists.single { subs -> subs.values().any { it.get("id").stringValue() == id } }
        list.remove(list.values().indexOfFirst { it.get("id").stringValue() == id })
    }

    private companion object {
        /** The tool's other passing text for R16 (examples/dashboard-relay-check/check.mjs). */
        const val NEXT_WRITES = "at the next writes: your stack is not told of a closed connection by itself; see the relay document"
    }
}
