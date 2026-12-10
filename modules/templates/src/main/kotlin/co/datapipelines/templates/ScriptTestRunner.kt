package co.datapipelines.templates

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.scripting.CanonicalJson
import co.datapipelines.scripting.CompiledScript
import co.datapipelines.scripting.ConsoleLine
import co.datapipelines.scripting.ConsoleSink
import co.datapipelines.scripting.EvaluationLimits
import co.datapipelines.scripting.GateRefusal
import co.datapipelines.scripting.ScriptEngine
import co.datapipelines.scripting.ScriptEvaluationPool
import co.datapipelines.scripting.ScriptLanguage
import co.datapipelines.scripting.ScriptingException
import co.datapipelines.scripting.TypeGate
import co.datapipelines.scripting.TypeGate.GateResult
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.body.StructuredBodyLimits
import java.time.Duration
import java.time.Instant

/**
 * The test runner and the single-case evaluator (transform-nodes design §8.1, §9.1): every
 * test case of a script template runs through the real engine under the version's limits
 * on the evaluation pool; its output passes the type gate against the contract (R1 rounding
 * included); the invariants run on it; the result is compared to `expect` after
 * canonicalisation (D-T12 — exact equality or a refusal code, no tolerances).
 *
 * [runSuite] is the save/release gate; [runCase] is the shape `templates_evaluate` and the
 * REST evaluate route share (record §9.1: the tool, the route and the test runner are one
 * service). Neither stages anything and neither touches the Context.
 *
 * The pool is a constructor parameter: evaluations never run on a request thread (record
 * §9.5). [evaluateTimeout] bounds one case/probe; [suiteTimeout] is one budget for the whole
 * suite (#770): it starts before the runner compiles, every pool call of the suite is clipped to
 * what remains, and a case finishing after it fails. [nanoClock] is the clock every deadline read
 * goes through (a test seam; production passes nothing).
 *
 * ## Body fixtures (#1038)
 *
 * A case that supplies the contract's `body` input is a body fixture. Its body is decoded from the
 * exact text [FixtureInputs] kept ([BodyFixtureReader]), by the same decoder rules and canonical byte
 * budget framework execute and `pipelines_execute` apply, so a duplicate member is refused and a
 * long fraction stays exact. Its outcome then follows the default diagnostics policy
 * ([BodyFixtureDiagnostics]): a refusal discloses its code and the safe detail keys and the
 * message is the code; console text is withheld line by line; the save- and release-time verdict
 * names the case and what went wrong, never an output, a value, an engine message or an author's
 * invariant text. Declared evaluation results — the output, the rejects and each invariant's
 * name and pass/fail verdict — are the caller's intended answer and stay. Cases without a body keep
 * every message they had.
 */
class ScriptTestRunner(
    private val engines: Map<ScriptLanguage, ScriptEngine>,
    private val pool: ScriptEvaluationPool,
    private val evaluateTimeout: Duration,
    private val suiteTimeout: Duration,
    private val maxInputRows: Long = 100_000,
    private val maxStringBytes: Long = 1_048_576,
    private val maxValueBytes: Long = 1_048_576,
    private val maxDepth: Int = 100,
    private val maxHeapBytes: Long? = null,
    private val maxStatements: Long? = null,
    private val maxResultBytes: Long? = null,
    private val maxInputBytes: Long? = null,
    /**
     * The shared request-body budget (`datapipelines.endpoints.body-max-bytes` / `body-max-depth`,
     * #1038) an authored `body` fixture must also fit: the same two numbers framework execute, MCP
     * and the published codec apply to a body on the wire, so a fixture the editor accepts is a
     * body the live surfaces accept. Placed before [nanoClock], the trailing function parameter.
     */
    private val bodyLimits: StructuredBodyLimits = StructuredBodyLimits(),
    private val nanoClock: () -> Long = System::nanoTime,
) {
    /** The one reading of an exact body fixture, over [bodyLimits]. */
    private val bodyFixtures = BodyFixtureReader(bodyLimits)

    /** One invariant's verdict on one evaluation (record §9.1's `{ name, passed, message }`). */
    data class InvariantVerdict(
        val name: String,
        val passed: Boolean,
        val message: String,
    )

    /** The result of one case or probe. */
    sealed interface RunOutcome {
        /** The run refused — the code the caller maps (engine, gate, input-check or pool refusal). */
        data class Refused(
            val code: String,
            val message: String,
            val console: List<ConsoleLine> = emptyList(),
            val details: Map<String, Any?> = emptyMap(),
        ) : RunOutcome

        /** The run evaluated, gated and checked. */
        data class Evaluated(
            val output: Any?,
            val rejects: List<Map<String, Any?>>,
            val invariants: List<InvariantVerdict>,
            val console: List<ConsoleLine> = emptyList(),
        ) : RunOutcome
    }

    private data class Gated(
        val output: Any?,
        val rejects: List<Map<String, Any?>>,
    )

    /** One case's evaluated input (the test-case object and its two halves). */
    private data class CaseContext(
        val input: ScriptTestInput,
        val rows: List<Map<String, Any?>>,
        val inputs: Map<String, Any?>,
    )

    /** A case's clock pin, parsed (record §2.2, v0.3.1): ISO-8601, or null (the clock builtins refuse). */
    fun caseNow(input: ScriptTestInput): Instant? =
        input.now?.let { raw ->
            runCatching { Instant.parse(raw) }.getOrNull()
        }

    /** The engine for a script type, or null where the type rule has already refused the save. */
    fun engineFor(type: TemplateType): ScriptEngine? =
        when (type) {
            TemplateType.JSONATA -> engines[ScriptLanguage.JSONATA]
            TemplateType.JAVASCRIPT -> engines[ScriptLanguage.JAVASCRIPT]
            else -> null
        }

    /**
     * Runs the template's whole suite (§8.1), in declaration order, and returns every
     * `template.test_failed` / `template.invariant_invalid` failure — empty when every case
     * holds. [suiteTimeout] is a hard budget D taken BEFORE the compiles (#770): each pool call is
     * clipped to what remains of it ([runCase]'s deadline), a clipped call that times out is the
     * suite failure (never the case's own `pipeline.script.timeout` expectation), and a case whose
     * work finishes after D fails as suite whatever its output — as does every later case, with no
     * pool call. The return can still trail D by one clipped slot wait, one abandonment grace and
     * the caller-thread work nothing interrupts (compiles, type gate, comparison).
     */
    fun runSuite(
        label: String,
        body: String,
        type: TemplateType,
        contract: ScriptContract,
        invariants: List<ScriptInvariant>,
        tests: List<ScriptTestCase>,
    ): List<TemplateValidationFailure> {
        val engine =
            engineFor(type) ?: return listOf(
                TemplateValidationFailure(
                    PipelineErrorCodes.Script.JS_UNAVAILABLE,
                    co.datapipelines.pipeline.JAVASCRIPT_UNAVAILABLE_MESSAGE,
                ),
            )
        val deadline = nanoClock() + suiteTimeout.toNanos()
        val script = engine.compile(body)
        val compiledInvariants = invariants.map { it to jsonata().compile(it.expr) }
        val failures = mutableListOf<TemplateValidationFailure>()
        tests.forEach { case ->
            if (nanoClock() > deadline) {
                failures += suiteTimedOut()
                return@forEach
            }
            val outcome =
                runCase("$label case '${case.name}'", engine, script, contract, compiledInvariants, case.input, deadlineNanos = deadline)
            val verdict =
                when {
                    outcome.isSuiteTimeout() -> {
                        listOf(suiteTimedOut())
                    }

                    BodyFixtureDiagnostics.isBodyCase(contract, case.input.inputs.orEmpty()) -> {
                        BodyFixtureDiagnostics.verdictOf(case, outcome)
                    }

                    else -> {
                        verdictOf(case, outcome)
                    }
                }
            // The completion check: work that finished after D never passes, whatever it produced.
            failures += if (nanoClock() > deadline) listOf(suiteTimedOut()) else verdict
        }
        return failures
    }

    private fun suiteTimedOut() =
        TemplateValidationFailure(
            code = PipelineErrorCodes.Template.TEST_FAILED,
            message = "The test suite did not finish within ${suiteTimeout.toSeconds()}s (suite-timeout-seconds).",
            details = mapOf("timeout" to SUITE, "suite_timeout_seconds" to suiteTimeout.toSeconds()),
        )

    private fun RunOutcome.isSuiteTimeout() = this is RunOutcome.Refused && details["timeout"] == SUITE

    /** One pool call's limits under the suite budget, and whether the clip is below [evaluateTimeout]. */
    private data class Clip(
        val limits: EvaluationLimits,
        val binding: Boolean,
    )

    /**
     * The limits for one pool call: unchanged with no deadline; null when less than
     * [MIN_REMAINING_NANOS] of the budget remains (no pool call is made); otherwise the wall
     * clock is `min(evaluateTimeout, D - now)`.
     */
    private fun clip(
        limits: EvaluationLimits,
        deadlineNanos: Long?,
    ): Clip? {
        if (deadlineNanos == null) return Clip(limits, binding = false)
        val remaining = deadlineNanos - nanoClock()
        return when {
            remaining < MIN_REMAINING_NANOS -> null
            remaining < evaluateTimeout.toNanos() -> Clip(limits.copy(wallClock = Duration.ofNanos(remaining)), binding = true)
            else -> Clip(limits, binding = false)
        }
    }

    /** The `timeout = suite` detail when a binding clip, not the script, is why the call timed out. */
    private fun suiteDetail(
        err: ScriptingException,
        clip: Clip,
    ): Map<String, Any?> = if (clip.binding && err.code == PipelineErrorCodes.Script.TIMEOUT) SUITE_DETAIL else emptyMap()

    private fun suiteSpent(label: String) =
        RunOutcome.Refused(PipelineErrorCodes.Script.TIMEOUT, "$label: the suite budget is spent", details = SUITE_DETAIL)

    /**
     * One case or probe (record §9.1): the §5.1 input check, one evaluation on the pool, the
     * §5.3 type gate, then every invariant over `{ rows, rejects, inputs }`. Invariants are
     * compiled by the caller — they do not vary per case. [now] is the production clock pin
     * (the execution's `current_timestamp`); a case's own `now` wins when present.
     * [deadlineNanos] is the suite's D on [nanoClock] (#770; null — `templates_evaluate`, the
     * editor's detail pass — leaves every limit as it is): each pool call is clipped to what
     * remains, none is made below [MIN_REMAINING_NANOS], and a clipped call's timeout is a
     * refusal carrying `details.timeout = suite`.
     *
     * A body fixture (the class KDoc) is decoded exactly first, and its outcome leaves bounded.
     */
    fun runCase(
        label: String,
        engine: ScriptEngine,
        script: CompiledScript,
        contract: ScriptContract,
        compiledInvariants: List<Pair<ScriptInvariant, CompiledScript>>,
        input: ScriptTestInput,
        now: Instant? = null,
        deadlineNanos: Long? = null,
        worker: (() -> AutoCloseable)? = null,
    ): RunOutcome {
        val outcome = runUnbounded(label, engine, script, contract, compiledInvariants, input, now, CaseRunControl(deadlineNanos, worker))
        return if (BodyFixtureDiagnostics.isBodyCase(contract, input.inputs.orEmpty())) BodyFixtureDiagnostics.bounded(outcome) else outcome
    }

    @Suppress("ReturnCount") // each §4.3/§5.1 guard is its own early refusal; the order is the contract
    private fun runUnbounded(
        label: String,
        engine: ScriptEngine,
        script: CompiledScript,
        contract: ScriptContract,
        compiledInvariants: List<Pair<ScriptInvariant, CompiledScript>>,
        input: ScriptTestInput,
        now: Instant? = null,
        control: CaseRunControl,
    ): RunOutcome {
        val rows = input.rows.orEmpty()
        val exact = bodyFixtures.resolve(contract, input.inputs.orEmpty())
        exact.refusal?.let { return it }
        val inputs = exact.inputs

        inputCaps(contract, rows, inputs)?.let { return it }

        // §5.1: rows and each table input against the contract's columns, value inputs against types.
        inputViolation(contract, rows, inputs)?.let { return it }

        val console = mutableListOf<ConsoleLine>()
        val limits =
            EvaluationLimits(
                wallClock = evaluateTimeout,
                maxDepth = maxDepth,
                now = caseNow(input) ?: now,
                maxHeapBytes = maxHeapBytes,
                maxStatements = maxStatements,
                maxResultBytes = maxResultBytes,
                maxInputBytes = maxInputBytes,
                console = ConsoleSink { console += it },
            )
        val case = CaseContext(input, rows, inputs)
        val evaluated = evaluateOnPool(label, engine, script, contract, case, limits, control)
        if (evaluated is RunOutcome.Refused) return evaluated.copy(console = console.toList())

        // Shape + gate the output (§5.3).
        val gated =
            when (val shaped = shapeAndGate(contract, (evaluated as RunOutcome.Evaluated).output)) {
                is RunOutcome.Refused -> return shaped.copy(console = console.toList())
                is Gated -> shaped
                else -> error("shapeAndGate returned ${shaped.javaClass}")
            }

        val verdicts = runInvariants(label, contract, compiledInvariants, gated, case, limits, control)
        if (verdicts is RunOutcome.Refused) return verdicts.copy(console = console.toList())
        return RunOutcome.Evaluated(gated.output, gated.rejects, (verdicts as RunOutcome.Evaluated).invariants, console.toList())
    }

    /** Caps BEFORE any evaluation (§4.3): the row batch, or any table input, above the row cap. */
    private fun inputCaps(
        contract: ScriptContract,
        rows: List<Map<String, Any?>>,
        inputs: Map<String, Any?>,
    ): RunOutcome.Refused? {
        val tableCounts =
            contract.inputs
                .filterValues { it is ScriptInput.Table }
                .keys
                .associateWith { name ->
                    when (contract.mode) {
                        ScriptMode.ROW -> rows.size.toLong()
                        else -> ((inputs[name] as? List<*>)?.size ?: 0).toLong()
                    }
                }
        if (rows.size.toLong() > maxInputRows || tableCounts.values.any { it > maxInputRows }) {
            return RunOutcome.Refused(
                PipelineErrorCodes.Script.INPUT_TOO_LARGE,
                "input exceeds max-input-rows ($maxInputRows): rows=${rows.size}, tables=$tableCounts",
            )
        }
        return null
    }

    /** The one engine evaluation on the pool — the input object is §3.2's, mirroring production (R2). */
    private fun evaluateOnPool(
        label: String,
        engine: ScriptEngine,
        script: CompiledScript,
        contract: ScriptContract,
        case: CaseContext,
        limits: EvaluationLimits,
        control: CaseRunControl,
    ): RunOutcome {
        val bodyClip = clip(limits, control.deadlineNanos) ?: return suiteSpent(label)
        val inputObject =
            buildMap<String, Any?> {
                if (contract.mode == ScriptMode.ROW) put("rows", case.rows)
                put("inputs", productionInputs(contract, case.rows, case.inputs))
                put("meta", case.input.meta ?: mapOf("node_id" to "test", "context_key" to null))
            }
        return try {
            val bodyLimits = bodyClip.limits
            val output = pool.run(bodyLimits, label) { control.run { engine.evaluate(script, inputObject, bodyLimits) } }
            RunOutcome.Evaluated(output, emptyList(), emptyList())
        } catch (err: ScriptingException) {
            RunOutcome.Refused(err.code, err.message ?: err.code, details = err.details + suiteDetail(err, bodyClip))
        }
    }

    /** Every invariant over `{ rows, rejects, inputs }` (§5.4; R2 — the table rides under its name). */
    private fun runInvariants(
        label: String,
        contract: ScriptContract,
        compiledInvariants: List<Pair<ScriptInvariant, CompiledScript>>,
        gated: Gated,
        case: CaseContext,
        limits: EvaluationLimits,
        control: CaseRunControl,
    ): RunOutcome {
        val invariantObject =
            mapOf(
                "rows" to gatedRows(gated.output, contract),
                "rejects" to gated.rejects,
                "inputs" to productionInputs(contract, case.rows, case.inputs),
            )
        val verdicts = mutableListOf<InvariantVerdict>()
        compiledInvariants.forEach { (invariant, compiled) ->
            val invariantLabel = "$label invariant '${invariant.name}'"
            val invariantClip = clip(limits, control.deadlineNanos) ?: return suiteSpent(invariantLabel)
            val verdict =
                try {
                    val invariantLimits = invariantClip.limits
                    evaluateInvariant(compiled, invariantObject, invariantLimits, invariantLabel, control)
                } catch (err: ScriptingException) {
                    return RunOutcome.Refused(
                        err.code,
                        "invariant '${invariant.name}': ${err.message ?: err.code}",
                        details = suiteDetail(err, invariantClip),
                    )
                }
            when (verdict) {
                is Boolean -> {
                    verdicts += InvariantVerdict(invariant.name, verdict, invariant.message)
                }

                else -> {
                    return RunOutcome.Refused(
                        PipelineErrorCodes.Template.INVARIANT_INVALID,
                        "invariant '${invariant.name}' produced ${CanonicalJson.write(verdict).bounded()} " +
                            "instead of a boolean",
                    )
                }
            }
        }
        return RunOutcome.Evaluated(null, emptyList(), verdicts)
    }

    /** The rows half of a gated table output (the invariants' `rows`). */
    private class CaseRunControl(
        val deadlineNanos: Long?,
        private val worker: (() -> AutoCloseable)?,
    ) {
        fun <T> run(block: () -> T): T = worker?.invoke().use { block() }
    }

    private fun evaluateInvariant(
        compiled: CompiledScript,
        input: Map<String, Any?>,
        limits: EvaluationLimits,
        label: String,
        control: CaseRunControl,
    ): Any? = pool.run(limits, label) { control.run { jsonata().evaluate(compiled, input, limits) } }

    private fun gatedRows(
        output: Any?,
        contract: ScriptContract,
    ): Any? =
        when {
            contract.output !is ScriptOutput.Table -> output
            contract.rejects -> (output as? Map<*, *>)?.get("rows")
            else -> output
        }

    /** The value inputs plus, for table/value modes the loaded tables and for row mode the batch under its contract name (R2). */
    private fun productionInputs(
        contract: ScriptContract,
        rows: List<Map<String, Any?>>,
        inputs: Map<String, Any?>,
    ): Map<String, Any?> =
        buildMap {
            putAll(inputs)
            if (contract.mode == ScriptMode.ROW) {
                contract.inputs
                    .filterValues { it is ScriptInput.Table }
                    .keys
                    .forEach { name -> put(name, rows) }
            }
        }

    /** The §5.1 check as a refusal, or null when every input fits. */
    @Suppress("UNCHECKED_CAST", "ReturnCount")
    // gateRow's Pass value is a LinkedHashMap by the gate's contract; every input's first
    // violation is its own early refusal.
    private fun inputViolation(
        contract: ScriptContract,
        rows: List<Map<String, Any?>>,
        inputs: Map<String, Any?>,
    ): RunOutcome.Refused? {
        if (contract.mode == ScriptMode.ROW) {
            val table =
                contract.inputs
                    .values
                    .filterIsInstance<ScriptInput.Table>()
                    .singleOrNull()
            if (table != null) {
                val gate = TypeGate.over(table.columns.toColumnSchemas(), maxStringBytes)
                rows.forEachIndexed { index, row ->
                    val verdict = gate.gateRow(row, index + 1)
                    if (verdict is GateResult.Refuse) {
                        return RunOutcome.Refused(
                            PipelineErrorCodes.Script.INPUT_CONTRACT_VIOLATION,
                            "row ${index + 1}: ${describe(verdict.refusal)}",
                        )
                    }
                }
            }
        }
        contract.inputs.forEach { (name, input) ->
            declaredInputViolation(contract.mode, name, input, inputs)?.let { return it }
        }
        return null
    }

    /** One declared input's first violation (a row-mode table rides `rows`, checked above), or null. */
    @Suppress("UNCHECKED_CAST", "ReturnCount")
    // gateRow's Pass value is a LinkedHashMap by the gate's contract; each violation is its own early refusal.
    private fun declaredInputViolation(
        mode: ScriptMode,
        name: String,
        input: ScriptInput,
        inputs: Map<String, Any?>,
    ): RunOutcome.Refused? {
        when (input) {
            is ScriptInput.Table -> {
                if (mode == ScriptMode.ROW) return null
                val gate = TypeGate.over(input.columns.toColumnSchemas(), maxStringBytes)
                val table = (inputs[name] as? List<*>) ?: emptyList<Any?>()
                table.forEachIndexed { index, entry ->
                    val map =
                        entry as? Map<String, Any?>
                            ?: return RunOutcome.Refused(
                                PipelineErrorCodes.Script.INPUT_CONTRACT_VIOLATION,
                                "input '$name' row ${index + 1}: not an object",
                            )
                    val verdict = gate.gateRow(map, index + 1)
                    if (verdict is GateResult.Refuse) {
                        return RunOutcome.Refused(
                            PipelineErrorCodes.Script.INPUT_CONTRACT_VIOLATION,
                            "input '$name' row ${index + 1}: ${describe(verdict.refusal)}",
                        )
                    }
                }
                return null
            }

            is ScriptInput.Body -> {
                // Absent stays absent (the transformer sees no key); a supplied body is an
                // object or an array of objects under the value byte cap (#1038).
                if (!inputs.containsKey(name)) return null
                val verdict = TypeGate.over(emptyList(), maxStringBytes).gateBody(inputs[name], maxValueBytes)
                (verdict as? GateResult.Refuse)?.let {
                    return RunOutcome.Refused(
                        PipelineErrorCodes.Script.INPUT_CONTRACT_VIOLATION,
                        "input '$name': ${describe(it.refusal)}",
                        details = mapOf("input" to name),
                    )
                }
                // The shared body policy (depth, then bytes), after the root shape: the bounded
                // reason word only, never a member name or value.
                return bodyLimits.refusalOf(inputs[name])?.let { bodyFixtures.refusal(name, it) }
            }

            is ScriptInput.Value -> {
                val column = ColumnSchema(name, input.type, input.precision, input.scale, nullable = false)
                val verdict = TypeGate.over(listOf(column), maxStringBytes).gateValue(inputs[name], column)
                return (verdict as? GateResult.Refuse)?.let {
                    RunOutcome.Refused(PipelineErrorCodes.Script.INPUT_CONTRACT_VIOLATION, "input '$name': ${describe(it.refusal)}")
                }
            }
        }
    }

    /** Shapes the engine result and gates it (§5.3) — the output (rows/value/object) and the rejects. */
    @Suppress("UNCHECKED_CAST") // gateRow's Pass value is a LinkedHashMap<String, Any?> by the gate's contract
    private fun shapeAndGate(
        contract: ScriptContract,
        evaluated: Any?,
    ): Any {
        when (val output = contract.output) {
            is ScriptOutput.Obj -> {
                return gateObjectOutput(evaluated)
            }

            is ScriptOutput.Value -> {
                return gateValueOutput(output, evaluated)
            }

            is ScriptOutput.Table -> {
                return gateTableOutput(contract, output, evaluated)
            }
        }
    }

    /** A table output: the rows (and rejects, when declared) shaped, then gated row by row (§5.3). */
    @Suppress("UNCHECKED_CAST", "ReturnCount")
    // gateRow's Pass value is a LinkedHashMap<String, Any?> by the gate's contract; the shape and
    // reject guards are each their own early refusal (§5.3's mix-shape rule).
    private fun gateTableOutput(
        contract: ScriptContract,
        output: ScriptOutput.Table,
        evaluated: Any?,
    ): Any {
        val (rawRows, rawRejects) =
            shapeRows(contract, evaluated)
                ?: return RunOutcome.Refused(
                    PipelineErrorCodes.Script.ROW_SHAPE_MISMATCH,
                    "the function's return does not match the declared output shape",
                )

        val gate = TypeGate.over(output.columns.toColumnSchemas(), maxStringBytes)
        val rowsOut = mutableListOf<Map<String, Any?>>()
        rawRows.forEachIndexed { index, entry ->
            val map =
                entry as? Map<String, Any?>
                    ?: return RunOutcome.Refused(PipelineErrorCodes.Script.ROW_SHAPE_MISMATCH, "row ${index + 1}: not an object")
            when (val verdict = gate.gateRow(map, index + 1)) {
                is GateResult.Refuse -> return refused(verdict.refusal)
                is GateResult.Pass -> rowsOut += verdict.value as Map<String, Any?>
            }
        }

        val rejectsOutcome = gateRejects(contract, output, rawRejects)
        if (rejectsOutcome is RunOutcome.Refused) return rejectsOutcome
        val gatedRejects = (rejectsOutcome as RunOutcome.Evaluated).rejects
        val outputValue: Any =
            if (contract.rejects) {
                mapOf("rows" to rowsOut, "rejects" to gatedRejects)
            } else {
                rowsOut
            }
        return Gated(outputValue, gatedRejects)
    }

    /** The `{ rows, rejects }` (or bare array) the function returned, as raw lists (§5.3's mix-shape rule). */
    @Suppress("ReturnCount") // a shape mismatch at any step is null; every other path returns
    private fun shapeRows(
        contract: ScriptContract,
        evaluated: Any?,
    ): Pair<List<*>, List<*>>? {
        if (!contract.rejects) {
            val rows = evaluated as? List<*> ?: return null
            return rows to emptyList<Any?>()
        }
        val asMap = evaluated as? Map<*, *> ?: return null
        val rows = asMap["rows"] as? List<*> ?: return null
        val rejects = asMap["rejects"] as? List<*> ?: return null
        return rows to rejects
    }

    /** The rejects half of a rejects contract, gated row by row with a non-empty reason (§5.3). */
    @Suppress("UNCHECKED_CAST", "ReturnCount")
    // gateRow's Pass value is a LinkedHashMap by the gate's contract; each reject's first
    // violation is its own early refusal.
    private fun gateRejects(
        contract: ScriptContract,
        output: ScriptOutput.Table,
        rawRejects: List<*>,
    ): RunOutcome {
        if (!contract.rejects) return RunOutcome.Evaluated(null, emptyList(), emptyList())
        val rejectColumns =
            when (contract.mode) {
                ScriptMode.ROW -> {
                    contract.inputs
                        .values
                        .filterIsInstance<ScriptInput.Table>()
                        .singleOrNull()
                        ?.columns
                }

                else -> {
                    output.columns
                }
            }.orEmpty()
        val rejectGate = TypeGate.over(rejectColumns.toColumnSchemas(), maxStringBytes)
        val rejectsOut = mutableListOf<Map<String, Any?>>()
        rawRejects.forEachIndexed { index, entry ->
            val map =
                entry as? Map<String, Any?>
                    ?: return RunOutcome.Refused(PipelineErrorCodes.Script.ROW_SHAPE_MISMATCH, "reject ${index + 1}: not an object")
            val reason = map["reason"] as? String
            if (reason.isNullOrBlank()) {
                return RunOutcome.Refused(
                    PipelineErrorCodes.Script.VALUE_TYPE_MISMATCH,
                    "reject ${index + 1}: 'reason' must be a non-empty string",
                )
            }
            val row =
                map["row"] as? Map<String, Any?>
                    ?: return RunOutcome.Refused(
                        PipelineErrorCodes.Script.ROW_SHAPE_MISMATCH,
                        "reject ${index + 1}: 'row' is not an object",
                    )
            val verdict = rejectGate.gateRow(row, index + 1)
            if (verdict is GateResult.Refuse) return refused(verdict.refusal)
            rejectsOut += mapOf("row" to (verdict as GateResult.Pass).value, "reason" to reason)
        }
        return RunOutcome.Evaluated(null, rejectsOut, emptyList())
    }

    /** An object output: the value must be a JSON object whose canonical form fits the byte cap (R4). */
    private fun gateObjectOutput(evaluated: Any?): Any =
        when (val verdict = TypeGate.over(emptyList(), maxStringBytes).gateObject(evaluated, maxValueBytes)) {
            is GateResult.Refuse -> refused(verdict.refusal)
            is GateResult.Pass -> Gated(verdict.value, emptyList())
        }

    /** A value output: the declared type through the gate, then the byte cap (§4.3). */
    private fun gateValueOutput(
        output: ScriptOutput.Value,
        evaluated: Any?,
    ): Any {
        val column = ColumnSchema("value", output.type, output.precision, output.scale, nullable = false)
        val gated =
            when (val verdict = TypeGate.over(listOf(column), maxStringBytes).gateValue(evaluated, column)) {
                is GateResult.Refuse -> return refused(verdict.refusal)
                is GateResult.Pass -> verdict.value
            }
        val bytes =
            CanonicalJson
                .write(gated)
                .toByteArray(Charsets.UTF_8)
                .size
                .toLong()
        if (bytes > maxValueBytes) {
            return RunOutcome.Refused(PipelineErrorCodes.Script.VALUE_TOO_LARGE, "value output is $bytes bytes (cap $maxValueBytes)")
        }
        return Gated(gated, emptyList())
    }

    /**
     * The save-time verdict for one case against its `expect` (D-T12): a refusal expectation
     * matches only that code (an unexpected success is a failure too); an output expectation
     * compares after canonicalisation, with the first difference's path and both sides bounded
     * to 2 000 chars in total. A non-boolean invariant is `invariant_invalid` naming the case;
     * a false one is `test_failed` naming the invariant.
     */
    private fun verdictOf(
        case: ScriptTestCase,
        outcome: RunOutcome,
    ): List<TemplateValidationFailure> {
        val refusal = case.expect.refusal
        if (refusal != null) {
            return when (outcome) {
                is RunOutcome.Refused -> {
                    if (outcome.code == refusal) {
                        emptyList()
                    } else {
                        listOf(
                            testFailed(
                                case.name,
                                "expected refusal '$refusal' but the run refused with '${outcome.code}' (${outcome.message.bounded()})",
                            ),
                        )
                    }
                }

                is RunOutcome.Evaluated -> {
                    listOf(
                        testFailed(
                            case.name,
                            "expected refusal '$refusal' but the run SUCCEEDED (output ${CanonicalJson.write(outcome.output).bounded()})",
                        ),
                    )
                }
            }
        }
        return when (outcome) {
            is RunOutcome.Refused -> unexpectedRefusal(case, outcome)
            is RunOutcome.Evaluated -> outputVerdict(case, outcome)
        }
    }

    /** An output-expected case whose run REFUSED — `invariant_invalid` keeps its own code. */
    private fun unexpectedRefusal(
        case: ScriptTestCase,
        outcome: RunOutcome.Refused,
    ): List<TemplateValidationFailure> {
        if (outcome.code == PipelineErrorCodes.Template.INVARIANT_INVALID) {
            return listOf(
                TemplateValidationFailure(
                    code = PipelineErrorCodes.Template.INVARIANT_INVALID,
                    message = "Test case '${case.name}': ${outcome.message}",
                    details = mapOf("case" to case.name, "message" to outcome.message.bounded()),
                ),
            )
        }
        return listOf(
            testFailed(
                case.name,
                "expected an output but the run refused with '${outcome.code}' (${outcome.message.bounded()})",
            ),
        )
    }

    /** The output-expected verdict: canonical equality (first difference's path), then invariants. */
    private fun outputVerdict(
        case: ScriptTestCase,
        outcome: RunOutcome.Evaluated,
    ): List<TemplateValidationFailure> {
        val expected = ScriptBlocks.mapper.convertValue(case.expect.output, Any::class.java)
        val diff = OutputDifference.first("$", expected, outcome.output)
        val invariantFailure =
            outcome.invariants.firstOrNull { !it.passed }?.let { invariant ->
                testFailed(case.name, "invariant '${invariant.name}' is false: ${invariant.message}", invariant.name)
            }
        return listOfNotNull(
            diff?.let { (path, expected, actual) ->
                testFailed(
                    case.name,
                    "output differs at $path — expected ${CanonicalJson.write(expected).bounded()}, " +
                        "actual ${CanonicalJson.write(actual).bounded()}",
                )
            },
            invariantFailure,
        )
    }

    private fun refused(refusal: GateRefusal): RunOutcome.Refused = RunOutcome.Refused(codeOf(refusal), describe(refusal))

    private fun codeOf(refusal: GateRefusal): String =
        when (refusal) {
            is GateRefusal.RowShapeMismatch -> PipelineErrorCodes.Script.ROW_SHAPE_MISMATCH
            is GateRefusal.ValueTypeMismatch -> PipelineErrorCodes.Script.VALUE_TYPE_MISMATCH
            is GateRefusal.PrecisionLost -> PipelineErrorCodes.Script.PRECISION_LOST
            is GateRefusal.ValueTooLarge -> PipelineErrorCodes.Script.VALUE_TOO_LARGE
        }

    private fun describe(refusal: GateRefusal): String =
        when (refusal) {
            is GateRefusal.RowShapeMismatch -> {
                "row ${refusal.row}: shape mismatch (missing ${refusal.missing}, extra ${refusal.extra})"
            }

            is GateRefusal.ValueTypeMismatch -> {
                "${refusal.column}: expected ${refusal.expected}, got ${refusal.actual}"
            }

            is GateRefusal.PrecisionLost -> {
                "${refusal.column}: ${refusal.detail}"
            }

            is GateRefusal.ValueTooLarge -> {
                "${refusal.column}: ${refusal.bytes} bytes above the cap"
            }
        }

    private fun jsonata(): ScriptEngine = engines.getValue(ScriptLanguage.JSONATA)

    private fun testFailed(
        caseName: String,
        assertion: String,
        invariant: String? = null,
    ) = TemplateValidationFailure(
        code = PipelineErrorCodes.Template.TEST_FAILED,
        message = "Test case '$caseName' failed: ${assertion.bounded()}",
        details =
            buildMap {
                put("case", caseName)
                put("assertion", assertion.bounded())
                invariant?.let { put("invariant", it) }
            },
    )

    private fun List<ContractColumn>.toColumnSchemas(): List<ColumnSchema> =
        map { ColumnSchema(it.name, it.type, it.precision, it.scale, nullable = it.nullable) }

    private fun String.bounded(): String = if (length <= MAX_DETAIL_CHARS) this else take(MAX_DETAIL_CHARS) + "…"

    companion object {
        /** The bounded-diff cap of record §8.1. */
        private const val MAX_DETAIL_CHARS = 2_000

        /** The `details.timeout` value of a suite-budget failure (#770). */
        private const val SUITE = "suite"
        private val SUITE_DETAIL: Map<String, Any?> = mapOf("timeout" to SUITE)

        /** Below one millisecond of budget no pool call is made (the pool counts its waits in ms). */
        private const val MIN_REMAINING_NANOS = 1_000_000L
    }
}
