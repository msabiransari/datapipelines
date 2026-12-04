package com.example.dashboardrelay

import tools.jackson.databind.JsonNode

/**
 * The verdict of each of the checking tool's two rounds against this relay, from the tool's parsed JSON report: the
 * reasons the round is refused, empty when it passes. [RelayCheckIntegrationTest] judges the real rounds with it, and
 * [RelayCheckJudgeTest] feeds it reports of its own, so the judge is tested apart from the tool.
 *
 * Neither round can exit 0, by the tool's design: a full run always owes R9.connect-timer, which only the connect-limit
 * probe measures, and the probe run always reports that it stopped after the probe. So each round is read from the JSON.
 */
object RelayCheckJudge {
    const val CONNECT_TIMER = "R9.connect-timer"
    const val CONNECT_TIMER_OWED = "R9.connect-timer did not pass (UNVERIFIED) — a complete verdict requires it"
    const val PROBE_STOPPED = "the run stopped after the connect-deadline probe (--expect-pending-connect)"

    /** The end user's id (#1124): fixture-owned, so every report of the tool prints it, and only ever as MANUAL. */
    const val END_USER = "R7.end-user"

    /** R16 "at once": the relay closed the upstream within the tool's first bound, as a stack told of the departure does. */
    const val AT_ONCE = "at once"

    /** The subchecks round A requires to PASS by name: TLS, the departure, the stream's backpressure and the files' pause. */
    val ROUND_A_PASS =
        listOf("R9.tls", "R16", "R18.backpressure", "R18.ordered-completion", "R18.retained", "R18.release", "S5.pause-resume")

    /** One subcheck of the report: its id, status and text. */
    class Subcheck(
        val id: String,
        val status: String,
        val text: String?,
    )

    /**
     * Round A, the full profile: no FAIL; every subcheck PASS or MANUAL except R9.connect-timer, which is UNVERIFIED;
     * each of [ROUND_A_PASS] is PASS, R16 with the text exactly [AT_ONCE]; [END_USER] is MANUAL; the one incomplete
     * reason is the connect timer's; the exit code is 1.
     */
    fun roundA(report: JsonNode): List<String> {
        val subs = subchecks(report)
        val refused = mutableListOf<String>()
        subs.filter { it.status == "FAIL" }.forEach { refused += "${it.id} FAIL" }
        for (sub in subs) {
            val allowed = if (sub.id == CONNECT_TIMER) setOf("UNVERIFIED") else setOf("PASS", "MANUAL", "FAIL")
            if (sub.status !in allowed) refused += "${sub.id} is ${sub.status}"
        }
        if (subs.none { it.id == CONNECT_TIMER }) refused += "$CONNECT_TIMER is missing"
        for (id in ROUND_A_PASS) {
            val sub = subs.firstOrNull { it.id == id }
            if (sub?.status != "PASS") refused += "$id is ${sub?.status ?: "missing"}, not PASS"
        }
        val r16 = subs.firstOrNull { it.id == "R16" }
        if (r16 != null && r16.status == "PASS" && r16.text != AT_ONCE) refused += "R16 passed \"${r16.text}\", not \"$AT_ONCE\""
        refused += endUser(subs)
        refused += reasons(report, listOf(CONNECT_TIMER_OWED))
        return refused
    }

    /** Round B, the connect limit: R9.connect-timer PASS, [END_USER] MANUAL, no FAIL, the one probe reason, exit code 1. */
    fun roundB(report: JsonNode): List<String> {
        val subs = subchecks(report)
        val refused = mutableListOf<String>()
        subs.filter { it.status == "FAIL" }.forEach { refused += "${it.id} FAIL" }
        val timer = subs.firstOrNull { it.id == CONNECT_TIMER }
        if (timer?.status != "PASS") refused += "$CONNECT_TIMER is ${timer?.status ?: "missing"}, not PASS"
        refused += endUser(subs)
        refused += reasons(report, listOf(PROBE_STOPPED))
        return refused
    }

    fun subchecks(report: JsonNode): List<Subcheck> =
        report.get("rules").values().flatMap { rule ->
            rule.get("subchecks").values().map { Subcheck(it.get("id").stringValue(), it.get("status").stringValue(), it.get("text")?.stringValue()) }
        }

    /** Every report states the end user's obligation as MANUAL (#1124): a report without it, or with another status, is refused. */
    private fun endUser(subs: List<Subcheck>): List<String> {
        val row = subs.firstOrNull { it.id == END_USER }
        return if (row?.status == "MANUAL") emptyList() else listOf("$END_USER is ${row?.status ?: "missing"}, not MANUAL")
    }

    private fun reasons(
        report: JsonNode,
        expected: List<String>,
    ): List<String> {
        val refused = mutableListOf<String>()
        val reasons = report.get("incomplete_reasons").values().map { it.stringValue() }
        if (reasons != expected) refused += "incomplete_reasons are $reasons, expected $expected"
        val exit = report.get("exit_code")?.intValue()
        if (exit != 1) refused += "exit_code is $exit, expected 1"
        return refused
    }
}
