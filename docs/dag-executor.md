# DAG Executor Specification

**Status:** v1.56 (revised — see Change Log)
**Owner:** datapipelines.co core
**Depends on:** [Pipeline Contract spec](pipeline-contract.md), [Templates spec](templates.md), [Datasources spec](datasources.md), [Staging spec](staging.md)
**Last updated:** 2026-12-21

---

## 1. Purpose

The Executor is the **runtime engine** that takes a validated Pipeline + input parameters and produces the result dataset. It is responsible for:

- Constructing an in-memory DAG from the Pipeline's `nodes` + `depends_on` declarations.
- Walking the DAG in dependency order, **parallelizing independent nodes** up to a configurable concurrency limit.
- For each node: rendering the template, executing SQL against the source (datasource or tempdb), dispatching on `type` (DQL/DML/DDL/PIPELINE) and `output.target` (tempdb/caller/datasource).
- Materializing the **caller node's** ResultSet into the Redis result store, and emitting `data_ready` from it ([REST API §7](rest-api.md#7-result-delivery)).
- Propagating failures fail-fast (no partial results in v1).
- Honouring cancellation — explicit `DELETE /executions/{id}`, client disconnect beyond grace, server shutdown (§8.3).
- Collecting per-node execution stats for the response.
- Cleaning up staging (tempdb) and connection resources when done.

This spec defines the data structures, algorithms, concurrency model, and lifecycle. It does **not** define the wire protocol (see [REST API spec](rest-api.md)) or the pipeline shape (see [Pipeline Contract](pipeline-contract.md)).

---

## 2. Design Principles

1. **No Guava, no JGraphT.** The DAG data structure is small enough to roll our own ~150-line Kotlin implementation. The hard part is the parallel executor — that's coroutines, not a graph library.
2. **Structured concurrency.** Use Kotlin `coroutineScope` + `async` + `Deferred` for dependency satisfaction. Every coroutine launched by an execution is a child of one `coroutineScope`, so failure or cancellation propagates automatically.
3. **Fail-fast.** Any node failure cancels all sibling/parent work and aborts the pipeline. No partial-result mode in v1 (deferred to v2 — see §13).
4. **Resource cleanup is guaranteed.** Staging instances, connection pool leases, file handles — all released in `finally` blocks or via coroutine cancellation handlers. A failed or cancelled execution never leaks.
5. **Observability built in.** Every node emits `node_started`, then exactly one of `node_completed` (success) or `node_failed` (failure). `node_completed` is **never** emitted for a failed node. Stats are collected unconditionally — successful, failed, and aborted executions all report stats.
6. **Idempotent within an execution.** A node executes at most once per execution (no retries in v1). Caller-side idempotency (via `Idempotency-Key` on the REST call) handles client retries.
7. **Cancellable at any point.** Every in-flight node registers its JDBC `Statement`; a cancellation request interrupts the statement and then cancels the coroutine, so a caller that leaves never keeps a source database busy (§8.3).

---

## 3. DAG Data Structure

A minimal `Dag<T>` implementation. Stored in the `graph` module (`modules/graph`) since #194 — moved byte-identical from `dag` and kept in the package `co.datapipelines.dag`, so the executor's imports did not change; the parameter engine builds its dependency graph with the same class ([Module Structure §5.17](module-structure.md#517-graph)).

### 3.1 Public API

```kotlin
package co.datapipelines.dag

class Dag<T> private constructor(
    private val nodes: Map<String, T>,
    private val dependencies: Map<String, Set<String>>
) {
    val nodeIds: Set<String> get() = nodes.keys
    fun node(id: String): T = nodes[id] ?: error("Unknown node id: $id")

    fun dependenciesOf(id: String): Set<String> = dependencies[id] ?: emptySet()
    fun dependentsOf(id: String): Set<String> =
        nodes.keys.filterTo(mutableSetOf()) { id in dependenciesOf(it) }

    fun topologicalOrder(): List<String>
    fun independentBatches(): List<Set<String>>   // diagnostic/UI only — see §3.3
    fun detectCycle(): List<String>?      // returns cycle path, or null if acyclic

    companion object {
        fun <T> build(block: DagBuilder<T>.() -> Unit): Dag<T>
    }
}

class DagBuilder<T> {
    fun addNode(id: String, value: T)
    fun addDependency(from: String, dependsOn: String)
    fun build(): Dag<T>     // throws on cycle, duplicate id, dangling dependency
}
```

**Two internal refinements in the shipped `Dag<T>` — the public surface above is unchanged.**

1. **The reverse-edge index is precomputed.** §3.2's `dependentsOf` scans every node on each call, which makes `topologicalOrder()` O(n²). The edge set is fixed at construction, so the implementation builds `dependents: Map<String, Set<String>>` once in the constructor and `dependentsOf(id)` is a lookup. Same semantics, linear walk. (`pipeline.validation.pipeline_too_large` caps a pipeline at 1000 nodes, so this is not load-bearing — it is simply free.)
2. **Cycle detection is an iterative three-colour DFS.** The algorithm is §3.2's exactly; the recursion is replaced by an explicit stack. The executor also builds DAGs from paths that never passed save-time validation (defence-in-depth checks), and a `StackOverflowError` is not a diagnosable failure mode.

Also note two shapes §3.2's sketches get wrong and the implementation does not: `dependenciesOf(id)` returns `emptySet()` for a node with no entry in the dependency map (the sketch's `dependencies[id]!!` was an NPE waiting for the first root node), and `DagBuilder.build()` runs `detectCycle()` itself — so an acyclic graph is a **construction invariant**, which is what actually satisfies §5.1 step 6 rather than a separate call the executor could forget.

### 3.2 Algorithms

**Topological sort (Kahn's algorithm):**

```kotlin
fun topologicalOrder(): List<String> {
    val inDegree = nodes.keys.associateWithTo(mutableMapOf()) { dependenciesOf(it).size }

    val queue: ArrayDeque<String> = ArrayDeque(inDegree.filter { it.value == 0 }.keys)
    val result = mutableListOf<String>()

    while (queue.isNotEmpty()) {
        val id = queue.removeFirst()
        result.add(id)
        dependentsOf(id).forEach { dep ->
            inDegree[dep] = inDegree[dep]!! - 1
            if (inDegree[dep] == 0) queue.add(dep)
        }
    }

    if (result.size != nodes.size) error("Cycle detected")
    return result
}
```

**Independent batches** (nodes that could run in parallel at each wave — **diagnostic/UI API, not used by the executor**; see §3.3):

```kotlin
fun independentBatches(): List<Set<String>> {
    val batches = mutableListOf<Set<String>>()
    val completed = mutableSetOf<String>()
    val remaining = nodes.keys.toMutableSet()

    while (remaining.isNotEmpty()) {
        val ready = remaining.filterTo(mutableSetOf()) { id ->
            dependenciesOf(id).all { it in completed }
        }
        if (ready.isEmpty()) error("Cycle detected among: $remaining")
        batches.add(ready)
        completed += ready
        remaining -= ready
    }
    return batches
}
```

**Cycle detection** (returns the offending path for diagnostics):

```kotlin
fun detectCycle(): List<String>? {
    val WHITE = 0; val GRAY = 1; val BLACK = 2
    val color = nodes.keys.associateWith { WHITE }.toMutableMap()
    val parent = mutableMapOf<String, String?>()
    var cycleStart: String? = null
    var cycleEnd: String? = null

    fun dfs(u: String): Boolean {
        color[u] = GRAY
        for (v in dependentsOf(u)) {
            when (color[v]) {
                GRAY -> { cycleStart = v; cycleEnd = u; return true }
                WHITE -> {
                    parent[v] = u
                    if (dfs(v)) return true
                }
            }
        }
        color[u] = BLACK
        return false
    }

    for (id in nodes.keys) if (color[id] == WHITE && dfs(id)) {
        // Reconstruct cycle path
        val path = mutableListOf<String>()
        var current: String? = cycleEnd
        while (current != null && current != cycleStart) {
            path.add(current)
            current = parent[current]
        }
        path.add(cycleStart!!)
        path.reverse()
        return path + cycleStart
    }
    return null
}
```

The whole class is ~150 lines. **No external dependencies.** Tested independently of the pipeline module.

### 3.3 API surface actually used by the executor

| Method | Used by the executor? | Purpose |
|---|---|---|
| `topologicalOrder()` | yes | Iteration order for scheduling node coroutines (§5.2) |
| `dependenciesOf(id)` / `node(id)` / `nodeIds` | yes | Dependency wiring and lookup |
| `detectCycle()` | yes | Defence-in-depth check at execution start (write-time validation is the primary guard) |
| `independentBatches()` | **no** | **Diagnostic/UI API only.** The executor does not schedule in waves — it starts every node coroutine up front and lets each await its own dependencies, which is strictly more parallel than wave scheduling. `independentBatches()` exists for the pipeline editor's layer layout and for `EXPLAIN`-style diagnostics. It is still unit-tested (§14), but no executor path calls it. |

---

## 4. Executor-Facing Model

Internal node representation (separate from the wire `Node` in [Pipeline Contract §4](pipeline-contract.md#4-node-schema)):

```kotlin
data class ExecutableNode(
    val id: String,
    val description: String,
    val type: NodeType,
    val source: NodeSource,
    val template: TemplateRef,
    val output: NodeOutput?,            // DQL: always non-null (omitted → Caller, resolved at deserialization); null for DML/DDL
    val dependsOn: Set<String>
)

enum class NodeType { DQL, DML, DDL, PIPELINE }   // PIPELINE: runs a pinned child pipeline (§6.6)
// future: EXPRESSION, HTTP

sealed interface NodeSource {
    data class Datasource(val name: String) : NodeSource
    data object Tempdb : NodeSource          // maps to "tempdb" literal in pipeline JSON
}

sealed interface NodeOutput {
    data class Tempdb(val table: String) : NodeOutput
    data object Caller : NodeOutput           // the caller node — result materialized to the Redis result store
    data class Datasource(
        val datasource: String,
        val table: String,
        val mode: WriteMode                   // REPLACE or APPEND
    ) : NodeOutput
}

enum class WriteMode { REPLACE, APPEND }

data class TemplateRef(val id: String, val version: Int)
```

See [Enums §2–4](enums.md#2-nodetype--pipeline-node-sql-category) for the canonical value lists.

Conversion: `Pipeline.nodes` → `List<ExecutableNode>` is mechanical. Validated upfront (datasource names resolve, templates exist, output block presence matches type).

### 4.1 Caller-node resolution

There is no terminal-node auto-detection and no `terminal_node_id` field. Per [Pipeline Contract §9](pipeline-contract.md#9-the-caller-node-result-node):

1. A DQL node with **no `output` block** deserializes to `NodeOutput.Caller`. The default is applied **at deserialization time**, so by the time the executor sees an `ExecutableNode`, every DQL node has a concrete `NodeOutput` and the executor never re-derives a default.
2. The **caller node** is simply the node whose `output` is `NodeOutput.Caller`. At most one exists per pipeline (`pipeline.validation.multiple_caller_nodes`, enforced at save time).
3. **Zero caller nodes is legal.** A pure write-back/ETL pipeline emits `pipeline_completed` with stats and **no `data_ready` event**.

The executor asserts **nothing** about DAG position: the caller node may be a sink or sit mid-DAG, and the presence of other sinks (write-back or DML side-effect nodes) is not an error. The executor's only caller-related behaviour is: *if* a node with `NodeOutput.Caller` exists, materialize its ResultSet (§6.4.2) and emit `data_ready`; otherwise skip that step.

---

## 5. Execution Lifecycle

### 5.1 High-level flow

```
1. Receive ExecuteRequest(pipeline, parameters, idempotencyKey?, resultTtlSeconds?)
2. Acquire execution slot (per-user + global semaphores; reject with
   pipeline.execution.concurrency_limit if at limit)
3. Generate execution_id (UUID)
   -------- pre-stream: no events have been emitted yet --------
4. Build DAG from pipeline.nodes and resolve the caller node — the single node with
   output = NodeOutput.Caller, or none (§4.1; no topology inspection — zero caller nodes
   is legal). The acyclicity check §5.1 asks for is performed by DagBuilder.build()
   itself (§3.1), so it cannot be skipped.
5. Bind parameters into the ExecutionContext (defaults + coercion, pipeline-contract §7.1).
   The pipeline's calculator keys bind here too, as implicit OPTIONAL inputs
   (078, owner ruling 2026-09-05): a supplied key is coerced against its output type
   and marks the node for skipping (§7.3); unsupplied, the node computes it later. A rejected
   value — parameter or calculator key — is a 400-class failure with NO execution stream at
   all — §8.2 catalogues no executor code for it. 121: a multi-output node's keys override
   all-or-nothing — a proper subset is refused HERE, before any node runs, with
   `pipeline.execution.calculator_keys_partial` riding the same rejected bind.
   -------- the stream opens here --------
6. Emit execution_started event
7. Register the execution in the cancellation registry (§8.3) so DELETE /executions/{id},
   disconnect-grace expiry, and shutdown can reach it
 8. Create per-execution tempdb instance via StagingFactory (engine from
    pipeline.settings.tempdb.engine) — INSIDE the try, so its catalogued setup failures
    (pipeline.staging.creation_failed, pipeline.staging.engine_unavailable, and on DuckDB
    pipeline.staging.scratch_blocked — a standalone execution or a managed delivery alike —
    and pipeline.staging.scratch_exhausted on a standalone execution; a delivery polls on
    that refusal within its admission wait and fails lake.capacity.busy when it runs out)
    surface as execution_started + pipeline_failed rather than as zero events
9. Under withTimeout(executor.execution-timeout-seconds), walk the DAG with parallelism:
    every node gets a coroutine up front; each awaits its dependencies, then takes a
    node-parallelism permit:
      a. Emit node_started event
      b. Render template against ExecutionContext
      c. Acquire connection (datasource or tempdb)
      d. Register the node's Statement for cancellation; set the query timeout
      e. Dispatch on node.type:
         - DQL: executeQuery → ResultSet → branch on output.target:
           - Tempdb: stage ResultSet into tempdb table
           - Caller: materialize the ResultSet into the Redis result store (§6.4.2)
           - Datasource: stream ResultSet to external datasource (replace or append mode)
         - DML: executeUpdate → row count (no staging, no output)
         - DDL: execute → success/failure (no staging, no output)
      f. Emit node_completed event with stats (success only)
      g. Deregister the Statement, release connection and permit
10. On any node failure:
    a. Emit node_failed event with error (exactly once, at the failure site)
    b. Cancel all running sibling coroutines (Statement.cancel() then coroutine cancel)
    c. Skip all pending nodes (report ABORTED status in stats)
    d. Emit pipeline_failed event
    e. Cleanup
11. On cancellation (DELETE / disconnect-grace / shutdown):
    a. Cancel every registered Statement, then the execution scope
    b. Emit execution_aborted event with reason and stats — status ABORTED
    c. Cleanup
12. On timeout: withTimeout throws → PipelineTimeoutException → pipeline_failed with
    pipeline.execution.timeout (status FAILED, not ABORTED). The registered statements
    are cancelled on the way out, so the source query stops too (§5.3).
13. On a catalogued setup failure (step 8): pipeline_failed with the raising module's own
    code, failed_node_id = null, every node ABORTED in the snapshot.
14. On success:
    a. Read the stored caller result back (resultStore.describe) — BEFORE the terminal
       event, so a vanished result fails the execution instead of degrading silently (§6.4.2)
    b. Emit pipeline_completed event with stats
    c. If a caller node ran: emit data_ready built from the stored result
       (schema + inline first page + result_url) — REST API §6.4.7.
       If there is no caller node: no data_ready event at all.
15. Cleanup: deregister execution, clear the Redis cancel flag, drop the staged tables and
    close the tempdb connection (§9), release execution slot
```

**Why `execution_started` comes before the allocations.** Steps 4–5 are pre-stream by construction: a malformed DAG or a rejected parameter produces a 400-class failure with no `execution_id` handed out and **no events**, and §8.2 catalogues no executor code for either. The **setup** failures §8.2 names — `pipeline.staging.creation_failed`, `pipeline.staging.engine_unavailable`, and on DuckDB the two admission refusals raised before any file exists, `pipeline.staging.scratch_blocked` (a standalone execution or a managed delivery alike) and `pipeline.staging.scratch_exhausted` (a standalone execution; a managed delivery polls on it within its admission wait and ends as `lake.capacity.busy`) — happen at step 8, **after** the emit: each reaches the stream as `execution_started` then `pipeline_failed` with `failed_node_id = null`, never as a node failure. That claim covers setup failures only. A node that outgrows the scratch grant its database already acquired — `pipeline.staging.scratch_limit_exceeded` — fails later, while a node runs, and carries that node's id like any other node failure. Creating staging first meant such a failure escaped with zero events on an execution the caller had already been given an id for; a client watching the stream saw nothing at all. The registry registration (step 7) sits between the two: it cannot fail (a concurrent-map put), and it must be in place before any node can start.

### 5.2 Concurrency model

```kotlin
class PipelineExecutor(
    private val nodeRunner: NodeRunner,                // groups templateEngine + datasourceRegistry
                                                       // + writebackRunner + resultStore — see below
    private val stagingFactory: StagingFactory,
    private val resultStore: ResultStore,               // Redis-backed — §6.4.2
    private val eventEmitter: EventEmitter,
    private val cancellationRegistry: CancellationRegistry,   // §8.3 — in-memory, per-instance
    private val cancellationFlags: CancellationFlags,  // §8.3.1 — the Redis cross-instance half
    private val executionSlots: ExecutionSlots,        // per-user + global permits — §5.3
    private val dispatcher: ExecutorDispatcher,        // §15.2 — never Dispatchers.IO directly
    private val config: ExecutorConfig,
    private val metrics: ExecutorMetrics,              // §15.3
    private val resultUrls: ResultUrlFactory           // absolute data_ready.result_url — REQUIRED,
                                                       // no default (rest-api §6.4.7)
) {
    suspend fun execute(request: ExecuteRequest): ExecutionResult {
        val executionId = UUID.randomUUID()

        // Step 2 of §5.1: execution-slot admission, held for the whole execution.
        // Throws PipelineConcurrencyLimitException → pipeline.execution.concurrency_limit.
        return executionSlots.withSlot(request.userId) {
            runExecution(executionId, request)
        }
    }

    private suspend fun runExecution(
        executionId: UUID,
        request: ExecuteRequest
    ): ExecutionResult {
        val dag = buildDag(request.pipeline)
        val callerNodeId: String? = dag.nodeIds.singleOrNull {   // §4.1 — may be absent
            dag.node(it).output is NodeOutput.Caller
        }
        // Pre-stream (§5.1 steps 4-5): a rejected parameter is a 400 with no events at all.
        val context = ExecutionContext.from(request.parameters, request.pipeline.parameters)

        // §5.1 step 6 — the stream opens BEFORE any allocation whose failure §8.2 names.
        eventEmitter.emit(ExecutionStarted(executionId, request.pipeline, context))
        val handle = cancellationRegistry.register(executionId)   // §8.3

        var staging: Staging? = null
        try {
            // §5.1 step 8, inside the try: staging.creation_failed / staging.engine_unavailable
            // now reach the caller as execution_started + pipeline_failed.
            staging = stagingFactory.create(
                executionId,
                engine = request.pipeline.settings.tempdb.engine
            )
            withTimeout(config.executionTimeoutSeconds.seconds) {
                coroutineScope {
                    handle.bind(coroutineContext.job)   // DELETE / disconnect / shutdown reach us here
                    launch { pollCancelFlag(executionId, handle) }   // Redis cancel flag — §8.3.1

                    val nodeResults = ConcurrentHashMap<String, Deferred<NodeResult>>()
                    val nodePermits = Semaphore(config.maxParallelNodes)

                    for (nodeId in dag.topologicalOrder()) {
                        val node = dag.node(nodeId)
                        val deps = node.dependsOn.map { nodeResults.getValue(it) }

                        nodeResults[nodeId] = async(dispatcher.context) {
                            awaitAll(deps)                 // wait for dependencies FIRST — holding no permit
                            nodePermits.withPermit {       // only then occupy a parallelism slot
                                executeNode(node, context, staging, executionId, handle)
                            }
                        }
                    }

                    val results = nodeResults.mapValues { (_, d) -> d.await() }

                    // §4.1: no caller node → no data_ready. Legal, not an error.
                    // The stored result is resolved BEFORE the terminal event: a vanished
                    // result must fail the execution, never degrade to a silent SUCCESS
                    // with no data_ready (§6.4.2).
                    val resultRef = callerNodeId?.let { results.getValue(it).callerResultRef }
                    val view = resultRef?.let {
                        resultStore.describe(it) ?: throw NodeExecutionException(
                            callerNodeId, "result.storage_unavailable", mapOf("result_ref" to it), ...)
                    }

                    val stats = nodeStatsSnapshot(results)
                    eventEmitter.emit(PipelineCompleted(executionId, stats))
                    view?.let {
                        eventEmitter.emit(DataReady.from(request.pipeline.id, it,
                                                         resultUrls.urlFor(executionId), ttlSeconds))
                    }
                    ExecutionResult(executionId, ExecutionStatus.SUCCESS, stats, resultRef)
                }
            }
        } catch (e: NodeExecutionException) {
            // node_failed was already emitted at the failure site (executeNode) — not re-emitted here.
            eventEmitter.emit(PipelineFailed(executionId, e.nodeId, e.toApiError()))
            throw PipelineExecutionFailed(e.nodeId, e.errorCode, e.errorDetails)
        } catch (e: TimeoutCancellationException) {
            val timeout = PipelineTimeoutException(runningNodeId(executionId), config.executionTimeoutSeconds * 1000L)
            eventEmitter.emit(PipelineFailed(executionId, timeout.timedOutNodeId, timeout.toApiError()))
            throw timeout
        } catch (e: ExecutionAbortedException) {
            eventEmitter.emit(ExecutionAborted(executionId, e.reason, nodeStatsSnapshot(partialResults(executionId))))
            throw e
        } catch (e: DatapipelinesException) {
            // §5.1 step 13 — a catalogued setup failure (today: staging creation). Reaches the
            // stream as pipeline_failed with the raising module's code, failedNodeId = null.
            eventEmitter.emit(PipelineFailed(executionId, null, e.toApiError()))
            throw e
        } finally {
            cancellationRegistry.deregister(executionId)
            cancellationFlags.clear(executionId)   // §8.3.1 — the Redis flag is ours to clean up
            staging?.close()         // drops the staged tables, then closes the single
                                     // connection, which destroys the in-memory DB — §9
        }
    }

    private suspend fun executeNode(
        node: ExecutableNode,
        context: ExecutionContext,
        staging: Staging,
        executionId: UUID,
        handle: CancellationHandle
    ): NodeResult {
        eventEmitter.emit(NodeStarted(executionId, node.id))

        val startTime = Instant.now()
        try {
            // Third argument = this execution's output budget (§6.1), never the engine default.
            val sql = templateEngine.render(node.template, context.values, context.renderBudgetChars)
            // A tempdb node does NOT get a bare Connection: `staging.withConnection { conn -> ... }`
            // is the only route to it and holds the serialization mutex for the whole block (§9).
            val result = openConnection(node.source).use { conn ->
                when (node.type) {
                    NodeType.DQL -> executeDql(conn, node, sql, staging, executionId, startTime, handle)
                    NodeType.DML -> executeDml(conn, node, sql, startTime, handle)
                    NodeType.DDL -> executeDdl(conn, node, sql, startTime, handle)
                }
            }
            // Success only. A failed node emits node_failed and NEVER node_completed.
            eventEmitter.emit(NodeCompleted(executionId, node.id, result))
            return result
        } catch (e: CancellationException) {
            throw e                                     // cancellation is not a node failure
        } catch (e: Exception) {
            val mapped = mapToErrorCode(e)              // §8.2
            eventEmitter.emit(NodeFailed(executionId, node.id, mapped))
            throw NodeExecutionException(node.id, mapped.code, mapped.details, e)
        }
    }

    private fun executeDql(
        conn: Connection,
        node: ExecutableNode,
        sql: String,
        staging: Staging,
        executionId: UUID,
        startTime: Instant,
        handle: CancellationHandle
    ): NodeResult =
        conn.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY).use { stmt ->
            stmt.queryTimeout = config.nodeQueryTimeoutSeconds(node.source)
            handle.withStatement(node.id, stmt) {       // registered for Statement.cancel() — §8.3
                val rs = stmt.executeQuery(sql)
                when (val output = node.output!!) {     // non-null for DQL — §4.1
                    is NodeOutput.Tempdb ->             // sourceDialect, never H2's — §6.4.1
                        NodeResult.of(node.id, rowsOut = staging.stage(rs, output.table, dialect).rowsStaged, startTime)
                    is NodeOutput.Caller -> {
                        // Fully materialized into Redis INSIDE connection.use — §6.4.2
                        val stored = resultStore.materialize(executionId, rs, dialect, context.resultTtlSeconds)
                        NodeResult.of(node.id, rowsOut = stored.totalRows, startTime,
                                      callerResultRef = stored.key, bytesOutEstimate = stored.bytes)
                    }
                    is NodeOutput.Datasource ->
                        NodeResult.of(node.id, rowsOut = writebackRunner.writeback(rs, output, dialect), startTime)
                }
            }
        }

    private fun executeDml(
        conn: Connection,
        node: ExecutableNode,
        sql: String,
        startTime: Instant,
        handle: CancellationHandle
    ): NodeResult =
        conn.prepareStatement(sql).use { stmt ->
            stmt.queryTimeout = config.nodeQueryTimeoutSeconds(node.source)
            handle.withStatement(node.id, stmt) {
                NodeResult.of(node.id, rowsOut = stmt.executeUpdate().toLong(), startTime)
            }
        }

    private fun executeDdl(
        conn: Connection,
        node: ExecutableNode,
        sql: String,
        startTime: Instant,
        handle: CancellationHandle
    ): NodeResult =
        conn.createStatement().use { stmt ->
            stmt.queryTimeout = config.nodeQueryTimeoutSeconds(node.source)
            handle.withStatement(node.id, stmt) {
                stmt.execute(sql)
                NodeResult.of(node.id, rowsOut = 0L, startTime)
            }
        }
}
```

`NodeResult` is defined in §7 (alongside `NodeStats`, which is derived from it).

**The collaborator list, as shipped.** The sketch above keeps `executeNode`/`executeDql`/`executeDml`/`executeDdl` inline for readability, but the implementation groups the four node-execution collaborators — `templateEngine`, `datasourceRegistry`, `writebackRunner`, `resultStore` — behind a single `NodeRunner`, so node execution is unit-testable with no event emitter and no slot pool. A `pipelineExecutor(...)` factory function preserves this spec's construction shape: it takes exactly the collaborators named here, in this order, and assembles the `NodeRunner` itself. Three collaborators are additions to the v1.2 list:

| Collaborator | Why it is here |
|---|---|
| `cancellationFlags: CancellationFlags` | The Redis half of §8.3.1. The registry is per-instance; the flag is what lets a `DELETE` landing on another instance reach this one. Also cleared in the executor's `finally`. |
| `metrics: ExecutorMetrics` | §15.3. Defaults to an in-memory registry so a directly-constructed executor needs no Micrometer wiring in tests. |
| `resultUrls: ResultUrlFactory` | Builds `data_ready.result_url`. **Required, no default** — [REST API §6.4.7](rest-api.md#647-data_ready) requires an absolute URL, and the executor cannot know its own host; a relative default would ship a wire-invalid payload to every caller that forgot to override it. `web` supplies the absolute builder from its configured base URL. |

**Why the permit is taken *after* `awaitAll(deps)`:** taking it before would let `maxParallelNodes` coroutines sit blocked on dependencies while holding every permit, so the dependencies they wait for can never acquire one. Any chain longer than `maxParallelNodes` would deadlock. Waiting first costs nothing — a suspended `awaitAll` occupies no thread — and the permit then bounds only nodes doing actual SQL work.

**Key properties of this model:**
- Executor dispatches on `node.type` to choose `executeQuery` (DQL), `executeUpdate` (DML), or `execute` (DDL).
- DQL further dispatches on `node.output`: tempdb stage, caller materialization, or external-datasource write-back — with no assertion about the node's DAG position.
- DML and DDL have no `output` block; they record row count (DML) or success (DDL) only.
- The caller node is read off `NodeOutput.Caller` (§4.1), never derived from topology. `callerNodeId` may legitimately be `null`.
- `node_failed` is emitted exactly once, at the failure site. The outer handler emits only `pipeline_failed`.
- Every statement runs inside `handle.withStatement(...)`, which is what makes §8.3 cancellation able to interrupt in-flight SQL.

### 5.3 Concurrency controls

All limits are configured in [Configuration §3.2](configuration.md#32-executor) — the authority for names, defaults, and env-var forms. This spec references keys by name and never restates their values.

| Control | Config key | Enforcement point |
|---|---|---|
| Max parallel nodes per execution | `datapipelines.executor.max-parallel-nodes` | `nodePermits` semaphore inside `runExecution` (§5.2) |
| Max concurrent executions per user | `datapipelines.executor.max-concurrent-executions-per-user` | `ExecutionSlots.withSlot(userId)`, step 2 of §5.1 |
| Max concurrent executions (per instance — 050/R2) | `datapipelines.executor.max-concurrent-executions-per-instance` | `ExecutionSlots.withSlot(userId)`, step 2 of §5.1 |
| Scheduled executions in flight (#9, R4) | `datapipelines.scheduler.max-concurrent-runs` | `ExecutionSlots.acquire(systemActor, perUserLimit)` — **acquire-before-claim**: the scheduler takes one instance-wide and one per-user slot BEFORE it commits a run's start, as a `SlotLease`, and hands it to the execution in `ExecuteRequest.slotLease`; `withSlot` then adopts the lease instead of acquiring and releases it at the end. The budget is the system identity's per-user bound (every scheduled run executes as it); the instance-wide ceiling applies unchanged. A refusal holds nothing, so "no capacity" is a definitive not-started. `SlotLease.close()` is idempotent — whoever finishes first releases |
| JDBC query timeout (per node) | `datapipelines.executor.node-query-timeout-seconds` | `Statement.queryTimeout` on every node statement, resolved by `ExecutorConfig.queryTimeoutSecondsFor` (156, #2) in precedence order: the node's own `settings.query_timeout_seconds`, else the pipeline's `settings.query_timeout_seconds` ([pipeline-contract §4.11/§5.3](pipeline-contract.md)), else the datasource's own `query_timeout_seconds` ([Datasources §5](datasources.md#55-query-timeout-precedence)), else the operator's per-dialect default (`node-query-timeout-seconds-by-dialect.<dialect>`, [Configuration §3.2](configuration.md#32-executor)), else this flat default. |
| Node wall-clock deadline (108) | `datapipelines.executor.node-timeout-seconds` | `withTimeout(...)` around the WHOLE node — RENDER → CONNECT → EXECUTE → STAGE → MATERIALIZE — in `runWithNodeDeadline`. A node may override it with `settings.timeout_seconds` ([pipeline-contract §4.11](pipeline-contract.md)), bounded at `node-timeout-max-seconds`. |
| Grace before a cancelled statement is abandoned (108) | `datapipelines.executor.cancel-grace-seconds` | `withTimeoutOrNull(...)` on the node body after its statements were cancelled — see below. On a CANCELLED execution the wait is additionally bounded by the cancel machinery's own re-issue horizon (§8.3): past it nothing is provoking the driver, so the abort's `execution_aborted` is not held behind the abandonment grace. |
| Execution overall timeout | `datapipelines.executor.execution-timeout-seconds` | `withTimeout(...)` wrapping the execution scope (§5.2). On expiry the executor also calls `Statement.cancel()` on every registered statement (§8.3.1) — see below. |
| Disconnect grace before cancellation | `datapipelines.sse.disconnect-grace-seconds` | SSE layer's grace timer, which calls into the cancellation registry (§8.3) |
| Dashboard refresh executions (#10 L2, D53) | `datapipelines.dashboards.admission.*` | `ExecutionSlots.acquireInstanceOnly(n, maxWait)` — **all-or-none, instance-only, bounded-wait**: a dashboard refresh reserves the instance slots of ALL its distinct executions atomically (or none, after at most `max-wait-seconds`), takes NO per-user slot, and hands each execution its own one-slot lease (`SlotReservation.next()`) which the execution releases at its end via `withSlot(userId, lease)` — the acquire-before-claim adoption the scheduler uses. The refresh's workspace and dashboard-execution counters are JVM-local ([Configuration §3.34](configuration.md#334-the-dashboard-runtime-10-l2)) |

When limits are exceeded, the request is rejected with `pipeline.execution.concurrency_limit` (per-user/global). Blowing the overall timeout fails the execution with `pipeline.execution.timeout` (status `FAILED` — a timeout is a failure, not a cancellation; `ABORTED` is reserved for the three cancellation paths in §8.3).

**The timeout reaches the source query, not just the coroutine.** `withTimeout` cancels the execution scope, but a node blocked inside a blocking JDBC call observes nothing until that call returns — so on its way out the executor invokes `CancellationHandle.cancelStatements()` (§8.3.1), interrupting every registered statement exactly as a cancellation would. This is `cancelStatements()` and **not** `CancellationRegistry.cancel(...)`: the latter would set an abort reason and relabel the timeout as `ABORTED`. The interrupt is hung off the cancel-flag poller's own cancellation rather than a second timer, so there is one deadline, not two that can fire in either order.

**Residual overshoot.** A driver that ignores `Statement.cancel()` (some drivers, some statement kinds) is not waited on: it finishes or hits its own `queryTimeout`. So the worst case is `execution-timeout-seconds` plus up to one `node-query-timeout-seconds` (or the datasource's own `query_timeout_seconds` override) of overshoot on the source server, not an unbounded one. The connection is returned to the pool by `use` either way.

#### Three budgets, one precedence (108)

The same table appears in [Configuration §3.2](configuration.md#32-executor) and [pipeline-contract §4.11](pipeline-contract.md#411-settingstimeout_seconds--settingsquery_timeout_seconds--a-nodes-own-deadline-and-statement-budget).

| Bound | Setting | Scope | Enforced by |
|---|---|---|---|
| Execution | `datapipelines.executor.execution-timeout-seconds` (600) | the whole execution | the executor |
| Node | `node.settings.timeout_seconds`, else `datapipelines.executor.node-timeout-seconds` (300) | one node, wall clock, all five phases | the executor |
| Statement | `node.settings.query_timeout_seconds` (156, §5.3), else pipeline `settings.query_timeout_seconds`, else the datasource's `query_timeout_seconds`, else `node-query-timeout-seconds-by-dialect.<dialect>`, else `datapipelines.executor.node-query-timeout-seconds` (60) | one `execute*` call | the JDBC driver |

The precedence is documented, not enforced across keys. Every inversion is harmless — a node deadline above the execution's is never reached, one below the statement timeout is stronger — while a cross-key refusal would turn lowering `execution-timeout-seconds` into a startup crash. The one exception is the two AUTHOR-facing statement-timeout settings against the SAME node's own wall-clock deadline: `pipeline.validation.node_query_timeout_invalid` refuses a node's `query_timeout_seconds` that exceeds its own effective `timeout_seconds` at SAVE (pipeline-contract §12.8) — both numbers are fully known at save time and under the SAME author's control, unlike the operator settings this paragraph is about.

`pipeline.node.query_timeout`'s failure `details` name which tier resolved the effective statement timeout (`source: node | pipeline | datasource | dialect | application`, 156) — `NodeRunner` attaches it to an escaping `NodeQueryTimeoutException` at the dispatch site, since the cancellation handle that raises it (§8.3.1) knows only the statement's `queryTimeout`, never which tier chose it.

**Why a node bound had to exist.** The statement timeout is the DRIVER's, and drivers honour it unevenly. The measurement this round is built on (108 §1) found a Postgres node stopped cleanly at its statement budget while H2 tempdb nodes in the same pipeline ran 168, 191 and 330 seconds past the same budget. Nothing between the statement and the whole execution had a deadline, so a node whose driver did not cooperate had none at all. Now it does, and the node's promise is unconditional: **no node runs past its budget, whatever the driver, whatever the engine, whatever the phase.**

**How expiry works, and why the body runs in its own scope.** `withTimeout` cancels a coroutine; it cannot take a thread out of a blocking JDBC call. So expiry does two things: it calls `CancellationHandle.cancelStatements(nodeId)` — the per-NODE sweep, never the execution-wide one, because one node blowing its budget says nothing about its siblings — and it then waits at most `cancel-grace-seconds` for the driver to return. Past the grace the statement is **abandoned**: the node fails on schedule with `pipeline.node.timeout` and one WARN line (`event=node.statement_abandoned`) carries the execution id, the node id, the budget and how many statements were still registered. That is the residual overshoot above, now with a bound and a log line.

Abandoning is safe only because the node body is a detached `async` whose value nobody reads afterwards: the stats write and `node_completed` are the CALLER's, deliberately outside the deadline, so a late completion resolves a `Deferred` no one awaits and cannot put a second outcome on a stream whose terminal event has already gone.

**Whose deadline fired.** kotlinx passes a cancellation cause that is already a `CancellationException` to children **unwrapped**, so the execution's own deadline — or an ancestor's — arrives at this handler as the very type the node would raise for its own. The discriminator is scope liveness, never exception shape (the same rule §8.3 applies to `cancelledByAncestor`).

**PIPELINE nodes.** A PIPELINE node that declares no `settings.timeout_seconds` is exempt: its work is a child execution, already bounded by `execution-timeout-seconds` one level down, and the default node deadline sits BELOW the default execution timeout — bounding it here would stop legal children early and report `pipeline.node.timeout` for a child that never exceeded any budget anyone set. One that declares a deadline gets it.

#### The script engine seam (7a)

SCRIPT nodes evaluate through the dedicated seam in layer-0
module `modules/scripting` — `ScriptEngine` (compile once, evaluate many, JSON in, JSON out),
`ScriptEvaluationPool`, and the type gate. The module ships as a pure library first (7a); the
executor itself gains its edge, its configuration block and its catalog rows when the SCRIPT
node lands (7c). What is already true and binding:

- **Every production evaluation runs on the evaluation pool**, never on a `dag-executor-N`
  thread: at most `size` evaluations run at once and at most `queue` submissions are admitted
  (the configured bounds — configuration §3.28's `pool-size` and `pool-queue`), and a refused submission
  is a typed pool-exhausted refusal (`pipeline.script.pool_exhausted`). Each admitted
  evaluation gets its OWN daemon thread
  (`script-eval-N`) — a thread whose evaluation outlives its budget is abandoned by its caller
  (the JSONata engine never reads `Thread.interrupted()`), logged at ERROR, counted
  (`datapipelines.script.evaluations.abandoned`) and never handed new work —
  and it **keeps its slot until it ends**: the thread, not the caller, returns the permits, so
  at most `size` evaluation threads are alive at any moment, abandoned ones included. A caller
  waits for a slot at most its own wall clock, then gets the pool-exhausted refusal. This is the
  bulkhead §5.3's statement abandonment already applies (an abandoned statement keeps its
  `dag-executor-N` thread): a runaway degrades script capacity, never the rest of the JVM.
  (Corrected at the 7a merge: the first cut returned the slot at abandonment, which let every
  runaway add one more live thread with no ceiling.)
- **The engine's bounds are between expression steps — counted by the engine itself
  (#260, re-measured 2026-09-26)**: since the 260 fix the engine installs its own
  evaluate entry/exit hooks (the library `Timebox` returned early on `isParallelCall`
  frames — the second and later object pairs/arguments — leaking one depth unit per
  item on set-level shapes and skipping the clock check in those frames), so a single
  builtin call that overruns is still caught only by the pool's abandonment. The
  honest-bounds table below is GENERATED from the
  breach suite's record (`modules/scripting`'s `JsonataBreachTest` →
  `build/reports/jsonata-breach.md`), measured 2026-09-23 on jsonata 0.9.10 in a 512m JVM
  (deep recursion re-measured 2026-09-26, outcome unchanged) —
  regenerate the report (`./gradlew :modules:scripting:breachSuite`, the suite's own task and
  own 512m JVM since #289; every `build` runs it) and paste it; the doc never hand-writes the
  numbers.

| Breach case (record §4.5 corpus) | Measured outcome | The bound that held |
|---|---|---|
| range bomb (`[1..1e7]` — tripled to exhaust a 512m JVM; one alone costs ~240 MB and survives) | UNBOUNDED — `OutOfMemoryError` | none in-process; the caller's input/output caps are the bound |
| pad bomb (`$pad("x", 1e8)` — a quadratic builtin loop) | UNBOUNDED — caller timed out on budget; the abandoned thread outlived the grace | the pool: the caller failed on time; the thread was counted and held its slot until it ended |
| join bomb (`$join` over the range) | REFUSED — the library's own argument cap refuses before any work | the library |
| regex bomb (`$match(…!, /^(a+)+$/)` on `java.util.regex`) | BOUNDED — resistant: fails fast, no catastrophic backtracking measured; no bound fired | n/a (measured resistant) |
| deep recursion (self-recursive lambda, depth 100 000) | BOUNDED — `ScriptTimeoutException` on budget; the thread ended inside the grace. **Re-measured at #260, outcome unchanged:** the loop is tail-recursive and the library trampolines it — depth stays flat, so TIME catches it (the 7a explanation named `isParallelCall`; the trampoline is the mechanism). A NON-tail-recursive lambda nests for real and the engine's own depth count refuses it at `max-depth` nested calls | the engine's between-steps clock |
| `$eval` nesting (an eval'd builtin overrun) | UNBOUNDED — same shape as the pad bomb; the eval'd work inherits the evaluation's timebox but reaches no step boundary inside a builtin | the pool |
| `$now()` | REFUSED — the engine shadows the clock builtins: pinned via `EvaluationLimits.now` (the execution's `current_timestamp`) or refused — a script is a pure function of its inputs | the engine |
| `$random()` / `$shuffle()` | REFUSED — the engine shadows both builtins (#711; measured 2026-10-25): a script is a pure function of its inputs; `ScriptEvaluationException` (`pipeline.script.evaluation_failed`), including through `$eval` and aliases | the engine |
| hook rebind (`$__evaluate_entry := …`, `$__evaluate_exit := …`, then a tail loop — #272) | REFUSED — `ScriptSyntaxException` (`template.validation.syntax_error`) at compile: a body may not bind a `__` name. Before the refusal (measured 2026-09-28) UNBOUNDED: both hooks were off and the loop outlived the grace | the engine, at compile |
| hook rebind through `$eval` (the same two binds as eval'd strings — #272) | REFUSED — `ScriptEvaluationException` (`pipeline.script.evaluation_failed`): the engine's `$eval` shadow checks the string before the library runs it. Before (measured 2026-09-28) UNBOUNDED, as above | the engine's `$eval` shadow |

- **The pool is the sandbox bound; the hooks are a runaway guard (owner ruling 2026-09-28,
  #272; script-nodes record §4.5).** The hooks are frame variables the library looks up by
  name, so the engine refuses any body that binds a `__` name (compile) and checks every
  `$eval`'d string the same way before it runs; a hostile body is bounded by the pool.
- **The depth bound counts every evaluate entry and exit (#260)**: nested EXPRESSIONS
  (500 nested arrays against a depth of 100 refuses in milliseconds — the conformance
  suite pins it) and non-tail lambda recursion alike; the library's `isParallelCall`
  skip no longer leaks a unit per item, so a set-level script over hundreds of rows
  evaluates at the default depth of 100. A tail-recursive lambda is trampolined — its
  depth never grows, and the wall clock is the bound that catches it.
- **Static nesting is refused at COMPILE past the ceiling (#314)**: the library's
  parser recurses per level, and 500 nested brackets overflowed a 256 KB stack inside
  the parse alone (measured 2026-09-29 — and once on a default stack under load, the
  conformance suite's 1-in-13 red). `compile` therefore refuses past a fixed ceiling
  of 64 bracket levels BEFORE the library parses (`pipeline.script.resource_limit`,
  kind DEPTH — the expression is grammatical, only its depth is over the line; on the save
  and validate paths the templates validator turns that refusal into the failure list's
  `template.validation.syntax_error`, or `invariant_invalid` for an invariant, with
  `details.kind`), and
  both boundaries turn any residual stack overflow into that same refusal, so an
  Error never escapes the seam. The ceiling sits under the evaluate-time default
  (100): compile bounds STATIC nesting (stack safety), evaluate bounds RUNTIME depth
  (steps and non-tail lambda recursion, which no static scan can see).
- **JSONata has no in-process heap bound** (`boundsHeap = false`, `interruptible = false`);
  JavaScript bounds heap softly and supports cancellation via `close(true)` (`interruptible = true`).
  Both engines run through the same admission pool; capabilities state the measured bounds.
  A JavaScript body that allocates far past the heap limit is always stopped: usually as a
  `resource_limit` refusal of kind HEAP, and sometimes, when the sandbox's own heap measurement
  loses the race, as a timeout at the wall clock (#846; the cause is tracked in #1176).

| Script bound | JSONata | JavaScript isolate (#8, 8a measurements; 8b wiring) |
|---|---|---|
| CPU | No CPU-specific budget | `sandbox.MaxCPUTime`, the wall-clock duration in CPU time; checked periodically |
| Wall clock | Between-step checks; pool abandonment for builtins | Watchdog calls `Context.close(true)` at the wall clock; CPU budget beside it, whichever trips first |
| Heap | Unbounded in-process | SOFT per Context, 256 MiB; isolate hard cap shared across pool slots (1280 MiB at defaults) |
| Statements | No statement ceiling | Hard 100,000,000; empty loop trips in under 500 ms in 8a |
| Stack frames | `max-depth` at evaluate entry/exit | `min(max-depth + 4 prelude frames, js.max-stack-frames)`; runtime ceiling 1000 |
| Output streams | No console | Each stream 1 MiB; resource_limit kind OUTPUT; sink capped at 200 lines × 2000 chars |
| Result bytes | Executor's value/string caps | 64 MiB serialized result; checked before host parsing; RESULT_BYTES |
| Input bytes | Executor's row caps | 64 MiB serialized input; before any Context; INPUT_BYTES |

Every evaluate response includes `console`; a pipeline run logs bounded lines under
`script.js.console`, tagged `template`, `version`, `node`, `execution`, `level`, `text`.
WARN/error levels log at WARN and the others at INFO. No result or input is logged implicitly.

### 5.4 Why fail-fast (not partial)

In v1, a single node failure cancels the whole execution. Reasons:

1. **Simple semantics.** Clients see SUCCESS or FAILED, nothing in between. No "you got some data but it might be wrong" mental model.
2. **Predictable cleanup.** All resources (H2, connections, semaphores) release on abort.
3. **Honest stats.** Every node reports a status: SUCCESS / FAILED / ABORTED. No ambiguity.
4. **Simpler UI.** Pipeline editor doesn't need to render "partial success" states.

Partial-result mode is a v2 candidate (§13) — useful for analytics use cases where partial data is better than none, but adds significant complexity.

---

## 6. Node Execution Details

### 6.1 Template rendering

The template engine (see [Templates spec](templates.md)) renders the template body against `context.values` (a `Map<String, Any?>`). The result is a SQL string.

```kotlin
val sql: String = templateEngine.render(
    ref = TemplateRef("acme/finance/fetch_orders.sql", 2),
    context = mapOf(
        "start_date" to LocalDate.of(2026, 1, 1),
        "end_date" to LocalDate.of(2026, 1, 31)
    ),
    maxOutputChars = executionRenderBudgetChars     // see below — always passed explicitly
)
```

**The third argument is the per-execution output budget.** `render(ref, context, maxOutputChars)` is the shipped signature; the two-argument call is the engine-wide backstop's default and the executor never relies on it. The executor computes the budget from this execution's *effective* staging memory — `min(effective max_memory_mb × 1 MB ÷ Char.SIZE_BYTES, engine backstop)` — because rendered SQL larger than the whole tempdb budget cannot usefully be executed anyway. The `min` matters in both directions: on a default deployment the staging budget is far larger than the engine backstop, so passing a per-execution budget must never *raise* the global ceiling.

Render failures (undefined variable, malformed Freemarker) throw `TemplateRenderException` → wrapped as `NodeExecutionException` → fails the node → fails the pipeline.

### 6.2 Connection acquisition

For `NodeSource.Datasource`:
- Look up datasource by name in the registry.
- Acquire connection from the datasource's connection pool (HikariCP — see [Datasources spec](datasources.md)).
- Pool-acquisition timeout is the datasource's own Hikari setting (`properties.hikari.connectionTimeout`); the executor does not impose a second one. Exceeding it → `pipeline.node.datasource_connection_failed`.

For `NodeSource.Tempdb`:
- Lease one connection from the per-execution tempdb pool (bounded by `datapipelines.staging.h2.max-connections`, default 4 — [Staging §9](staging.md#9-connection-model)).
- Admission suspends when the cap is reached: a node reading tempdb may wait behind other tempdb work of the same execution only when every connection is in use. Independent tempdb work overlaps inside H2 up to the cap.

### 6.3 Behavior by node `type`

The executor dispatches on `node.type` after acquiring the connection. In every case the statement is created inside `handle.withStatement(nodeId, stmt) { ... }` (§8.3) so that a cancellation can interrupt it, and its `queryTimeout` is set from `ExecutorConfig.queryTimeoutSecondsFor`'s resolved value (the node/pipeline/datasource/dialect/application precedence — §5.3, 156).

#### 6.3.1 `DQL` — `executeQuery`

```kotlin
conn.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY).use { stmt ->
    stmt.queryTimeout = config.nodeQueryTimeoutSeconds(node.source)
    handle.withStatement(node.id, stmt) {
        val rs = stmt.executeQuery(sql)
        dispatchOnOutput(rs, node.output!!)     // consumed before the connection closes
    }
}
```

Behavior then branches on `node.output` (see §6.4). **All ResultSet consumption happens inside the `use` block** — the executor never returns a live `ResultSet` past the closing brace.

#### 6.3.2 `DML` — `executeUpdate`

```kotlin
conn.prepareStatement(sql).use { stmt ->
    stmt.queryTimeout = config.nodeQueryTimeoutSeconds(node.source)
    handle.withStatement(node.id, stmt) {
        recordRowsAffected(stmt.executeUpdate())
    }
}
```

Returns affected row count. No staging, no output block. Side-effect only.

#### 6.3.3 `DDL` — `execute`

```kotlin
conn.createStatement().use { stmt ->
    stmt.queryTimeout = config.nodeQueryTimeoutSeconds(node.source)
    handle.withStatement(node.id, stmt) { stmt.execute(sql) }
}
```

Returns success/failure. No staging, no output block.

#### 6.3.4 `SCRIPT` — the script over staged data

A SCRIPT node never enters §6.1's render or §6.2's datasource paths: its template is a script
(`jsonata` today), not SQL, and its inputs are tempdb tables plus the Context. The runner
([pipeline-contract §4.12](pipeline-contract.md#412-json-structure-script-node), the
transform-nodes design record §5) resolves the pinned version and its contract, then, per the
contract's **mode**:

- **`row`** — the single table input is read with `result-batch-size` batches off one open
  `withQuery` cursor; each batch is evaluated once (`{ rows, inputs, meta }`), gated row by row
  (§5.3 of the record), and the accepted rows feed `stageRows(output.table)` as a lazily-driven
  sequence. When the contract declares rejects, a **second** pass over the same input feeds
  `stageRows(output.rejects)`. The input table never exists whole in the JVM (the memory proof
  is a live-heap sampler over a 200 000-row run: the peak stays under one full copy of the
  input table, and the suite falsifies red the moment the loop materialises it). Two passes are
  safe because the function is pure with the clock pinned; one pass would need either an
  unbounded rejects buffer or cross-coroutine locks on the executor's threads.
- **`table` / `value`** — every table input is counted **before** loading
  (`pipeline.script.input_too_large` past `datapipelines.script.max-input-rows`), loaded
  whole, and evaluated once. A `table` output writes `stageRows` or the caller; a `value`
  output is gated (or, for `kind: object`, accepted as-is under
  `datapipelines.script.max-value-bytes`) and written to the Context **only after invariants
  and strict pass** (record §5.5).

Every evaluation — the function and each invariant — runs on the **script evaluation pool**
(§5.3's seam), never on a `dag-executor` thread, under a wall clock set to the node's own
deadline **minus** `cancel-grace-seconds` so the engine reports
`pipeline.script.timeout` first and the node deadline stays the outer backstop. The bounds
and their honesty table (what the JSONata engine does and does not bound) are §5.3's — this
node is that table's second caller and adds nothing to it. `$now()`/`$millis()` return the
execution's `current_timestamp` from the platform tier.

After the last batch the declared invariants are evaluated over `{ rows, rejects, inputs }`
**read back from the written tempdb tables** — never the JVM's memory of them — bounded by
`max-input-rows` on the COMBINED count: rows + rejects + table inputs, and in row mode also
the caller output's buffered rows and rejects plus the streamed input table — so an input and
an output each just over half the cap refuse together though each alone is under it
(`pipeline.script.invariants_too_large`). A `table` caller output writes no tempdb table, so its
gated rows count with its inputs (a tempdb output's gated rows are its written table, counted
once). A template that declares no invariants streams without any read-back and without this
bound. Then `strict: true` with a
non-empty rejects table fails with `pipeline.script.rejects_strict` (count + first ten
reasons). Failure after a write began is atomic (record §5.5): staging rolls back the partial
table it is writing ([Staging §4.3](staging.md)) and the executor drops the **other** completed
table itself — the sentence staging §4.3 now carries.

**The lease answer.** A `withQuery` read may be open while `stageRows` writes on the same
staging instance: `stageRows`' drain pulls its sequence holding **no** lease and takes a short
write lease per batch, so read and writes run on different connections of the execution's pool
(staging `max-connections`, default 4). That is the contract's "independent operations run on
other connections meanwhile" case, not its never-nest case; at a configured floor of 1 the
write lease's admission suspends until the node's wall-clock deadline cancels it — a bounded
`pipeline.node.timeout`, never an invisible deadlock.

A value-mode key the caller supplied at execute time **skips the node** (the 078 A5 rule,
exactly as for calculators): the supplied value is gated against the contract's declared
output — an object output accepts any JSON object under the byte cap — and the stats carry
`provided_by: "caller"`.

### 6.4 DQL output dispatch

For DQL nodes, behavior depends on `node.output`:

**The source connection's streaming commit (108 §B; #336).** On a Postgres source with a nonzero `source-fetch-size`, the executor takes the connection out of autocommit so the driver hands back rows incrementally, and the `finally` commits unconditionally — a multi-statement DQL node's earlier statements committed as they ran under autocommit, so the commit restores autocommit's NET effect on every path, failure included. The commit's own refusal is never discarded (#336): **on a node that returned a result, a refused commit fails the node** with the catalogued `pipeline.node.commit_failed` ([pipeline-contract §13.4](pipeline-contract.md#134-node-execution)) — the net effect the author SQL is promised did not happen, and a success that hides it would report a node whose durability is unknown as done. **On a node that failed for its own reasons, the refusal is `addSuppressed` to that failure** — the primary verdict (a query failure, or a cancellation, which §5.2 keeps out of the failure path entirely) stays the result and the refusal rides as secondary evidence. The failure record names the refusal by class and SQLState (`FailureShape`), never a message that could quote connection material ([Observability §3.4G](observability.md#34-whats-logged-per-module)).

#### 6.4.1 `output.target: "tempdb"` — stage ResultSet

Stream the ResultSet into the tempdb table named by `output.table`. Everything — DDL generation, identifier quoting and column-name validation, source-dialect type mapping, batch sizing, the serialization lock — is owned by the [Staging spec](staging.md); the executor only calls

```kotlin
val result = staging.stage(rs, output.table, node.source.dialect)   // Staging §3.2/§10
// result.warnings (Staging §8.2) are folded into the execution result's warnings; never fatal.
```

passing the **source node's dialect** so source columns are mapped by that dialect's mapper, not H2's. `stage` is `suspend`, takes the internal mutex itself, and streams in constant memory regardless of result size; the executor never touches the staging connection directly. Downstream nodes reference this table by name in their SQL.

After every staged write and every write issued through `withConnection`, the executor re-checks the execution's effective memory budget itself: `NodeRunner.checkStagingBudget` compares `StagingStats.memoryUsedBytes` with the effective `settings.tempdb.config.max_memory_mb`, clamped to the operator's `datapipelines.staging.h2.max-memory-mb` on either engine. The re-check exists because staging enforces the budget it was *constructed* with — that operator-global `max-memory-mb`, since `StagingFactory.create(executionId, engine)` carries no budget parameter — so a **lower** per-pipeline value would otherwise never reach it. What the reading measures depends on the engine: H2 reports whole-JVM used heap ([Staging §8.2](staging.md#82-memory-accounting--measured-not-estimated)); DuckDB reports the sum of `memory_usage_bytes` from `duckdb_memory()` ([Staging §8.5](staging.md#85-the-duckdb-engine)). The engine's own locked buffer-manager ceiling is separate: on DuckDB it is `datapipelines.lake.admission.staging-memory-limit`, and no pipeline value can raise it. Crossing the effective budget here is `pipeline.staging.memory_limit_exceeded`; scratch growth has its own failure code, `pipeline.staging.scratch_limit_exceeded` (§8.2).

##### `tempdb` → `tempdb`: a single `CREATE TABLE … AS`

A DQL node whose source **and** output are both tempdb does **not** run cursor-plus-`stage()`. It must not: `withConnection`/`withQuery` lease one connection for their block and a lease must never be nested ([Staging §9.2](staging.md#92-one-owner-per-connection-and-session-state-is-per-lease)) — calling `stage()` from inside a cursor deadlocks at `max-connections = 1` and, above it, holds a connection idle while waiting for another. Such a node runs as one statement instead:

```kotlin
staging.withConnection { conn ->                       // one lock acquisition for the whole block
    conn.createStatement().use { stmt ->
        stmt.queryTimeout = nodeQueryTimeoutSeconds    // staging sets none on withConnection
        handle.withStatement(node.id, stmt) {          // registered for Statement.cancel() — §8.3
            stmt.executeUpdate("CREATE TABLE $quotedTable AS $sql")
            countRows(stmt, quotedTable)               // SELECT COUNT(*) — see §7.1
        }
    }
}
// then, explicitly, the budget check `stage()` would have done for us:
checkStagingBudget(node, ctx)                          // → pipeline.staging.memory_limit_exceeded
```

Three consequences worth stating, because they are not obvious from the `stage()` path:

1. **The row count is a second statement.** `executeUpdate` on a CTAS returns `0` on H2 (verified against the pinned 2.3.232 driver) — the JDBC contract only promises a count for DML, and a CTAS is DDL. The `SELECT COUNT(*)` runs inside the **same** `withConnection` block, so no concurrent node can write to the table between the create and the count (§7.1).
2. **The memory budget is re-checked explicitly.** `withConnection` performs none of the accounting `stage()` does, so without this a `CREATE TABLE AS SELECT` over a generated range would blow straight through the ceiling the staged path enforces.
3. **Five §8.2 rows are unreachable on this shape.** The copy never leaves H2, so no row-by-row insert and no column mapping happens in the executor: `pipeline.staging.invalid_column_name`, `pipeline.staging.value_overflow`, `pipeline.staging.precision_overflow`, and `pipeline.node.staging_failed`-via-a-failed-insert cannot arise. Nor can `pipeline.staging.table_already_exists` — a duplicate target yields a raw H2 "table already exists" error, which maps by phase to `pipeline.node.staging_failed`; `pipeline.validation.duplicate_output_table` catches that case at save time anyway. Those rows remain reachable on the datasource→tempdb path, which does go through `stage()`.

#### 6.4.2 `output.target: "caller"` — materialize to the result store

The caller node's ResultSet is **fully materialized into the Redis result store before the source connection closes**. There is no inline-vs-claim-check split and no live `ResultSet` (or JDBC cursor) outliving the node — the uniform result-delivery model is [REST API §7](rest-api.md#7-result-delivery).

```kotlin
// called from executeDql. For a tempdb source, the drain runs INSIDE staging.withConnection
// (Staging §10, §9.2) so the staging lock is held for the whole materialization — a
// concurrent stage()/execute() on the shared connection cannot interleave with the open
// cursor. For an external-datasource source, the drain runs inside that source's conn.use{}.
is NodeOutput.Caller -> {
    val stored = resultStore.materialize(executionId, rs, sourceDialect, ttlSeconds)
    NodeResult.of(node.id, rowsOut = stored.totalRows, startTime,
                  callerResultRef = stored.key, bytesOutEstimate = stored.bytes)
}
```

The shipped signature is `materialize(executionId, resultSet, sourceDialect, ttlSeconds)`. Both added parameters are load-bearing: `sourceDialect` is the dialect the cursor came from (`Dialect.H2` only when the source really is tempdb), and `ttlSeconds` is the **already-clamped** effective TTL, resolved once per execution rather than re-derived inside the store.

`ResultStore.materialize` must:

1. Read the schema from `ResultSetMetaData` and convert it to the canonical column descriptors ([Type System §7](type-system.md#7-schema-envelope-structure)), mapping every column through the **source dialect's** ingress mapper — never H2's. This is the same rule [Staging §3.2](staging.md#32-population) states for ingress and for the same reason: a source dialect's JDBC codes and type names do not mean what another's mean, so mapping them through the wrong table mislabels the wire schema.
2. Drain the ResultSet row-by-row into the Redis-backed result, encoding values per the Type System's egress rules.
3. Track encoded size as it goes. Crossing `datapipelines.result.max-size-bytes` **aborts immediately** — the partial result is discarded and the node fails with `result.too_large` (execution → `FAILED`). Size is checked during the drain, not after, so an oversized result never has to be fully buffered.
4. Set the fixed expiry from the effective TTL it was handed — `clamp(DP-Result-TTL-Seconds, datapipelines.result.ttl-min-seconds, datapipelines.result.ttl-max-seconds)`, defaulting to `datapipelines.result.ttl-default-seconds` ([REST API §7.4](rest-api.md#74-ttl--fixed-client-influenced-clamped)). The clamp is applied by the executor before the call; the store applies the value, it does not re-derive it.
5. Return a `StoredResult(key, totalRows, bytes, expiresAt, warnings)`. Only the **key** travels onward, in `NodeResult.callerResultRef`; the non-fatal type-mapping warnings are folded into the execution result's warnings alongside staging's.

**Ordering rule — the stored result is read back before `pipeline_completed`.** On the success path the executor calls `resultStore.describe(resultRef)` *first*, and only then emits the terminal event. If `describe` returns null — the key is gone or its TTL elapsed between the drain and here — the execution **fails** with `result.storage_unavailable`; it never degrades to a silent no-`data_ready`.

This ordering is the whole point. Emitting `pipeline_completed` first and only then discovering the result had vanished leaves exactly one legal-looking outcome: `SUCCESS` with no `data_ready`, which is **wire-identical** to a legal zero-caller run (§4.1, §10). A caller pipeline that silently returns no data is the worst available failure mode, and D9's "no fallback, fail loud" rules it out. The failure is raised against the caller node and lands on the ordinary `pipeline_failed` path — deliberately with **no** `node_failed`, because the node itself succeeded and already emitted `node_completed`, and §10 permits exactly one of the two per node.

Failure modes:

| Condition | Error code | Outcome |
|---|---|---|
| Encoded result exceeds `datapipelines.result.max-size-bytes` | `result.too_large` | Node fails → execution `FAILED`; partial result discarded |
| Redis unreachable / write rejected during materialization | `result.storage_unavailable` | Node fails → execution `FAILED`. **No fallback to inline delivery** — a second delivery path is exactly the hole D9 closed. |
| Stored result gone / expired when read back for `data_ready` | `result.storage_unavailable` | Execution `FAILED` via `pipeline_failed` (no `node_failed` — see the ordering rule above). |
| Stored header present but unreadable (corrupt or foreign payload) | `result.storage_unavailable` | Same — a parse fault is treated as "the result is unavailable", not as a bare 500. |

`data_ready` is then built by the executor **from the stored result**, not from the ResultSet: schema, the inline first page (up to `datapipelines.result.page-size-rows`), `total_rows`, `result_url`, and `expires_at` ([REST API §6.4.7](rest-api.md#647-data_ready)). If the pipeline has no caller node, no `data_ready` event is emitted at all (§4.1).

**References, not execution ids (#1288).** `ResultStore` is addressed by a `ResultReference`, never by an execution id. The reference has two forms, and parsing accepts nothing else:

| Form | Keys | Used for |
|---|---|---|
| `ExecutionSpecific` | `dp:result:<execution_id>` + `:rows`, `:meta` | Every run of the shipped application; always for writes, drafts, probes, checks, captures and tests |
| `Reusable` | `dp:cache:{<64 lower-case hex>}:<fill_id>` + `:rows`, `:meta`; pointer `dp:cache:{<digest>}:current` | One computed content several executions may be bound to |

`callerResultRef` carries the reference's locator. A later reader goes from the execution id to the content only through `ResultBindings.locate` ([Metadata DB §4.74](metadata-db.md#474-execution_result_references)); `ExecutionResults` is the one door every surface uses, and it authorizes before it asks the store.

**The order at success.** The stored result is verified (every row readable, the last one included, an empty result too). The binding and the execution's `SUCCESS` commit in one statement. Then `pipeline_completed`, then `data_ready`. If the metadata database does not confirm the binding, the execution does not report success: an ordinary run fails with `result.storage_unavailable`, and a run whose write was already committed is `SUCCESS` with `result_unavailable` (§8).

**Reuse is off.** Whether one run's content may answer another run is decided by `ResultSharingProvider`, a server-side port. The application wires `NONE`, which grants nothing; no route, header or configuration key reaches it. With a grant, the planner resolves the whole pinned graph and computes a digest over every input of the decision (`ResultIdentity`, version 1, SHA-256 over length-framed typed fields). A pipeline that declares reuse without a grant, and every run the policy does not cover, computes for itself.

**The order for shared content.** The content is verified, published and recorded as succeeded first; then each waiting execution is bound to it under its own authorization, in one transaction with its own `SUCCESS`. A refused binding fails that execution and leaves the content to the others.

**Shared results: one computation and its waiters (#1289).** `ResultFillCoordinator` gives every execution of one digest the same attempt. PostgreSQL decides who computes ([Metadata DB §4.75–§4.80](metadata-db.md#475-result_restore_state)); Redis holds bytes and a pointer that proves nothing.

| When the execution is admitted | Role | What it does |
|---|---|---|
| A finished attempt is alive | hit | Computes nothing and is bound to it |
| An attempt is being computed or published | joined | Waits for exactly that attempt. It takes no fill slot of its own |
| Neither | claimed | Starts the computation and waits for it like everyone else |

- **Claim.** The execution's row, its waiter and the claimed attempt are one transaction, behind a row lock on the digest's head. The targets a later removal may name are registered in it, before any source is read.
- **The computation is the server's, not the request's.** It runs under its own cancellation handle and its own events and statistics. It is bounded by the workspace's `max-concurrent-fills`, not by an execution slot once its initiator left. A cancel, a timeout or a lost stream ends only the execution it was meant for; the computation ends when its last waiter leaves.
- **Lease and fence.** The owner renews its lease every `heartbeat-seconds`; the lease lasts three of them and never passes the attempt's fixed deadline. Every claim takes a new fencing number, and the publication script refuses any other.
- **Publication.** The exact fill and its one expiry are committed (`PUBLISHING`), the script marks the manifest and moves the pointer, then the attempt is recorded (`SUCCEEDED`). Without that record nobody is served. A publication nobody confirmed is settled from that fill's own manifest.
- **A lost instance.** Another instance whose execution waits for the same attempt computes it once more inside the original deadline. When no instance can, the execution ends as `pipeline.execution.instance_lost`.
- **Moved data.** When the generations or the result's eviction generation moved, the decision is made and computed once more; a second move ends as `result.storage_unavailable`, reason `generation_churn`.
- **A failed computation fails its waiters once, with its safe code.** Nothing is retried for an error of the pipeline itself, and the next request starts over.
- **Reading.** A waiter follows its assignment and a reader its binding, never the pointer. Each page asks the primary that the attempt succeeded, was not removed and belongs to the current restore epoch, and Redis that its marker agrees. Either store not answering is `503`.
- **Invalidation.** `invalidate(scope, expectedGeneration)` makes the results of a scope a miss for the next caller and leaves the pages of bound executions alone. `purge(target, reason)` ends every read of what was computed from or for a target at once, pages included, and deletes the bytes after it.
- **A decision inside another execution** (`ResultCallerMode.ParentDecision`) uses a shared result's first page without an execution row of its own; it is audited against its parent.

**The authority lookup may fail.** When the restore state cannot be confirmed while a run is planned, the run computes an isolated result and stays subject to the same access policy.

#### 6.4.3 `output.target: "datasource"` — write-back

The ResultSet is streamed to the external datasource's table via batch INSERT, mediated by `WritebackRunner`:

```kotlin
fun writeback(rs: ResultSet, output: NodeOutput.Datasource, sourceDialect: Dialect): Long {
    val targetPool = datasourceRegistry.poolFor(output.datasource)
    targetPool.connection.use { targetConn ->
        targetConn.autoCommit = false
        try {
            if (output.mode == WriteMode.REPLACE) clearTarget(targetConn, output.table)
            val rowsWritten = streamInsert(rs, targetConn, output.table)
            targetConn.commit()
            return rowsWritten
        } catch (e: SQLException) {
            targetConn.rollback()
            throw mapWriteFailure(e, output)
        }
    }
}
```

`sourceDialect` is the third parameter for the same reason `Staging.stage` takes it ([Staging §3.2](staging.md#32-population)): values must be read through the **source** dialect's canonical mapping, or a `getObject` on a driver-object column ships Java identity text into the target table.

**The `REPLACE` truncate runs under a savepoint.** `TRUNCATE TABLE` falls back to `DELETE FROM` for a dialect that does not support it — but on Postgres a failed statement poisons the entire transaction, so a bare try/catch fallback would commit nothing and report "current transaction is aborted" instead of the real outcome. The runner therefore takes a savepoint before the `TRUNCATE` attempt, releases it on success, and rolls back **to the savepoint** before trying `DELETE`. A missing-table error is rethrown rather than retried as `DELETE`, so it surfaces as itself.

**Target-missing is detected by SQLState, not by message text.** The set is `42S02` (the XOPEN/ODBC spelling — MySQL, MSSQL and H2), `42P01` (Postgres' own `undefined_table`), and `42S03` (H2's table-not-found-with-candidates, raised when a name resolves to nothing but a case-variant of it exists — exactly what a quoted lowercase `output.table` hits against a target whose DDL was upper-folded). Anything else in class 42 is a different syntax/access error and must **not** be reported as a missing table.

As with staging, the ResultSet is consumed entirely inside the `use` block, and every identifier the runner interpolates (`output.table`, column names taken from ResultSet metadata) is validated and quoted per the identifier-safety rules in [Staging §4.5](staging.md#45-identifier-safety-normative) — the sketch above elides the quoting for readability.

**Quoting is in the TARGET dialect's vocabulary** (087, correcting the 2026-09-07 contract audit's §c defect): the write-back routes through `DialectAdapter.quoteIdentifier` ([Datasources §7B](datasources.md#7a-schema-introspection)) — backticks for MySQL, `[...]` brackets for MSSQL, the doubled `"` everywhere else. It used to emit `"…"` unconditionally, which is the SQL standard and is **wrong on MySQL** unless the server's `sql_mode` carries `ANSI_QUOTES` — which the adapter cannot know and which is not in the default mode. `INSERT INTO "orders" ("order") VALUES (?)` against a stock MySQL is a syntax error, because the server reads those as string literals; the failure is invisible until a write-back needs quoting at all, i.e. until a table or column is named like a reserved word. The tempdb `CREATE TABLE … AS` of §6.4.1 is unchanged: its target is the staging engine (H2 or DuckDB), whose vocabulary IS the doubled `"`. Rows written are the **sum of the per-statement counts** returned by `executeBatch()`, not the length of that array (`SUCCESS_NO_INFO` counts as one row; `EXECUTE_FAILED` counts as none).

The target table must already exist (created by a preceding DDL node in the pipeline, or pre-existing in the datasource). v1.1 will add `output.auto_create: true` to emit `CREATE TABLE IF NOT EXISTS` from ResultSet metadata.

Failure modes:
- Target table missing → `pipeline.node.writeback_target_missing`.
- INSERT failure (constraint violation, type mismatch, etc.) → `pipeline.node.writeback_failed` (transaction rolls back).
- Target datasource not registered at runtime → `pipeline.node.datasource_not_found`.
- A rollback that itself fails is logged and dropped — letting it escape would replace the real cause with a secondary one the author cannot act on.

### 6.5 Reading upstream data

When a downstream node's SQL references upstream tables (e.g., `SELECT * FROM stg_orders`), it runs against the per-execution tempdb instance. The table exists because the upstream DQL node created it in §6.4.1.

**No cross-node data passing via Context.** Upstream data lives in tempdb tables (or, for write-back nodes, in external datasource tables); downstream templates reference those tables by name. Context carries only input parameters and calculator outputs. A SCRIPT node reads the same staged tables through the staging read cursor (§6.3.4) rather than through SQL, and a `value`-mode SCRIPT's Context key joins §7's tiers exactly like a calculator's.

### 6.6 Pipeline composition: `direct` delivery, slots, and cancellation

A `PIPELINE` node runs its child as a real, separate execution through the internal execution service — never HTTP — with three executor-level consequences, all carried on `ExecuteRequest` (lineage fields `parentExecutionId` / `parentNodeId` / `rootExecutionId` / `compositionDepth`, and `directSink`; the persisted columns are [Metadata DB §4.6](metadata-db.md)).

**`direct` result delivery.** A child request can carry a `DirectResultSink`. When it does, the child caller node's ResultSet is **not** materialized into the Redis result store (§6.4.2): it streams synchronously to the sink instead, with schema and rows decoded through the same `ResultRowReader` path `ResultStore.materialize` uses, so both modes see identical wire values. Nothing is written to Redis, there is no cursor, and the result is not re-fetchable after consumption — re-running the child is the recovery path. The node reports `rowsOut` = the delivered row count with `callerResultRef = null`, so the child's success path emits no `data_ready` (§4.1). The mode is internal-only; REST/MCP callers already have SSE + the cursor. The store side of the contract is `ResultStore.materializeRows(executionId, schema, rows, ttlSeconds)`, which stores an **already-decoded** schema + rows under exactly the §6.4.2 rules — same key layout, during-drain size cap, fixed expiry — so a parent PIPELINE node whose own `output.target` is `"caller"` can re-publish a child's streamed rows as an ordinary cursor result.

**Root-only concurrency slots.** Only a *root* execution takes an execution slot (§5.1 step 2, §5.3). A child request — one carrying `rootExecutionId` — skips slot admission entirely: a parent holding a slot while its children queued for their own would deadlock any family larger than the cap. Composition volume is instead bounded by the composition-depth guard and the per-pipeline node cap.

**Family cancellation.** Cancellation flags stay keyed per execution id (`dp:cancel:{execution_id}`, §8.3.1). A child execution reads **two** flags on the poll tick and at every node boundary — its own and its root's. Cancelling any ancestor therefore stops every descendant (children are never left running after their parent stops), while a child's own flag still stops it alone.

**The wiring (2026-08-17).** `web`'s `SubPipelineExecutionRunner` implements the `SubPipelineRunner` port: it loads the pinned child body by name+version (soft-deleted pipelines still resolve — D7), builds the child `ExecuteRequest` with the parent's principal (D9), the lineage fields, `triggeredVia = PIPELINE` and `compositionDepth = parent + 1` (refusing beyond `datapipelines.pipelines.max-composition-depth` with `pipeline.node.composition_depth_exceeded` — the runtime backstop to §12.9's static check), and a recording emitter so the child's rows land in execution history (D6). The `directSink` adapter per the node's own `output` target: `tempdb` stages the child's decoded rows into the PARENT's tempdb (`Staging.stageRows`, staging §10), `caller` re-publishes them under the parent's execution id (`ResultStore.materializeRows`) — or, when the parent execution is itself a `direct` child, streams them onward to its own invoker's sink, exactly like a DQL caller node under `direct` delivery — `datasource` writes them back (`WritebackRunner.writebackRows`). A failed child fails the parent node fail-fast with `pipeline.node.child_execution_failed`; the detail carries the child's error code, its failed node, and the child execution id. The node's `NodeResult`/`NodeStats` gain `childExecutionId` (serialized `child_execution_id`, omitted for every other node type), which is also how the parent's `node_completed` SSE event links to the child's stream ([REST API §6.4.3](rest-api.md#643-node_completed)).

---

## 7. Node Stats Collection

### 7.1 `NodeResult` — the executor's in-flight per-node value

`NodeResult` is what a node coroutine returns (§5.2). It is an **internal** type: it never crosses the wire.

```kotlin
data class NodeResult(
    val nodeId: String,
    val status: NodeStatus,             // SUCCESS for a returned NodeResult; FAILED/ABORTED are synthesized
    val rowsOut: Long,                  // rows staged / written back / materialized; 0 for DDL
    val bytesOutEstimate: Long,         // estimated encoded size; -1 when not measurable
    val startedAt: Instant,
    val completedAt: Instant,
    val durationMs: Long,
    val callerResultRef: String?,       // Redis KEY of the stored caller result — never a live ResultSet
    val childExecutionId: UUID? = null  // PIPELINE nodes only: the spawned child execution (§6.6)
) {
    companion object {
        fun of(
            nodeId: String,
            rowsOut: Long,
            startedAt: Instant,
            callerResultRef: String? = null,
            bytesOutEstimate: Long = NOT_MEASURED,   // = -1
            completedAt: Instant = Instant.now()
        ): NodeResult = /* status = SUCCESS, durationMs computed from startedAt..completedAt */

        const val NOT_MEASURED = -1L    // the "not measured" sentinel for rowsOut / bytesOut
    }
}
```

**Where `rowsOut` comes from, by node shape.** Staged (`stage()`) → `StageResult.rowsStaged`. Caller → `StoredResult.totalRows`. Write-back → the summed batch counts (§6.4.3). DML → `executeUpdate()`. DDL → `0`. **A `tempdb`→`tempdb` CTAS node is the exception**: `executeUpdate` on `CREATE TABLE … AS` returns `0` on H2, so `rowsOut` there is a post-create `SELECT COUNT(*)` over the new table, taken inside the same `withConnection` block (§6.4.1). Reporting the driver's `0` would put a silent lie in every `node_completed` payload and in `node_stats_json` for the commonest node shape there is. The honest bound: because the rendered SQL is author-authored and H2 accepts multiple statements, an author who appends their own `INSERT` can still influence that number — so `rowsOut` on this shape means "rows in the table when the node finished", not a tamper-proof count of the projection.

**`callerResultRef` is a reference, not data.** It is the Redis key produced by `ResultStore.materialize` (§6.4.2). By the time a `NodeResult` exists, the node's source connection and `ResultSet` are already closed. Nothing downstream may hold a JDBC cursor.

### 7.2 `NodeResult` → `NodeStats`

`NodeStats` is the **wire-facing** projection reported in `pipeline_completed` / `pipeline_failed` / `execution_aborted` payloads and persisted to `pipeline_executions` ([Metadata DB](metadata-db.md)). One `NodeStats` per node in the DAG — including nodes that never produced a `NodeResult`:

| Node outcome | Source of the `NodeStats` row |
|---|---|
| Succeeded | Projected from its `NodeResult` (`rowsOut`, `bytesOutEstimate`, timings). `callerResultRef` is **not** projected — the result cursor is carried by `data_ready`, not by stats. |
| Failed | Synthesized from the `NodeExecutionException` — `status = FAILED`, `rowsOut`/`bytesOut` = `-1`, plus `errorCode` / `errorMessage`. |
| Never started (dependency failed, or execution cancelled first) | Synthesized — `status = ABORTED`, `rowsOut`/`bytesOut` = `-1`, no timings. |
| Stopped mid-flight by the execution ending | Synthesized — `status = ABORTED`, `rowsOut`/`bytesOut` = `-1`, `startedAt` retained, **plus `errorCode`/`errorMessage`** carrying what the node actually hit. See below. |

```kotlin
data class NodeStats(
    val nodeId: String,
    val status: NodeStatus,             // SUCCESS / FAILED / ABORTED
    val startedAt: Instant?,
    val completedAt: Instant?,
    val durationMs: Long,
    val rowsOut: Long,                  // -1 for failed/aborted
    val bytesOut: Long,                 // -1 for failed/aborted; estimated
    val errorCode: String?,             // present on FAILED
    val errorMessage: String?,
    val childExecutionId: UUID? = null  // PIPELINE nodes only (§6.6); serialized child_execution_id, omitted otherwise
)

enum class NodeStatus { SUCCESS, FAILED, ABORTED }
```

`ABORTED` = the node did not fail on its own merits. Usually that means it never started — a dependency failed, or the execution was cancelled (§8.3) before it ran.

**An `ABORTED` row MAY carry `error_code` / `error_message`.** When the executor stops a node that was *mid-flight* — `Statement.cancel()` fired to serve a `DELETE`, a disconnect, or the timeout unwind — the driver raises on the thread blocked in `executeQuery`. That exception is a *consequence* of the decided outcome, not an independent failure, so no `node_failed` event is emitted for it (§8.3 says a cancellation carries no error code, and §10 allows exactly one terminal event). But the reason is still recorded in stats: without it, a terminal snapshot shows a bare `ABORTED` and an operator cannot tell a clean interrupt from one that hit something else on the way out.

The two are distinguishable on the wire: **`started_at` is non-null** on an aborted-with-cause row and null on a never-started one. `completed_at` is null and `duration_ms` is `0` on both. The status stays `ABORTED` deliberately — reporting `FAILED` with `pipeline.node.query_execution_failed` would be the same mislabel at stats level that §8.3 forbids at event level.

It is fired from exactly two places, both in the executor: the abort funnel (a failure raised while `CancellationHandle.abortReason` is already set), and the suppressed cancel-driver-error path (a failure raised while the scope is unwinding with an outcome already decided). Every other failure is a plain `FAILED` row with its `node_failed` event.

The pipeline aggregates these into the response:

```json
"node_stats": [
  {"node_id": "fetch_orders", "status": "SUCCESS", "started_at": "...", "completed_at": "...", "duration_ms": 1266, "rows_out": 12453, "bytes_out": 4567890},
  {"node_id": "fetch_customers", "status": "SUCCESS", "started_at": "...", "completed_at": "...", "duration_ms": 850, "rows_out": 5400, "bytes_out": 1200000},
  {"node_id": "revenue_by_customer", "status": "SUCCESS", "started_at": "...", "completed_at": "...", "duration_ms": 200, "rows_out": 4500, "bytes_out": 800000},
  {"node_id": "final_report", "status": "FAILED", "started_at": "...", "completed_at": "...", "duration_ms": 60, "rows_out": -1, "bytes_out": -1, "error_code": "pipeline.node.query_execution_failed", "error_message": "..."}
]
```

### 7.3 The Context snapshot — `pipeline_executions.parameters_json`

072 (calculators design §0.5). The terminal UPDATE writes the **fully resolved execution Context** into `parameters_json`: org config, the platform keys, the declared parameters after defaulting, the execute-time inputs (declared parameters and caller-supplied calculator keys), and every `CALCULATOR` node's output — everything the nodes actually saw.

The organization tier contributes `org_locale` to each run and contributes `org_currency_code` when configured. A pipeline that supplies either name through a higher-precedence tier records the value and type the nodes used.

**The column name is historical.** It held the request's `parameters` object as the caller sent it, which was the whole Context when the Context was only parameters. It is not renamed because a rename is a migration, a re-read of every consumer and a break for anything already querying it, in exchange for a better name — and this sentence is cheaper. [Metadata DB §4.6](metadata-db.md#46-pipeline_executions) says the same thing beside the column.

Why the snapshot is worth a column at all: without it a completed execution cannot answer *what fiscal quarter did this run report on?* The parameters the caller sent do not contain the answer — a calculator computed it, from configuration that may since have changed. An execution record that cannot reproduce its own inputs is a record you cannot audit, and a promoted pipeline whose numbers are questioned a month later is exactly when it is asked.

Written from the terminal event (`pipeline_completed` / `pipeline_failed` / `execution_aborted`), each of which carries the snapshot, so the executor stays free of the database. A serialization failure leaves the insert-time value in place rather than losing the terminal UPDATE with it.

Per-node, a `CALCULATOR` node's `NodeStats` also carries `context_key` and `context_value` (§7.2) — or, on a multi-output kind (121), `context_values` with every key the one evaluation wrote, the single pair staying byte-identical — so the run detail page and `executions_get` show what each calculator produced without reading the whole snapshot.

Per-node, a SCRIPT node's `NodeStats` also carries (7c, #7 — record §5.5): **`rows_in`** (rows read from the table inputs — no node reported an input count before), **`rows_rejected`** (rows the function rejected into the rejects table) and **`invariants_checked`** (how many invariants ran after the last batch; `0` when the template declares none and the node streams without a read-back). All three are additive and omitted for every other node type, and a value-mode SCRIPT reports `context_key`/`context_value` — and `provided_by` on the caller-supplied skip — exactly like a calculator.

A parent PIPELINE node's explicit `parameters` mapping, whether a literal or a scalar `${ref}`, supplies a child value-mode SCRIPT key under the same rule: the child's pinned output contract gates the value, evaluation is skipped, and stats report `provided_by: "caller"`. Object/list references remain refused at composition resolution.

**A calculator the caller supplied the key for is SKIPPED, not evaluated** (078, owner ruling 2026-09-05 — tier order org < platform < parameters < caller-supplied calculator keys < calculator outputs). Its stats row still carries `context_key` and `context_value` — the SUPPLIED value, read from the live Context — plus `"provided_by": "caller"` (absent otherwise, never null), so a run record distinguishes "the caller said 7" from "the kind computed 7". A calculator that RUNS `put()`s its key and wins over everything below tier 5, exactly as before. 121: for a multi-output node the rule is all-or-nothing — EVERY key supplied and the node is skipped (the supplied values in `context_values`, `provided_by` one field on the node); a proper subset never reaches the executor, refused at the bind with `pipeline.execution.calculator_keys_partial`.

---

## 8. Error Propagation

### 8.1 Exception hierarchy

```kotlin
// Extends the shared base from `typesystem` (module-structure §4.3), NOT RuntimeException
// directly: DatapipelinesException is what carries the `code` / `details` the unified error
// response is built from, and every module's exceptions extend it. Extending RuntimeException
// would leave the executor as the one module whose failures the global handler cannot render
// structurally. (DatapipelinesException is itself a RuntimeException, so §8.1's original
// intent is preserved.)
sealed class PipelineException(
    code: String,
    message: String,
    details: Map<String, Any?> = emptyMap(),
    cause: Throwable? = null
) : DatapipelinesException(code, message, details, cause)

// `cause` is passed to the base constructor — NOT redeclared as a `val`.
// Shadowing it would hide the real cause from stack traces and logging.
class NodeExecutionException(
    val nodeId: String,
    val errorCode: String,
    val errorDetails: Map<String, Any?>,
    cause: Throwable
) : PipelineException("Node $nodeId failed ($errorCode): ${cause.message}", cause)

class PipelineExecutionFailed(
    val failedNodeId: String,
    val errorCode: String,
    val errorDetails: Map<String, Any?>
) : PipelineException("Pipeline aborted: node $failedNodeId failed ($errorCode)")

class PipelineTimeoutException(
    val timedOutNodeId: String?,          // null if no node was mid-flight when the timeout fired
    val elapsedMs: Long
) : PipelineException("Pipeline timed out after ${elapsedMs}ms")

class PipelineConcurrencyLimitException(
    val scope: LimitScope,                // PER_USER or GLOBAL
    val limit: Int                        // the limit that refused it — the operator's next question
) : PipelineException(/* pipeline.execution.concurrency_limit */)

enum class LimitScope(val wire: String) { PER_USER("per_user"), GLOBAL("global") }

// Cancellation, not failure — see §8.3. Reason values match the SSE payload
// (REST API §6.4.8): client_disconnect | cancelled | shutdown.
class ExecutionAbortedException(
    val reason: AbortReason
) : CancellationException("Execution aborted: $reason")

enum class AbortReason { CLIENT_DISCONNECT, CANCELLED, SHUTDOWN }
```

Construction rules (these are the shapes §5.2 actually throws):

- `NodeExecutionException` is built at the failure site in `executeNode`, from the mapped error code (§8.2) and the original exception as `cause`.
- `PipelineExecutionFailed(failedNodeId, errorCode, errorDetails)` — the three-argument form is the only form; the outer handler builds it from the `NodeExecutionException` it caught.
- `PipelineTimeoutException` is produced when `withTimeout` throws `TimeoutCancellationException`, and maps to `pipeline.execution.timeout` (status `FAILED`).
- `ExecutionAbortedException` extends `CancellationException` so structured concurrency unwinds normally; it maps to no error code — the execution ends `ABORTED` and emits `execution_aborted`.

### 8.2 Error code mapping

`mapToErrorCode(e)` (§5.2) resolves an internal exception to a code from the single catalog, [Pipeline Contract §13](pipeline-contract.md#13-error-code-catalog). This doc defines no codes of its own.

| Internal condition | Error code |
|---|---|
| `SQLException` during connection acquire | `pipeline.node.datasource_connection_failed` |
| `SQLException` during query execution | `pipeline.node.query_execution_failed` |
| `SQLException` arriving after the statement's own JDBC query timeout elapsed (the driver cancelled it) | `pipeline.node.query_timeout` — raised by the cancellation handle, which alone holds the statement's timeout and the clock around the driver call; classified by elapsed time because every driver spells the cancel differently (H2/Postgres `57014`, DuckDB `INTERRUPT Error`, MySQL `SQLTimeoutException`, MSSQL `HYT00`). An abort in flight is never relabelled — §8.3, a cancelled run carries no code |
| Freemarker render error | `pipeline.node.template_render_failed` |
| Template not found at runtime | `pipeline.node.template_not_found` |
| Datasource not found at runtime | `pipeline.node.datasource_not_found` |
| Datasource readonly at runtime (live-entry backstop) | `pipeline.node.datasource_readonly` |
| Staging insert failed (generic) | `pipeline.node.staging_failed` |
| Write-back target table missing | `pipeline.node.writeback_target_missing` |
| Write-back INSERT failed (constraint, type mismatch — transaction rolled back) | `pipeline.node.writeback_failed` |
| Staging type overflow — a row value exceeds its staged column's precision or type. On DuckDB each value is checked against its column before it is appended, never a silent `NULL` ([Staging §8.5](staging.md#85-the-duckdb-engine)) | `pipeline.staging.value_overflow` |
| Staging precision overflow — H2 refuses a declared precision above 100,000 and maps an exact-unsized `BIGDECIMAL` to `DECFLOAT(100000)`. DuckDB refuses a column of declared precision above 38, or an exact-unsized numeric column, before the `CREATE TABLE`: `CAST` the source to `DECIMAL(p, s)` with `p ≤ 38`. A row value wider than it was staged for raises the separate value code ([Staging §8.5](staging.md#85-the-duckdb-engine)) | `pipeline.staging.precision_overflow` |
| Staging instance creation failure | `pipeline.staging.creation_failed` |
| Staging cleanup failure in `finally` — an H2 table drop or connection close, a DuckDB root close or a file, WAL, spill directory or marker deletion, or a failed dead-owner sweep deletion. Logged; cleanup is secondary and preserves the execution outcome ([Staging §8.5](staging.md#85-the-duckdb-engine)) | `pipeline.staging.cleanup_failed` |
| Configured staging engine not on the classpath | `pipeline.staging.engine_unavailable` |
| Per-execution staging memory limit hit — H2 measures JVM-wide used heap; DuckDB can refuse a buffer allocation at its locked `memory_limit` during a drain or SQL execution. On both engines the executor's threshold check after each write (§6.4.1) raises it too ([Staging §8.5](staging.md#85-the-duckdb-engine)) | `pipeline.staging.memory_limit_exceeded` |
| DuckDB scratch exhausted at setup — live reservations hold the remaining bytes of the aggregate. A standalone execution fails before opening a file and can retry after release; for a delivery `LakeExecutionSetup` translates this one refusal into an unavailable reservation, delivery admission polls within the remaining `admission.lease-wait-seconds` budget, and the execution fails `lake.capacity.busy` if it expires ([Staging §8.5](staging.md#85-the-duckdb-engine)) | `pipeline.staging.scratch_exhausted` |
| DuckDB scratch blocked at setup — the request exceeds the aggregate less unvouched crash leftovers, even with every live reservation released. Standalone runs and deliveries fail at once, before any file exists. An operator must clear the scratch directory under `<java.io.tmpdir>/dp-staging` while no instance uses it, or raise `scratch-bytes` and restart; retrying alone cannot help ([Staging §8.5](staging.md#85-the-duckdb-engine)) | `pipeline.staging.scratch_blocked` |
| DuckDB scratch limit exceeded — during node execution a spill exceeds `max_temp_directory_size`, or the sum of the database file, WAL and spill tree (any append-writer sub-scratch included), measured after a write, exceeds the reservation. Reduce the footprint or size the reservation for this workload ([Staging §8.5](staging.md#85-the-duckdb-engine)) | `pipeline.staging.scratch_limit_exceeded` |
| Invalid/duplicate source column name for a staged table | `pipeline.staging.invalid_column_name` |
| Staged `CREATE TABLE` targets a name already staged in this execution | `pipeline.staging.table_already_exists` |
| Caller result exceeds `datapipelines.result.max-size-bytes` | `result.too_large` |
| Redis unavailable while materializing the caller result | `result.storage_unavailable` |
| Execution slot unavailable (per-user or global) | `pipeline.execution.concurrency_limit` |
| Overall execution timeout (`withTimeout` fired) | `pipeline.execution.timeout` |
| Executor-internal failure with no more specific code | `pipeline.execution.aborted` |

**The table applies only to raw driver and unknown exceptions.** A collaborator that raises a `DatapipelinesException` has already chosen its catalog code — the template engine's `template_not_found` vs `template_render_failed` split, staging's `value_overflow` / `precision_overflow` / `memory_limit_exceeded` / `invalid_column_name` / `scratch_limit_exceeded`, the result store's `too_large` / `storage_unavailable`. That code always wins; re-deriving one from the exception's Java type would silently overwrite a precise code with a coarser one. What the mapper adds in that case is only the structured detail (`node_id`, `phase`).

**SCRIPT failures are carried codes by construction (7c).** The §13.18 family ([Pipeline Contract §13.18](pipeline-contract.md#1318-script)) — `pipeline.script.input_contract_violation` / `input_too_large` / `evaluation_failed` / `timeout` (504; the engine's own bound, with `pipeline.node.timeout` the outer backstop) / `resource_limit` / `pool_exhausted` (503) / `row_shape_mismatch` / `value_type_mismatch` / `precision_lost` / `value_too_large` / `invariant_failed` / `invariants_too_large` / `rejects_strict` — is raised by the script pool, the type gate and the script runner as `DatapipelinesException`s, so each reaches the node failure record with its own code and detail (batch and row number on the gate refusals, the invariant's name and message, the reject count and first ten reasons on `rejects_strict`), and nothing in this table re-maps it. **Exception — an execution that carries a structured request body (#1038):** the executor bounds every failure it records, on that execution and on every child it starts, to the code, the node context and a fixed set of metadata keys (`node`, `node_id`, `phase`, `rule`, `reason`, `rejected`, `batch`, `row`, `rows`, `max_input_rows`, `sql_state`, `vendor_code`, `execution_id`): the message is the code, and the invariant's name and message, the reject reasons, engine and driver text, rendered SQL and the exception chain never reach `node_failed`, `pipeline_failed`, `error_json`, `node_stats_json`, the stream, a replay or the logs, and a script `console` line keeps its level but not its text (`BoundedFailure`).

For anything else, the **phase** the node was in is what disambiguates: a `SQLException` is the same class whether it surfaced acquiring a connection (`datasource_connection_failed`), executing (`query_execution_failed`), staging (`staging_failed`) or writing back (`writeback_failed`), so the phase is carried explicitly rather than guessed from the message. Reflected driver text is bounded at 2000 characters before it is copied into `MappedError` — H2, MSSQL and Oracle append the whole failing statement to `SQLException.message`, and that string otherwise propagates into `node_stats_json`, both SSE payloads, the Postgres `error_json`, and every log line that prints it.

**Runtime identifier refusals report a *phase* code, never a validation one.** A generated identifier that fails the identifier rule mid-execution surfaces as `pipeline.node.staging_failed` (the tempdb CTAS table name) or `pipeline.node.writeback_failed` (the write-back table name); a bad staged **column** label surfaces as `pipeline.staging.invalid_column_name`. There is deliberately **no** `pipeline.validation.invalid_identifier` row in this table: that code is save-time and HTTP-400 ([Pipeline Contract §12](pipeline-contract.md#12-validation-rules)), and raising it from a running execution would make §8.2 incoherent and send an operator looking for a bad request that does not exist. Save-time validation remains the primary guard — these paths are defence in depth, and when defence in depth fires it must speak the executor's vocabulary.

**The readonly backstop exists FOR the flip window (workspaces design §6 layer 2a, D10).** A pipeline is saved against a datasource that is writable *at save time*; the operator (or a restore, or manual SQL) flags the datasource `is_readonly` afterwards; the stored version keeps running. Blocking the flip on references would make readonly un-adoptable on any datasource in use — so the executor re-checks the **live** registry entry at node execution time, deliberately past the datasources §6.3 metadata cache (a row-level flip never crosses the save boundary that invalidates the cache, so the cached entry would otherwise outlive the flip by up to the 60s TTL). The check fires on the three and only three write shapes — a `DML`/`DDL` node's `source`, resolved in the node runner before a connection is leased, and any node's `output.target: "datasource"`, resolved in the write-back shell both row sources (cursor and already-decoded composition rows) funnel through — and raises `pipeline.node.datasource_readonly`, an HTTP-500 sibling of `datasource_not_found` with the same shape. DQL reads and everything `tempdb` are untouched. A PIPELINE node's children need no separate mechanism: each child node executes through the same node runner and write-back shell in its own execution, so it passes the same backstop. This is the runtime half of a contract whose save-time half ([Pipeline Contract §12.5](pipeline-contract.md#125-datasource-validations)) the stored version may legitimately predate — which is exactly why the backstop reads the registry per execution rather than trusting anything captured at build or validation time.

**Read-only paths run their DQL in a per-lease read-only mode where the database can enforce it (#463, owner ruling 2026-11-10 option A).** Dashboard sources (refresh and draft preview alike) and published GET endpoints send `ExecuteRequest.readOnly = true`, and every child a PIPELINE node composes under them inherits it (`NodeExecutionContext.readOnly`), so a child is never the way around it. On such a run, each `DQL` node's datasource statements run inside `ReadOnlyConnectionMode.within` on the leased connection — the mode encloses the whole query, its streaming and its commit; `DML`/`DDL` nodes, write-back targets and everything `tempdb` are untouched (on these paths the read-only rule already refuses the first two at save and serve time). For a `DATABASE` dialect, the lifecycle guarantee on every path is that the connection is restored to exactly the state it was leased in before it goes back to the pool (roll back an open transaction, undo the mechanism to its captured value, restore autocommit), and a connection whose restore fails is evicted, never lent again. An entry the database refuses fails the node closed with `pipeline.node.datasource_connection_failed`; a write the database refuses inside the mode is `pipeline.node.query_execution_failed` with the database's `sql_state`; a restore failure after a query that returned is `pipeline.node.commit_failed`. **Behaviour change:** the measured write-shaped DQL — a data-modifying CTE on Postgres, a function that inserts on MySQL, and `INSERT … RETURNING` on SQLite — now fails on those read-only paths. These measurements establish refusal of those writes; they do not classify every SQL operation. **The honest limit:** a `DECLARATIVE_ONLY` dialect runs the block as it is, and its guarantee stays the read-only rule plus a SELECT-only database user ([Datasources §5.7](datasources.md#57-readonly-datasources-flag-semantics-and-enforcement-layers)); LAKE is fixed there because its enforcement surface is the managed-table gate (a separate follow-up), ORACLE because its driver is opt-in, and MSSQL by the fixed scope decision independently of its host-gated experiment. MSSQL's experiment ran on the measured x86_64 host: the JDBC flag still allowed a write, and `SET TRANSACTION READ ONLY` was rejected as syntax rather than enforcing read-only. The non-fixed rows below are measurements on the pinned driver (`ReadOnlyConnectionModeIntegrationTest`, `ReadOnlyConnectionModeEmbeddedTest`); LAKE, ORACLE and MSSQL are explicitly fixed limits. `ReadOnlyEnforcementSpecDriftTest` holds every row to the object's own:

| Dialect | Enforcement | Mechanism |
|---|---|---|
| `POSTGRES` | `DATABASE` | `setReadOnly(true)` in a transaction the mode owns |
| `ORACLE` | `DECLARATIVE_ONLY` | none (fixed) |
| `MSSQL` | `DECLARATIVE_ONLY` | none (fixed) |
| `MYSQL` | `DATABASE` | `setReadOnly(true)` |
| `H2` | `DECLARATIVE_ONLY` | none (measured) |
| `DUCKDB` | `DECLARATIVE_ONLY` | none (measured) |
| `SQLITE` | `DATABASE` | `PRAGMA query_only = ON` |
| `LAKE` | `DECLARATIVE_ONLY` | none (fixed) |

What the measurements found (2026-11-12): pgjdbc enforces `setReadOnly(true)` only inside a transaction (under autocommit it enforces nothing), so the mode switches autocommit off for the block and owns that transaction — the refusal is SQLState `25006`. Connector/J turns the flag into a server-side read-only session: the server refuses a write inside a statement with error `1792` (SQLState `25006`); a bare `INSERT` is refused by the driver itself before the server sees it. sqlite-jdbc refuses `setReadOnly` after connect, and `PRAGMA query_only = ON` makes the engine refuse writes (`SQLITE_READONLY`); the mode reads the pragma back itself, because the JDBC flag never reports it. H2 accepts and reports `setReadOnly(true)` and still writes, in and out of a transaction; DuckDB's driver refuses `setReadOnly` at the connection level.

Cancellation (§8.3) is deliberately absent from this table: an aborted execution reports status `ABORTED` via `execution_aborted` and carries **no** error code.

### 8.3 Cancellation

Cancellation is a first-class path, not a side effect of failure. Three triggers produce it, all converging on the same mechanism:

> A fourth `ABORTED` source exists but is **not** a cancellation: the crash sweep ([Metadata DB §8](metadata-db.md#8-operational-jobs)) flips RUNNING executions whose instance died. Nothing runs anymore, so there is no statement to cancel and no `execution_aborted` event — only the persisted status changes (recorded as `pipeline.execution.instance_lost`).

| Trigger | Initiated by | `execution_aborted.reason` |
|---|---|---|
| `DELETE /api/v1/executions/{id}` ([REST API §10.4](rest-api.md#104-cancel-execution)) | The owner (or an `admin`) | `cancelled` |
| SSE consumer gone longer than `datapipelines.sse.disconnect-grace-seconds` ([REST API §6.8](rest-api.md#68-client-disconnect)) | The SSE layer's grace timer | `client_disconnect` |
| Server shutdown drain ([Deployment](deployment.md)) | Lifecycle hook | `shutdown` |

**A descendant stopped by an ancestor ends ABORTED, never FAILED.** Cancelling an
execution cancels the coroutine scope its children's executions run in, so an
in-flight PIPELINE node's child is stopped by machinery it did not decide for itself:
the child records `ABORTED`, carrying the family's abort reason when the ancestor was
cancelled (a `DELETE`'s `cancelled` survives onto every descendant's row), and
`cancelled` when the ancestor *timed out* — there is no catalogued reason for "an
ancestor timed out", and `FAILED` would misattribute the stop to the child's own
pipeline. The same holds for an ancestor's expired deadline arriving as a plain
cancellation: the descendant distinguishes "my deadline" (timeout → FAILED) from "an
ancestor's" (scope no longer active → ABORTED) by scope liveness, not by exception
shape.

#### 8.3.1 The registry

```kotlin
interface CancellationRegistry {
    fun register(executionId: UUID): CancellationHandle
    fun deregister(executionId: UUID)
    fun cancel(executionId: UUID, reason: AbortReason): Boolean   // false if unknown/terminal
    fun cancelAll(reason: AbortReason)                            // shutdown drain
}

interface CancellationHandle {
    fun bind(job: Job)                        // the execution's root Job

    /** The reason this execution was cancelled, or null while it is still running. */
    val abortReason: AbortReason?

    /** Interrupts every registered Statement WITHOUT marking the execution aborted — §5.3. */
    fun cancelStatements()

    /** Registers [stmt] against [nodeId] for the duration of [body], then deregisters it. */
    suspend fun <T> withStatement(nodeId: String, stmt: Statement, body: suspend () -> T): T

    /** The cancel latch, re-read on the executing thread immediately before the driver call — §8.3.2. */
    suspend fun <T> whileExecuting(nodeId: String, stmt: Statement, driverCall: () -> T): T
}

/** The cross-instance half: the Redis flag a DELETE writes and the executing instance polls. */
interface CancellationFlags {
    fun request(executionId: UUID, reason: AbortReason, ttlSeconds: Long)
    fun read(executionId: UUID): AbortReason?     // null when unset OR when Redis could not be read
    fun clear(executionId: UUID)                  // the executing instance's cleanup, in `finally`
}
```

Three notes on this surface, all load-bearing:

- **`withStatement`'s `body` is `suspend () -> T`**, where v1.2 wrote `() -> T`. It has to be: the caller node's drain into the result store runs inside this block (§6.4.2) and is suspending Redis I/O. A non-suspending signature would force a `runBlocking` inside a coroutine.
- **`abortReason` is public on the handle** because the failure funnel reads it: a failure raised *outside* a registered statement — staging, the result-store drain, write-back — can land while the execution is already aborting, and `node_failed` must not be emitted for it (§10 allows one terminal event, and an `execution_aborted` is already on its way). The node is then recorded `ABORTED`-with-cause (§7.2) rather than `FAILED`.
- **`cancelStatements()` is step 1 of §8.3.2 without step 2** — statements interrupted, no abort reason set. It is what the timeout path uses (§5.3) and what the failure path uses to stop running siblings (§8.3.3). Reusing `cancel(...)` there would relabel every timeout as a cancellation.
- **`whileExecuting` wraps the blocking driver call, and every one of them goes through it** — the datasource DQL/DML/DDL paths and the four tempdb ones. Registering a statement is not the same as the driver holding a command, and the gap between them is where a cancel is lost (§8.3.2, "The registration window"). It reads BOTH the handle's `abortReason` and the coroutine's own liveness: the registry's `cancel()` sets the reason before it cancels the root job, while `cancelStatements()` sets no reason at all — and that second read is what carries the guard onto a composed **child** execution, whose own handle the family's cancel never touches.

`withStatement` refuses to register a statement for an execution that has *already* been cancelled (re-checking after the put, so a `cancel()` that swept the map cannot leave an uninterruptible statement behind), and converts a cancel-induced driver error into `ExecutionAbortedException` — carrying the original as a **suppressed** exception, so §7.2 can still record what the node hit.

Every in-flight node holds exactly one registered `Statement` (§6.3). The registry is per-instance and in-memory, but **cancellation requests travel through Redis** so `DELETE /executions/{id}` works from ANY instance (the standard deployment has no sticky sessions):

1. The instance receiving the `DELETE` verifies the execution exists and is `RUNNING`, writes the key `dp:cancel:{execution_id}` = the `AbortReason` wire value to Redis (TTL = `datapipelines.executor.execution-timeout-seconds`), and returns `204`. It then also tries the local registry, so the common same-instance case cancels with no poll latency at all.
2. The **executing** instance reads that key on its per-execution poll tick (`datapipelines.sse.heartbeat-interval-seconds`, default 15s) and at every node boundary, and on a hit runs the full local cancel below (§8.3.2) — `Statement.cancel()` included, since the registry is local to it.
3. The executing instance clears the key in its `finally` (§5.1 step 15). A failed clear is logged and dropped: the key carries a TTL and expires on its own, and failing an otherwise-successful execution's cleanup over it would be strictly worse. Symmetrically, a Redis fault while *reading* the flag is not "cancel" — it logs and the next tick retries.

Worst-case cancellation latency is therefore ~one heartbeat interval; the common same-instance case (SSE disconnect grace, local `DELETE`) cancels immediately. Push-based fan-out (Redis pub/sub) is a ROADMAP refinement, not needed for correctness.

#### 8.3.2 Order of operations

`cancel(executionId, reason)` does, in this order:

1. **`Statement.cancel()` on every registered statement**, from the caller's thread — *before* touching coroutines. This is what actually interrupts a long-running query on the source database; the driver raises an `SQLException` on the thread blocked in `executeQuery`. Cancelling the coroutine first would only unblock the JVM side and leave the query running on the source server.
2. **Cancel the execution's root `Job`** with `ExecutionAbortedException(reason)`. Structured concurrency unwinds every node coroutine; `use` blocks release connections; pending nodes never start.
3. **Emit `execution_aborted`** (terminal event, [REST API §6.4.8](rest-api.md#648-execution_aborted)) with `reason`, `status: ABORTED`, and the node-stats snapshot (running/pending nodes report `ABORTED`).
4. **Run the `finally` block**: deregister from the registry, clear the Redis cancel flag, drop the staged tables and close the tempdb connection (§9), release the execution slot. Cleanup runs `NonCancellable` — it must complete even though we got here *by* cancellation.

Statements that ignore `cancel()` are not waited on — they finish or hit their own `queryTimeout`. The connection is returned to the pool by `use` either way; a driver that cannot interrupt is a driver-quality issue, not an executor leak.

##### The registration window (086)

Step 1 is only as good as the driver's willingness to accept a cancel, and a driver accepts one **only while it holds a registered command**. Between `withStatement` putting a statement in the map and the runner entering `executeQuery` there is no command — and on a loaded instance a descheduled thread can sit in that gap for hundreds of milliseconds. A `cancel()` landing there is dropped, the query then starts anyway, and the already-cancelled coroutine observes nothing until the blocking call returns: an execution that reports `ABORTED` only after running its query to completion, or not before its caller's deadline.

This is the executor's window, not the driver's, and two mechanisms close it:

- **The cancel latch.** `whileExecuting` re-reads the cancellation state on the executing thread at the last instant before the driver call, and refuses to enter the driver at all when it is set — cancelling and closing the statement first, so nothing downstream can execute it. This covers the whole gap the executor can see, including an arbitrarily long descheduling.
- **Cancel re-issue.** `cancelStatements()` re-issues `Statement.cancel()` on a bounded schedule (25 ms, up to 2 s) while any statement stays registered, stopping the moment the map drains — which is exactly when the blocking call returned. This covers the gap the executor *cannot* see: the driver's own prologue, where `executeQuery` parses and plans before the session holds a command. One `cancel()` is a hope; re-issuing until deregistration is the guarantee.

Neither is the last line of defence. Past the re-issue window, `datapipelines.executor.node-query-timeout-seconds` still bounds the statement, exactly as the paragraph above says.

##### `Statement.cancel()` by dialect — measured, not documented

Measured 2026-09-07 against the pinned drivers. "In flight" is a cancel issued while the statement is demonstrably executing; "before registration" is one issued **to completion before** the driver is entered — the window above, taken to its limit, which is deterministic where racing it would only measure the box's scheduler.

| Dialect | Driver | In flight | Before registration | Re-measured every gate |
|---|---|---|---|---|
| H2 | com.h2database:h2 2.3.232 | honoured (measured 2026-09-07, ~0.79 s) | **dropped** | yes |
| SQLite | org.xerial:sqlite-jdbc 3.49.1.0 | honoured (measured 2026-09-07, ~0.87 s) | **dropped** | yes |
| DuckDB | org.duckdb:duckdb_jdbc 1.5.6.0 | honoured (re-measured 2026-11-13, ~0.75 s) | **dropped** | yes |
| MySQL | com.mysql:mysql-connector-j 9.7.0 | honoured (0.90 / 0.79 / 0.78 s) | **dropped** | no — see below |
| Postgres | org.postgresql:postgresql 42.7.13 | honoured (0.97 s) | **dropped** | no — see below |

`StatementCancelDialectTest` automates the three **embedded** engines: no container, no image, ~26 s, and the guard fails if any of them changes its answer. The two server engines are deliberately not automated in `dag`. MySQL's container needs a five-minute startup ceiling to become connectable on a loaded box (the same wall [datasources](datasources.md) hit) and cost 9–11 minutes when it did not; Postgres measured 0.97 s probed alone but could not be measured *stably inside a suite* — its cancel is a second connection carrying a backend PID, delivered asynchronously, and after other probes the two readings inverted. Their rows above are real measurements with the runs that produced them; they are not gate-enforced pins, and this table says so rather than implying a guard that does not exist.

Two things follow, and both hold across every engine measured. **No supported dialect ignores an in-flight `cancel()`** — the "some drivers, some statement kinds" caveat above describes none of them today, and `queryTimeout` is the backstop for a driver we have not measured rather than for one we ship. And **every** supported dialect drops a cancel issued before registration, so the window is universal rather than an H2 quirk; nothing downstream will close it, which is why the latch and the re-issue exist.

#### 8.3.3 Failure-driven cancellation

Node failure uses the same coroutine unwinding, without the registry entry point:

- `awaitAll(deps)` in downstream nodes rethrows the dependency's `NodeExecutionException`.
- `coroutineScope` cancels all child coroutines; running siblings have their registered `Statement.cancel()` invoked by the same handle.
- Pending nodes never start; they report `ABORTED` in stats while the execution reports `FAILED`.

The `finally` block runs unconditionally in all paths — failure, timeout, cancellation, success — guaranteeing tempdb cleanup, statement deregistration, and execution-slot release.

---

### 8.4 The failure record

**What the engineer sees when a node fails is the failure itself** (057/T85: three demo executions failed with `datasource_connection_failed` / `FATAL: password authentication failed` and the screen said only "Pipeline failed." — the owner opened the database to learn why). The `MappedError` therefore carries, besides code/message/details:

- `node` — `{id, type, datasource, dialect, template, template_version}`: the node half. The node runner decorates an escaping failure with it at the failure site, where the facts live (the datasource dialect once the registry resolved it; the tempdb engine's dialect for a `tempdb` source). Facts are attached **where they exist**: the datasource path stamps the dialect, the outer wrapper stamps the rendered SQL, and `PipelineExecutor.failNode` — the recording site — fills anything still missing.
- `sql` — the rendered SQL in `:name` form, when the failure is at or after RENDER. Never the positional form, never a bound value: the values live only in the executor's bind array (042's contract), and a test pins that a bound value appears nowhere in the failure events or the error record. Bounded at 16 384 characters with an explicit truncation marker — the render budget permits megabytes, and an unbounded echo would be the same amplifier the 2000-char message bound removes.
- `exception` — the ORIGINAL failure (`cause.cause ?: cause` unwraps the `NodeFailedSignal`): `{class, message, frames, caused_by}`. `caused_by` is a flat list, outermost-first, **root cause last** (the orientation `getCause` walks; display reverses it). Frames are capped at 40 per level, the chain walked to 16 levels (`ConnectionLease.CHAIN_WALK_LIMIT` is the house precedent for a bounded walk); both bounds exist so a pathological chain cannot turn the record into an amplifier across the SSE frame, the `execution_events` row and `error_json` — all of which carry it, because it is the same driver text the server log already prints.

The record is completed **once**, at `failNode`, and carried unchanged into the `node_failed` event, the terminal `pipeline_failed` event, `error_json` (which `web` serializes from the same projected error object) and the thrown `PipelineExecutionFailed` (which the MCP surface reads). Timeout and setup failures carry the same exception detail, minus `node`/`sql` — neither exists for them.

`datapipelines.executions.error-detail` (Configuration §3.11) gates the two raw halves: `full` (default — a self-hosted product whose users are engineers; the stack IS the diagnostic) carries `exception` and `sql`; `structured` omits both and keeps the catalogued code, message, details and node context. Every consumer downstream of the capture sees the same level — there is no per-surface stripping.

## 9. Tempdb Lifecycle Integration

The executor creates a tempdb instance per execution via `StagingFactory`, choosing the engine from `pipeline.settings.tempdb.engine`:

```kotlin
interface StagingFactory {
    fun create(executionId: UUID, engine: StagingEngine = StagingEngine.H2): Staging
}
```

This `StagingFactory.create(executionId, engine)` signature is **canonical here** — the [Staging spec](staging.md) aligns to it. `engine` defaults to `StagingEngine.H2`; the executor passes `pipeline.settings.tempdb.engine` explicitly. Pipeline-level `settings.tempdb.config` overrides the global `datapipelines.staging.*` keys ([Configuration §3.3](configuration.md#33-staging-tempdb)), and a pipeline `max_memory_mb` is **clamped to ≤ the global** — an override may lower the operator's ceiling, never raise it.

**The `Staging` interface itself is owned by [Staging §10](staging.md#10-the-staging-interface)** — this spec no longer restates it, because a second copy is a second thing to drift. What the executor depends on, and what changed the shape of §5.2/§6.4:

| Contract point | Consequence for the executor |
|---|---|
| `withConnection(block)` is the **only** route to the raw `Connection` | There is no `staging.connection` property to read. Every tempdb statement the executor issues is created inside this block. |
| `stage(rs, tableName, sourceDialect)` | The source node's dialect is passed explicitly (§6.4.1). |
| `withQuery(sql, block)` retains its leased connection across the **whole** cursor drain | The §6.4.2 lease-across-drain guarantee; `withConnection` gives the same coverage, which is why the executor can use it instead (below). |
| A lease is **never nested** | `stage()` from inside a cursor deadlocks at `max-connections = 1` (and wastes a connection above it) — which is why a `tempdb`→`tempdb` DQL node is a single CTAS (§6.4.1). |
| Session state is per lease ([Staging §9.2](staging.md#92-one-owner-per-connection-and-session-state-is-per-lease)) | `SET SCHEMA`, `SET @var`, local temporary tables and an open transaction are reset when a block returns; a node passes data to another only through ordinary tables and `depends_on`. |
| `stats()` is `suspend`; `close()` is not, and must not throw | `close()` is safe to call from `finally` without masking the real outcome. |

**A tempdb read runs through `withConnection` + a registered statement, not `withQuery`.** `withQuery` creates the statement *inside* staging, so the executor never sees it — and a statement the executor cannot see is one it cannot register with `CancellationHandle.withStatement`. The consequence was concrete: a tempdb-sourced caller or write-back node was **uncancellable**, with `DELETE`, the disconnect-grace timer and the execution timeout all reaching the coroutine and none of them reaching the query. The executor therefore opens its own `TYPE_FORWARD_ONLY`/`CONCUR_READ_ONLY` cursor inside `withConnection`. Two differences, both accounted for: it does **not** set `fetchSize`/`closeOnCompletion` (immaterial on in-memory H2 — there is no server round-trip to batch and the statement is closed by its own `use` block, so nothing leaks), and it **does** register the statement for `Statement.cancel()` and apply `node-query-timeout-seconds`, which tempdb reads through `withQuery` never honoured.

**Lifetime.** The executor opens the staging instance at execution start and holds it for the execution's duration. On H2 the JDBC URL carries **no** `DB_CLOSE_DELAY` — default H2 semantics (the in-memory database dies when its last connection closes) are exactly what we want for a per-execution scratch database — and `close()` in the executor's `finally` block is belt-and-braces: it drops every staged table (enumerated from the catalog and dropped schema-qualified, so a table parked outside `PUBLIC` is still reclaimed) and then closes the connection, so memory is reclaimed at a known point rather than whenever GC happens to run. On DuckDB ([Staging §8.5](staging.md#85-the-duckdb-engine)) `close()` drops nothing table by table: it cancels the statements `withQuery` and `execute` still have running, and the finalizer runs once the outstanding leases and any child hold have returned. It closes the root connection, deletes the execution's database, WAL and spill tree, removes the marker last once that deletion succeeded, and releases the reservation even if cleanup fails. On both engines a cleanup failure is logged as `pipeline.staging.cleanup_failed` and never rethrown. See the [Staging spec](staging.md) for engine configuration details.

**Concurrency.** Each execution's tempdb is a **bounded pool** of connections (`datapipelines.staging.h2.max-connections`, default 4; #118), and **concurrent access does happen**: up to `datapipelines.executor.max-parallel-nodes` node coroutines may reach for tempdb at the same time (two siblings staging their ResultSets, or one staging while another reads a previously staged table). A JDBC `Connection` does not safely serialize concurrent callers on its own, so every `stage` / `withQuery` / `withConnection` / `execute` call **leases** one connection for exactly its own statements and cursor and returns it sanitized; independent tempdb work overlaps inside H2 across connections up to the cap, and past the cap a node suspends until one is returned. A lease is **never nested**, which is a contract the executor must respect rather than a detail (§6.4.1). The cap is capacity, not parallelism, and promises no speedup — H2's own table and catalog locks still apply ([Staging §9.3](staging.md#93-what-the-pool-does-and-does-not-buy)); `max-connections = 1` restores the single-connection shape for diagnosis.

**Cleanup versus a lease still inside the driver.** `staging.close()` runs in the executor's `finally` after the `coroutineScope` joined every node coroutine — but a node body abandoned by its wall-clock deadline (§5.3) may still be blocked in a driver call holding a lease. `close()` refuses new leases, closes the idle connections and returns without waiting; the abandoned lease is quarantined, and its own eventual return finishes cleanup and closes the last connection ([Staging §3.4](staging.md#34-destruction)).

---

## 10. SSE Event Integration

The executor emits events via `EventEmitter`:

```kotlin
interface EventEmitter {
    suspend fun emit(event: ExecutionEvent)
}

sealed class ExecutionEvent {
    abstract val executionId: UUID
    abstract val timestamp: Instant
    abstract val type: SseEventType       // the SSE `event:` name this payload publishes under
}

data class ExecutionStarted(...) : ExecutionEvent()
data class NodeStarted(...) : ExecutionEvent()
data class NodeProgress(...) : ExecutionEvent()       // a measured operation sample — 149, rest-api §6.4.9
data class NodeCompleted(...) : ExecutionEvent()      // success only — never for a failed node
data class NodeFailed(...) : ExecutionEvent()
data class PipelineCompleted(...) : ExecutionEvent()
data class PipelineFailed(...) : ExecutionEvent()
data class ExecutionAborted(...) : ExecutionEvent()   // terminal, D7 cancellations — §8.3
data class DataReady(...) : ExecutionEvent()          // only when a caller node ran — §4.1
```

Each event also carries the `SseEventType` it publishes under; that enum is declared in the `dag` module for the same layering reason `staging.StagingEngine` is (the executor is what emits the events and what writes `execution_events.event_type`, and `web` sits *above* `dag`), while [Enums §11](enums.md#11-sseeventtype--pipeline-execution-event-types) and [REST API §6.4](rest-api.md#64-event-types) remain the wire authorities.

Wire names, payloads, and ordering guarantees are owned by [REST API §6.4](rest-api.md#64-event-types) and [Enums §11](enums.md#11-sseeventtype--pipeline-execution-event-types); this spec only says which event the executor emits where.

**Every event payload carries `correlation_id`** on the wire — that is normative in [REST API §6.4](rest-api.md#64-event-types) and [Observability §3.3](observability.md#33-correlation-id-propagation). It is **not** a field on every executor event type: `ExecuteRequest` carries the correlation id, `ExecutionStarted` carries it through, and `web` threads the request's correlation id onto every other event when it projects to the wire. The projecting layer, not the executor, is where the guarantee is met.

**The `error` object of `node_failed` and `pipeline_failed` is the §8.4 failure record** (057), carried unchanged; the projecting layer also stamps `correlation_id` INSIDE it and serializes the same object into `error_json` — one record, every surface, no rebuilds.

**Wire projection — what `web` derives rather than reads.** The executor's event objects are not the wire payloads; three fields are computed at projection time:

| Wire field | Where it comes from |
|---|---|
| `node_failed.failed_at` | `NodeStats.completedAt` on the event's stats — the executor does not carry a separate failure timestamp. |
| `status` on `pipeline_completed` / `pipeline_failed` / `execution_aborted` | Derived from the event type (`SUCCESS` / `FAILED` / `ABORTED`). It is not a field on the event: the type already determines it, and two sources for one value is one too many. |
| `correlation_id` (all events) | Threaded from the request, as above. |

**`node_progress` — the measured operation (149).** Every SQL and PIPELINE node has ONE operation per attempt, tracked by a `NodeOperationTracker` in the execution's `NodeOperations` registry: the runner records the boundaries it owns (source connect, `execute*`, the tempdb READ lease, the CTAS as one combined `executing` interval, the count/budget finalization), and the writers report theirs through an observer — staging's `StageObserver` (the CREATE TABLE lease, then per batch: fetch, lease request, lease held, batch accepted, reported after the lease returns and never under the pool's lock), `JdbcWritebackRunner` (target checkout, per-batch fetch/insert, commit, rollback), `RedisResultStore` (page pushes, the meta key). The caller cursor is wrapped (`FetchObservingResultSet`) so cursor advancement is measured on both delivery branches; the composition runner reports the child's id and the parent's own output write onto the PIPELINE node's tracker. Recording is a lock-guarded write that never blocks and never suspends. Emission is the executor's: a per-execution **pump** coroutine (started beside the heartbeat and the cancel poller, stopped in the same `finally`) ticks every 250 ms and emits due samples — each FIRST entry into a state is sampled AT the entry instant and queued, so a `writing` interval shorter than a tick is still on the wire as `writing`; then at most one periodic sample per `progress-sample-interval-seconds` while something changed. The node's own coroutine emits the terminal sample (`completed`/`failed`/`aborted`) BEFORE its `node_completed`/`node_failed` (under `NonCancellable` on the abort path — one bounded emit), which SEALS the tracker: an abandoned driver body's later observations are counted and dropped, and a per-tracker lock keeps a pump sample from ever following the terminal one. Bound per operation: `states + duration / interval + 1` — never per row, never per batch. What each interval measures (wall time at the executor's boundary): `connecting` = pool checkout or tempdb read lease; `executing` = `execute*` until the driver returns (the source's server-side time is inside it; a pre-buffering driver — `source-fetch-size: 0`, MySQL without streaming — moves fetch time into it); `fetching` = staging's `readBatch`, write-back's bind loop, the result store's pull + JSON encoding, a parent's pull of the child's rows; `waiting_output` = staging lease admission + checkout, target pool checkout; `writing` = `insertBatch`, `executeBatch`, `TRUNCATE`/`DELETE`, `rightPushAll`, `CREATE TABLE`; `finalizing` = commit, `COUNT(*)`, budget check, meta key. `committed` on the terminal sample is commit EVIDENCE decided by the tracker (`NodeOperationTracker.finish`) from the writers' own reports and never from the node's outcome: `true` when `commit()` returned / the last batch and the budget check passed / the meta key was written — kept on a `failed`/`aborted` sample when the node failed AFTER that (a connection close throwing after the commit, a cancellation between the commit and the node's completion); `false` only when the undo was confirmed (`rolled_back`: the write-back transaction rolled back after a failure that came BEFORE `commit()` was attempted — a failure thrown by `commit()` itself is ambiguous, the transaction may be durable with its acknowledgement lost, and `JdbcWritebackRunner` still attempts the rollback but reports nothing from it; or staging reported its partial table dropped through `StageObserver.partialTableDropped`, after the drop's lease returned); absent when neither was observed (a driver that never returned from `commit()` before the deadline — the abandoned body may still commit later, sealed out of the stream) and for a destination with nothing to commit. `RedisResultStore.materializeRows` enters `fetching` BEFORE `hasNext()` on the lazy row sequence, because a lazy producer — the composition stream — reads its source inside `hasNext()`. CALCULATOR nodes emit nothing. Measured overhead on a 100 000-row stage with the observer on and off: within noise (medians 310 ms / 309 ms), identical tables.

Emission rules the executor must honour:

- Per node: exactly one `node_started`, then zero or more `node_progress`, then exactly one of `node_completed` **or** `node_failed`. Never both (§5.2). A node's terminal `node_progress` precedes its own terminal event, and no `node_progress` follows the node's or the execution's terminal event.
- Exactly one terminal event per execution: `pipeline_completed` (optionally followed by `data_ready`), `pipeline_failed`, or `execution_aborted`.
- `data_ready` is built from the **stored** result (§6.4.2) and is skipped entirely for zero-caller pipelines.

The `EventEmitter` implementation routes events to:
- The active SSE stream, if a consumer is still attached.
- The post-completion event log in Redis (1h) plus the durable `execution_events` record ([REST API §6.8](rest-api.md#68-client-disconnect)).
- Optional webhook subscribers (future).

Events continue to be emitted while no consumer is attached — the emitter never blocks on a reader. But a **missing consumer is not indefinitely tolerated**: if the SSE stream drops before the terminal event, the SSE layer starts the `datapipelines.sse.disconnect-grace-seconds` timer and cancels the execution when it elapses (§8.3). Executions do not outlive the caller that asked for them.

### 10.1 How an emitted event becomes durable (#266)

**The contract: `emit` returns only after the event's durable row and replay-log entry are written — or known not to be.** Nothing is acknowledged from memory. That is what keeps per-execution order (the executor awaits each `emit`, so a later event cannot overtake an earlier one) and read-after-emit visibility (a client, an MCP key or the scheduler that learns of an event can read it back). The #266 ruling keeps it for every event that exists today; the dashboard's fire-and-forget event (D27) will use the writers' non-awaited `submit`, which has no caller yet.

**Who writes what.** For `execution_started` the RUNNING row is written FIRST, and only then does the event reach the live stream (#306): the event's own payload carries the execution id, and a client that cancels or reads on that id the moment the frame lands must be answered 204/200, never `404 result.execution_not_found` — the row is committed before the frame that names the id exists. The started hook (the launcher's stream registration) still runs before both. For every other event the live send happens first and never waits for any of this ([REST API §6.8](rest-api.md#68-client-disconnect)). Then, in `web`'s emitter:

| Write | How | Why |
|---|---|---|
| `pipeline_executions` RUNNING row (on `execution_started`) | one direct INSERT on the `dp-event-persist` pool, awaited, BEFORE the event row **and before the live send** (#306) | the event row's foreign key; the scheduler's start barrier waits on it, fail-closed for scheduled runs ([Scheduler](scheduler.md)); and an id never reaches a client before the id resolves |
| the `execution_events` row | the **execution-events batching writer** | group commit: N executions share one JDBC batch in ONE transaction (`ExecutionEventRepository.appendAll`) |
| the Redis replay-log entry | the **replay-log batching writer** | one Lua script (`EVALSHA`, keys and values as `KEYS`/`ARGV`) per batch, on the application's shared Redis connection: per execution its entries in order, in `RPUSH`es of at most 1,000 values (Lua refuses to unpack ~8,000), and one `PEXPIRE` — atomic, one round trip |
| the terminal UPDATE (on `pipeline_completed` / `pipeline_failed` / `execution_aborted`) | one direct UPDATE on the pool, awaited, AFTER the terminal event's own row | as before #266 |

Both writers are `modules/persistence`'s `BatchingWriter` ([Module Structure §5.19](module-structure.md#519-persistence)), partitioned by execution id: one execution's items share one writer thread and are written FIFO, so the durable order is the emit order; items of different executions queued behind the same commit form the next batch. There is no linger at idle — a lone event is written the moment it arrives — and `linger-ms` applies only to a writer that found ≥ 2 items queued behind its previous commit ([Configuration §3.32](configuration.md#332-persistence-batching-266)). `datapipelines.persistence.enabled: false` restores one write per event per store.

**Retry dedup.** A failed batch is retried one item at a time, in order. The event row's `INSERT … ON CONFLICT (execution_id, event_id) DO NOTHING` makes a re-sent row a no-op, and every row the clause skipped is compared by content with the row holding its key: a DIFFERENT event on a taken sequence number (the emitter lost count) is still refused, exactly as the single-row `append` refuses it. The replay serves each event id once, the first stored copy, in event-id order (#266b) — the order is the code's, not the Redis list's: an emitter's direct fallback that outlived its bound can still land after the next event's batched entry.

**Failures.** Unchanged in kind: a write that fails is logged at WARN and swallowed — the emitter never throws for its bookkeeping. The WARN names the event's ids and the failure's class and SQLState, never the store's message (which quotes a refused payload; #266b). The terminal row's two DEGRADED diagnostics say so too (#336 D5): a context snapshot that cannot be serialized leaves the row's insert-time `parameters_json` in place and logs the serialization failure's class; an aborted-duration read that fails records the 0 sentinel `duration_ms` (metadata-db §8.3 requires the column) with a WARN that the duration is UNKNOWN — never a fabricated one presented as measured. What batching adds is isolation: one row the store refuses (a taken id with different content, a payload JSONB cannot hold) fails alone — the rest of its batch commits — and is counted as `datapipelines.persistence.failures{kind=poison}` ([Observability §4](observability.md)).

**Bounded.** `emitTerminal` runs its emit under `NonCancellable` (§8.3), so the wait must end on its own: each writer waits at most `record-max-wait-ms` for its batch; after that the emitter takes the event back from the queue and writes it directly on the pool, waiting at most as long again; an event already inside a commit that has not answered by then is recorded `indeterminate` (counted, WARNed) and the emit returns. A store that has stopped answering therefore costs an emit at most `2 × record-max-wait-ms` for the event writes (the two stores are waited on concurrently) — **per emit**: an execution that keeps emitting against a hung store (its progress samples, then its terminal events) pays the bound on each, so its end is delayed by that many bounds (measured: an abort with three progress samples and `execution_aborted` against a locked `execution_events` ended after 16 s at the default 2 s); it never waits forever.

**The lifecycle writes are bounded too (#311).** The RUNNING insert and the terminal UPDATE are single direct statements, and the same never-waits-forever rule applies to them: `datapipelines.executor.lifecycle-write-timeout-seconds` (10) bounds both, in two layers. The statements carry it as a JDBC `queryTimeout` (`ExecutionRepository` — the layer that works when the database ANSWERS slowly: the statement is cancelled and its pool thread freed). The emitter adds the caller-side wait (`WebEventEmitter` — the layer a paused database needs: measured, pgjdbc's `queryTimeout` cannot deliver its cancel to a server that never answers, so without this the caller would wait for the database to come back). Past the bound the outcome is stated, never fabricated: the insert's failure is the existing `recorded = false` path — fail-closed for a scheduled run (no row, no node), WARN-and-continue for an interactive one, whose row may still land late if the statement outlives the wait and the database recovers; the terminal UPDATE leaves the row RUNNING for the stale sweep (§8.3) to reap and is counted as `datapipelines.executions.lifecycle_write_failed` ([Observability §4.1](observability.md#41-metric-naming)) — an unconfirmed outcome is reported as unconfirmed, never as a fabricated COMPLETED; a terminal UPDATE that matches NO row (the RUNNING insert failed within its bound) is counted the same way and logged. **A terminal write never overtakes its unconfirmed insert (#325):** when the RUNNING insert outlived its bound and is still unconfirmed at the terminal event, the emitter keeps that statement's completion handle and the terminal UPDATE is not dispatched until the handle completes — the insert lands → the UPDATE is dispatched on the persistence pool after it; the insert fails → the UPDATE is dropped with one WARN naming the execution id (there is no row to complete). If the late insert has already succeeded when the terminal event arrives, the ordinary bounded terminal UPDATE applies. Otherwise no additional pool thread waits for the insert, and the terminal emit adds no second lifecycle wait: it counts `lifecycle_write_failed` once, logs the "did not return within" WARN and returns (the event row is still awaited before it, as always); a deferred UPDATE that then fails or matches no row is one WARN, not a second count. **The result-history write follows the same rule (#905):** the surface's `recordResult` (`result_row_count` / `result_size_bytes` / `result_schema_json`, [Metadata DB §4.6](metadata-db.md#46-pipeline_executions), written after `execute` returns) goes through the run's emitter, which orders it behind an unconfirmed insert exactly as above — dispatched on the persistence pool once the insert lands, dropped with one WARN if it fails, never counted — and the terminal UPDATE keeps result columns already recorded (it writes them only when given values), so the two need no order between them; a result write that matches no row is one WARN naming the execution id. So the late-landing writes compose to the outcome the client saw, never to a sweep-marked ABORTED under `pipeline_completed`. A fail-closed (scheduled) run has no terminal event to order: its late insert, if it lands, leaves a RUNNING row the stale sweep reaps as ABORTED `pipeline.execution.instance_lost` beside the run's `record_unwritable` trail ([Scheduler §5.1](scheduler.md#51-not-started-means-nothing-ran)) — stated, not fixed; the bound itself is capped at boot below the scheduler's start wait so that run is `record_unwritable`, not `unknown` ([Configuration §3.2](configuration.md#32-executor)). Nothing retries a past-bound write here: a retry would double the wait and park a second pool thread on the same hung database. The residual is stated: an abandoned statement holds its `dp-event-persist` thread until the database answers (the same residual #266 accepted for the writers' direct fallbacks); the pool is dedicated to this surface, and the event rows are on the batching writers' own threads.

**Cancellation.** As before: an `emit` on an already-cancelled job persists nothing (the refusal the single persistence hop always had — which is why `emitTerminal` runs under `NonCancellable`); once persistence has started it finishes, and a cancellation that landed meanwhile is rethrown afterwards.

**Shutdown and crash.** `ExecutionDrainLifecycle` reaches `liveExecutions = 0` only after every execution's `finally`. Event recording is awaited under the bounds above, and the writers drain afterwards ([Observability §7](observability.md)). An empty execution registry does not confirm an explicitly unconfirmed lifecycle write: a statement abandoned past its wait, or a terminal UPDATE or result-history write deferred behind an unconfirmed insert (#325, #905), can still be pending after the execution finishes. Its recovery depends on the database answering while the process and persistence pool remain available; a process exit can lose the deferred in-memory continuation. After a crash (`SIGKILL`), the stale sweep (§8.3) reaps any surviving RUNNING row as for a dead instance, even if the client already saw a terminal event. The `submit` path's queue, which has no caller yet, is another acknowledged-but-unwritten window.

---

## 11. Idempotency

### 11.1 Within a single execution

A node executes at most once. No internal retries.

### 11.2 Across client retries

Client-supplied `Idempotency-Key` on the REST request is hashed with `pipeline_id + version + parameters` to form a cache key. The cache stores the execution ID for that key ([REST API §3.5](rest-api.md#35-idempotency)).

- Same key + same request body → server returns the original execution instead of re-executing. A retry landing before the original's first frame — inside the start window, up to the 10 s lifecycle write bound — WAITS for it (the attach follows the log for ~15 s, above the bound) and then streams the original's events; a follower that attached before a pre-start release, or whose original died without releasing, answers `410 result.expired` with `reason: original_not_started` and NO `execution_id`, one whose log expired keeps `reason: event_log_expired` with the id (#324).
- Same key + different request body → server rejects with `idempotency.key_reused_for_different_request`.
- An execution refused before its first emitted event releases its reservation immediately on REST and MCP; a same-key retry reserves a new execution. An execution that emitted any event retains its reservation, including when it subsequently fails. A scheduler run with no key performs no release. A release failure is logged once and never replaces the original refusal; its reservation expires by TTL.
- Cache TTL: `datapipelines.idempotency.ttl-seconds` ([Configuration](configuration.md)).

Idempotency deduplicates **executions**, not streams: a retry after a disconnect attaches to the original execution's record and result (if it is still within its TTL), but it does not resume a dropped SSE stream — there is no stream resumption, and a disconnected execution is on the abort clock (§8.3). A retry arriving after the original was aborted gets that aborted execution's status, not a fresh run.

### 11.3 Storage

Idempotency cache stored in Redis. Key: `idem:{user_id}:{idempotency_key_hash}`. Value: `{executionId, requestHash, expiresAt}` (the stored JSON uses camelCase). Release is one atomic Lua compare-and-delete: delete only when the stored `executionId` equals the refusing execution’s id. An absent key or a newer reservation is left untouched; KEYS/ARGV carry the caller-scoped hashed key and the expected id.

---

## 12. Concurrency Safety Analysis

### 12.1 Race conditions considered

| Race | Mitigation |
|---|---|
| Two clients submit same idempotency key simultaneously | Redis atomic SETNX on idempotency key — first wins, second waits and returns the in-flight execution_id |
| Pipeline deleted while executing | Snapshot pipeline body at execution start; deletion doesn't affect in-flight executions |
| Template deleted while pipeline referencing it executes | Template versions are immutable; deletion is soft; runtime fetch is consistent |
| Datasource deleted while pipeline using it executes | Connection already acquired at node start; deletion doesn't release acquired connections |
| User runs out of execution slots mid-pipeline | Slots acquired at execution start (one per execution, not per node); held until completion |
| Two parallel nodes touching tempdb at once | **Concurrent access does occur** (up to `max-parallel-nodes` coroutines). Each operation leases one connection from the execution's bounded pool (§9), so two nodes run on two connections and no connection ever has two callers; a JDBC `Connection` alone would not make this safe |
| Tempdb cleanup vs. an in-flight query | `staging.close()` runs in the executor's `finally`, after the `coroutineScope` has joined every node coroutine (including cancelled ones). The one exception is a body abandoned by its node deadline (§5.3) that is still inside a driver call: `close()` does not wait for it, and its lease closes its own connection on return (§9) |
| Cancellation racing a node that is finishing | `Statement.cancel()` on an already-completed statement is a no-op; the node's `NodeResult` is discarded when the scope unwinds. Terminal-event emission is single-shot — whichever of `pipeline_completed` / `execution_aborted` wins, the other is suppressed |

### 12.2 Things explicitly NOT safe (and documented)

- **Concurrent executions of the same pipeline with the same parameters**: this is allowed and produces independent executions. If the pipeline writes side-effects to source databases, the side-effects happen N times. Pipeline authors must design for idempotency at the source level.
- **Modifying a pipeline while it's executing**: the executing version is a snapshot; in-flight executions are unaffected. Subsequent executions use the new version.

---

## 13. Future Additions (Out of Scope for v1)

- **Partial-result mode**: return whatever data was staged before a node failed. Complex because partial data may violate downstream assumptions.
- **Streaming between nodes**: pipe rows between nodes instead of full materialization. Useful for memory-constrained environments.
- **Per-node retries**: declarable retry policy per node (`{"retries": 3, "backoff": "exponential"}`).
- **Conditional execution**: `{"when": "${include_cancelled} == true"}` skip nodes based on Context expressions.
- **Calculator nodes**: pre-execution transformers that add Context keys (`quarter` from `date`, etc.).
- **Cycle support (iterative pipelines)**: allow bounded loops for algorithms that converge (ML scoring, etc.). Very different execution model.
- **Async/scheduled execution**: trigger pipelines on cron schedules, return immediately, deliver results via webhook later.
- ~~**H2 connection pooling**~~ — shipped by [#118](https://github.com/msabiransari/datapipelines/issues/118) as `datapipelines.staging.h2.max-connections` (§9).

---

## 14. Testing Requirements

The DAG module and executor must have:

- **Unit tests for `Dag<T>`**: every algorithm (topological sort, cycle detection, and `independentBatches()` — still tested despite being a diagnostic-only API, §3.3) against small synthetic graphs covering diamond dependencies, self-loops, disconnected components, large fan-outs. Include nodes with no entry in the `dependencies` map (the `emptySet()` default path).
- **Unit tests for `executeNode`**: mocked template engine, datasource, tempdb, result store. Every code path: DQL with each output (tempdb / caller / datasource), DML, DDL; success; template failure; connection failure; query failure; staging failure; writeback failure. Assert `node_completed` is emitted on success **only**, and `node_failed` exactly once on failure.
- **Caller-path tests**: result materialized before the connection closes; `result.too_large` triggered by a result over the cap; `result.storage_unavailable` with Redis down; `data_ready` payload built from the stored result; a **zero-caller** pipeline emits `pipeline_completed` and no `data_ready`.
- **Deadlock regression test**: a linear chain strictly longer than `max-parallel-nodes` (e.g. 6 nodes with `max-parallel-nodes: 2`) completes. This is the test that fails if the parallelism permit is ever taken before `awaitAll(deps)` (§5.2).
- **Integration tests** with real H2 + Testcontainers-backed sources (PG, MySQL, etc.): end-to-end pipelines of varying DAG shapes (linear, diamond, fan-out, fan-in, mixed).
- **Concurrency tests**: parallel executions, parallel nodes within one execution, execution-slot exhaustion (`pipeline.execution.concurrency_limit`), concurrent tempdb access through the staging pool (overlap on distinct connections, capacity one, an abandoned lease outliving `close()` — `StagingPoolExecutorTest`), per-node query timeouts, and the overall `withTimeout` firing (`pipeline.execution.timeout`).
- **Cancellation tests** (§8.3): each of the three triggers ends the execution `ABORTED` with the right `reason`, emits exactly one `execution_aborted`, interrupts an in-flight statement (assert on a deliberately slow query), and releases connections + slot. Also: cancelling an already-terminal execution is a no-op.
- **Failure-path tests**: every error code in §8.2 exercised by a test that triggers it.
- **Resource-leak tests**: run 100 executions back-to-back (mixing success, failure, and cancellation), verify staging instances, connections, statements, and semaphore permits are all released (no leaks).

---

## 15. Implementation Notes

### 15.1 Where this lives in the codebase

Implemented in the `dag` Gradle module:

- `co.datapipelines.dag.Dag` — the data structure
- `co.datapipelines.dag.DagBuilder`
- `co.datapipelines.executor.PipelineExecutor`
- `co.datapipelines.executor.ExecutableNode`, `NodeSource`, `NodeType`
- `co.datapipelines.executor.NodeResult`, `NodeStats`, `NodeStatus`
- `co.datapipelines.executor.NodeRunner` (render → connect → dispatch, §6; grouped collaborator — §5.2)
- `co.datapipelines.executor.CancellationRegistry`, `CancellationHandle`, `CancellationFlags` (§8.3.1)
- `co.datapipelines.executor.ResultStore` (Redis-backed caller-result materialization)
- `co.datapipelines.executor.ExecutorMetrics` (§15.3), `ExecutionSlots` (§5.3), `ExecutorConfig`
- `co.datapipelines.executor.ExecutionStatus`, `ExecutionTrigger` — declared here for the layering
  reason [Enums §11](enums.md#11-sseeventtype--pipeline-execution-event-types) records; enums.md,
  rest-api and metadata-db remain the wire authorities
- `co.datapipelines.events.EventEmitter` (interface)
- `co.datapipelines.events.ExecutionEvent` (sealed class), `SseEventType` (§10)

### 15.2 Coroutine context

- All executor code runs on a dedicated `ExecutorDispatcher` — a bounded IO dispatcher owned by the `dag` module, sized from `datapipelines.executor.max-concurrent-executions-per-instance` × `max-parallel-nodes`. Executor code **never** references `Dispatchers.IO` directly: sharing the JVM-wide IO pool with Spring's own blocking work makes executor throughput a function of unrelated load, and makes starvation impossible to attribute.
- Each execution has its own `coroutineScope` under `withTimeout(...)`, so failure, timeout, or cancellation of one execution never affects another.
- `Job` cancellation is honored throughout — the three cancellation triggers in §8.3 all resolve to cancelling that scope's root `Job`, after the registered statements have been interrupted. The disconnect trigger's grace period is `datapipelines.sse.disconnect-grace-seconds`, and the timer is owned by the SSE layer, not the executor.

### 15.3 Monitoring

The executor exports Micrometer metrics. **[Observability §4.1](observability.md#41-metric-naming) is the authority for names and tag sets** — a tag added here that is not catalogued there is a spec change, not an implementation detail. The list below is what the executor actually publishes:

| Metric | Type | Tags |
|---|---|---|
| `datapipelines.executions.total` | counter | `status` (success/failed/aborted/outcome_unknown), `pipeline_id` |
| `datapipelines.executions.duration` | timer | `pipeline_id` |
| `datapipelines.executions.concurrent` | gauge | (none) — bound to the live execution-slot count by the execution-slot bean, once per instance |
| `datapipelines.executions.aborted` | counter | `reason` (`client_disconnect`/`cancelled`/`shutdown`) |
| `datapipelines.nodes.duration` | timer | `pipeline_id`, `node_id`, `source` |
| `datapipelines.nodes.rows_out` | counter | `pipeline_id`, `node_id` |
| `datapipelines.staging.rows` | counter | (none) |
| `datapipelines.result.bytes_written` | counter | (none) |
| `datapipelines.result.writes` | counter | `outcome` (`stored`/`too_large`/`storage_unavailable`) |
| `datapipelines.result.{computations,reuse,coordination,reused_bytes,page_reads,expired_reads,source_reads}` (#1288, #1289) | counter | see [Observability §4.1](observability.md#41-metric-naming) |

Four points where the shipped instruments are sharper than v1.2's list:

- **`nodes.duration` carries a `source` tag; `nodes.rows_out` does not.** That asymmetry is observability §4.1's choice, not an oversight — reusing one tag set for both would add an uncatalogued dimension to the counter, which is the same drift class as an uncatalogued value. `source` is bounded by construction: the literal `tempdb` or a registered datasource name.
- **`nodes.rows_out` publishes only real counts.** `-1` is §7.1's "not measured" sentinel and is never added to the counter — doing so would walk it backwards.
- **`staging.rows` is emitted on both staging paths** — the cursor `stage()` path *and* the `tempdb`→`tempdb` CTAS path (§6.4.1). A CTAS stages just as surely; counting only `stage()` would leave the metric blind to the commonest multi-node shape, and a half-populated counter reads as a real number, which is worse than zero.
- **`datapipelines.result.writes`'s success `outcome` value is `stored`, not `success`** — observability §4.1 is the single authority for tag values, and a dashboard written against the doc would otherwise have matched nothing. The two failure outcomes correspond 1:1 to the `result.too_large` and `result.storage_unavailable` error codes.

See the [Observability spec](observability.md) for the full metric catalog, naming rules, and the cardinality discipline the `pipeline_id` / `node_id` tags are allowed under.

---

## 16. Consistency Model

**Ratified 2026-09-02 (ruling R6 §E); implemented in round 056.**

Everything below is true of the code today. It is written down because the most important
sentence in it is one a customer must have read BEFORE filing the bug, and until 056 it existed
nowhere:

> **Each node is atomic on its own database; the pipeline as a whole is not, and a node that fails
> does not undo the committed work of the nodes before it.**

Since #1033 (2026-11-18) there is one deliberate exception, stated in §16.4: when a run's durable
writes all name a single registration, they share one local transaction and the run settles as a
whole. Everything else in this section — and every multi-destination run — is unchanged.

### 16.1 One transaction, one database

There is exactly **one** Spring transaction manager in this application — `metadataTransactionManager`,
over the metadata database — and there are N Hikari pools for customer databases which are **not**
Spring transaction resources and must never become one.

No XA, no JTA, no two-phase commit. The customer databases are not ours; SQLite and DuckDB have no
meaningful XA; and an in-doubt distributed transaction left on a customer's database is a worse
failure than any it would prevent. Every seam between two databases is therefore handled by design,
and every mechanism in the table below already exists in the code.

| Seam | Mechanism | Where |
|---|---|---|
| metadata ↔ metadata, multi-statement | `@Transactional("metadataTransactionManager")` on the service method | the service layer (`PipelineService` and its siblings) |
| customer DB, within one node | per-connection `autoCommit=false` + commit/rollback, savepoint for `REPLACE` | `WritebackRunner` (§6.4.3) |
| customer DB ↔ customer DB, across nodes | **one local transaction when the run's durable writes name ONE registration** (#1033, §16.4); otherwise **none — each node is atomic, the pipeline is not** | §16.2, §16.4 |
| metadata ↔ customer DB (status vs. work) | the terminal status write runs in `NonCancellable`; the stale sweeper reconciles what a dead instance left | §5.1, §8.3 |
| metadata ↔ Redis (idempotency) | claim-before-work via `SET NX` | §11 |
| sender ↔ receiver (promotion) | the receiver applies a batch in ONE metadata transaction; the sender stores nothing and re-derives from inventory; `body_hash` makes a retry a no-op | `PromotionReceiveService` |

Two rules make this mechanical rather than remembered:

1. **The manager is always named.** A bare `@Transactional` binds to whichever manager Spring
   finds — correct by accident with one manager, a trap with two. `ArchitectureGuardTest` fails
   the build on a bare one.
2. **No customer-datasource I/O inside a metadata transaction.** `ConnectionLease` refuses to
   lease while `TransactionSynchronizationManager.isActualTransactionActive()` is true, with the
   catalogued `datasource.lease_in_transaction` (pipeline-contract §13.8). Holding a metadata
   transaction — and its row locks — open across arbitrary customer SQL is the failure being
   prevented; and its rollback could not undo the customer-side effect anyway. Orchestration runs
   OUTSIDE the transaction; status writes are short, separate transactions.

### 16.2 What a partial failure leaves behind

A pipeline is a DAG of nodes, each running against whatever database its `source` names. A node
that writes back (`output.target: "datasource"`, §6.4.3) commits on ITS OWN connection when it
finishes. If a later node then fails, that commit stands: there is no transaction spanning the two,
by the design above, and there cannot be one when the two nodes write to different databases. When
they name the same registration, there now is one — §16.4 — and the run is planned onto it
automatically.

So a failed execution can leave a target table populated by the nodes that ran before the failure.
That is not a defect and there is no rollback coming. Design for it the way any at-least-once
pipeline is designed:

- prefer **idempotent** write-backs — `REPLACE` (which truncates under a savepoint, §6.4.3) over
  `APPEND` where a re-run must not double rows;
- stage into a tempdb table and write back in ONE final node, so the multi-write window closes;
- read `node_stats` on a failed execution to see exactly which nodes committed
  (`GET /executions/{id}`, rest-api §10.2).

The parts that ARE atomic: each node's own write-back against its own database (§6.4.3); each
metadata service method that carries `@Transactional` (§16.1); the tempdb, which is per-execution
and discarded whole (§9); and, since #1033, a single-registration run's local write transaction
(§16.4).

### 16.3 Why not "just" wrap the pipeline

Every alternative was considered and rejected in the same ruling:

- **XA / two-phase commit** — needs the customer's database to participate, needs a recovery log we
  would have to operate, and leaves in-doubt transactions holding locks on a database that is not
  ours when our process dies. Two of the five supported dialects cannot do it at all.
- **A compensating-transaction (saga) layer** — the compensation for "this INSERT already
  committed" is a DELETE we cannot write safely without knowing the customer's schema semantics,
  and a wrong compensation destroys data the pipeline did not create.
- **Buffering every write to the end** — turns a streaming executor into one bounded by the size of
  the largest write-back, which is the constraint the tempdb design exists to avoid.

The honest position is the one stated: node-level atomicity, an explicit consistency model, and a
document a customer can read before they need it.

### 16.4 The single-registration local write transaction (#1033)

**Ratified by the design record `pipeline-write-transactions.md`; implemented in #1033 (v1.105 of the
[pipeline contract](pipeline-contract.md)).** This is the one exception §16 above now carries: a run
whose durable writes all name ONE datasource registration executes inside ONE local transaction on
that registration, committed or rolled back by the root as a whole. Everything it does not cover
keeps §16.2's model exactly — no XA appeared, and §16.3's rejections all stand.

**Planning — every run, automatic.** A root executor — and only a root; children inherit a
transaction, they never plan one — walks the pinned graph and its children after
`execution_started` and before the first business write. The durable writes it counts: DML nodes
whose source is a registered datasource, DQL/PIPELINE nodes with `output.target: "datasource"`
(§6.4.3), and DDL nodes against an external database (external DDL, counted separately). The
execution-private tempdb is never a durable target. Registrations are unique **by name** — two
names for the same server are two destinations. Eligible engines are the transactional JDBC
dialects: PostgreSQL, MySQL, SQL Server, Oracle — each further subject to the engine
qualification of [§16.6](#166-engine-qualification-1036), which refuses Oracle today. H2, SQLite,
DuckDB and LAKE are excluded from the feature and keep node-level atomicity.

**Ordinary and refused plans.** A plan with no participating writer — pure reads, staging, excluded
engines only — is an ordinary run: nothing changes, §16.2 governs. A plan whose participating
writers name one eligible registration PLUS a second durable destination (eligible, excluded, or
external DDL), or an external DDL node, or a pinned child whose plan cannot be read, is refused
BEFORE any business write: the run ends FAILED with `pipeline.execution.local_write_refused`
(400), its details naming the `reason` (`second_durable_destination`, `external_ddl`,
`unknown_child_writes`, and since #1036 `unqualified_transactional_target` /
`unqualified_write_operation`, §16.6) and the counted destinations. A read from another datasource is allowed —
only writes are counted.

**The lease.** The first access to the participating registration — read or write — leases ONE
connection from its ordinary pool, `autoCommit=false`, and holds it for the rest of the run.
A plan without an eligible writer never enrolls; an enrolled plan leases lazily on first access.
A pool-wait timeout fails the run before any business write. The
isolation level is whatever the customer's database supplies on that connection; the product adds
no setting and overrides nothing. Every enrolled write — node DML, write-back rows, and the
engine-generated `REPLACE`, which clears rows with a transactional DELETE inside the transaction
and never an implicit-commit TRUNCATE — runs on that connection as a **participant**: statements
report finished, but committed evidence is withheld and the rows are invisible to other
connections until the root settles. Children run on the same lease through their execute request;
the planner is wired only into root executor factories, so no second transaction can open
mid-family. Independent reads on other registrations use ordinary leases; metadata writes stay
separate (§16.1's rule 2 is unchanged).

**Settle.** The root commits ONCE, after every required node — children included — has succeeded
and the caller result is materialized; terminal success (`data_ready` included) is emitted after
the commit. Every other terminal path — a failing node, the execution deadline, an explicit abort,
a structural abort, a setup failure — rolls the lease back, and with it every enrolled write. A
commit that is refused or loses its acknowledgement ends the run **`OUTCOME_UNKNOWN`** with
`pipeline.execution.local_write_commit_failed` (502): the database may have committed, the engine
never re-runs business SQL to settle the question, and the operator checks the target before any
deliberate re-run ([§16.5](#165-the-commit-boundary-and-outcome_unknown-1035)).

**Telemetry.** One counter, `datapipelines.executions.local_write_transactions` (tags `outcome`
`started`/`committed`/`rolled_back`/`unknown`, and `dialect`), catalogued in
[observability §4.1](observability.md): at most one `started` per run (the first enlist) and at
most one terminal outcome. An `unknown` is alertable on its own.

**DML results inside the transaction (#1034).** A DML node declares its operation
([pipeline contract §4.4](pipeline-contract.md#44-json-structure-dml-node)). An `insert` executes
once per input row on the participant connection and reads each row's key back from the driver; a
missing, extra or rewritten key fails the node, and the root's rollback removes every row the
family wrote. Its result rows (each input row plus `id`, or one `affected_rows` row) are staged or
materialized under the ordinary staging and result limits BEFORE the commit — so a dependent
line-item node can read a staged order `id` — and stay unpublished until the settle
([§16.5](#165-the-commit-boundary-and-outcome_unknown-1035) owns what publishes after it). Off the transaction — tempdb, H2, DuckDB, and any run with no enrolled
writer — a multi-row insert runs in its own node-local transaction, so an uncorrelated set still
leaves no row behind.

**DML admission over the pinned family (#1034).** The write-set walk above is also DML run
admission: for the root and every pinned child it reaches (same workspace-scoped resolution, same
depth bound and shared-child rule), `LocalWritePlanner.plan` applies the DML shape rules and the
CURRENT insert qualification ([pipeline contract §4.4](pipeline-contract.md#44-json-structure-dml-node))
before the verdict is read. A refusal throws the catalogued code, which ends the run as a §5.1
setup failure (`pipeline_failed`, no failed node) before any lease, staging allocation or
`node_started` — so an operation-less or unqualified node in a child can no longer surface only
when that child starts, after an excluded parent writer (which never enrolls) has already
committed. The refusal names the child (`details.child`, `details.via`). Excluded engines are not
enrolled to achieve this, and nothing is rolled back after a late detection: there is none. Each
execution's own body re-check and the insert node's live qualification check remain as backstops.

**Settled PostgreSQL write admission wrapper (#1285).** Protected application writes run through
`SettledLocalWriteExecutor` (`modules/application`), which wraps ONE fresh registered PostgreSQL
`LocalWriteTransaction.withParticipant` span without changing `dag` internals or standalone System
PostgreSQL/MySQL/MSSQL execution. Inside that single span, the wrapper executes `dp_settlement.claim`,
the locked domain predicate (covering both subject and actor when acting), the domain effect and
domain audit, and `dp_settlement.finish`, preserving V66 `CommitLedger` attempt/confirmation stamps
and `OUTCOME_UNKNOWN` independently. Operators install and verify the writer settlement contract v1
with `modules/application/src/main/resources/write-settlement/v1/{install.sql,verify.sql,README.md}`
and `scripts/check-write-settlement.sh` (exit `0` = `OK writer_contract_version=1`, `1` =
`INCOMPATIBLE`, `2` = `UNAVAILABLE`).

### 16.5 The commit boundary and `OUTCOME_UNKNOWN` (#1035)

**Ratified by the design record `pipeline-write-transactions.md` §3.5/§4; implemented in #1035.** A
family that shares one transaction publishes nothing until its ONE commit settles it, and an
execution whose commit may have happened is never labelled as if it had not.

**Nothing is exposed before the commit.** Until the root's commit is confirmed, no surface shows
the family's result: the root holds its caller result (the result is stored under the ordinary key
but no `data_ready`, result URL or `committed` evidence is emitted), and every successful CHILD of
the family ends *provisionally* — its execution row stays `RUNNING` with `settlement_pending`, its
completion is recorded on NO history surface (not streamed, not in the durable `execution_events`
record, not in the Redis replay log, and it spends no event id), and no child `data_ready` is ever
emitted for a held child. A second connection, a direct child cursor, history, the replay, the MCP
and the scheduler all see `RUNNING`, no terminal event and no rows until the settle. At the root's
terminal write the settlement publishes each child's ONE terminal event with the root's final
outcome — `pipeline_completed` after `SUCCESS`, `pipeline_failed` (payload `status` `FAILED` or
`OUTCOME_UNKNOWN`, the root's error) after a failed root, `execution_aborted` (the root's reason)
after an abort — so a child's history never claims a success its root did not reach. A family the
stale sweep settles (the instance died) gets its status only: the dead instance's history is not
invented. A zero-caller run still returns its
execution statistics at the settle; only result rows are held.

**The durable commit boundary.** Immediately BEFORE the customer commit is called, the root stamps
`commit_attempted_at` on its own row (an autocommit statement on the metadata database — no
metadata transaction is ever held across customer I/O); after the driver confirms, it stamps
`commit_confirmed_at`. If the attempt stamp cannot be made durable the commit is not called: the run
ends FAILED with `pipeline.execution.local_write_refused` (`reason: commit_evidence_unavailable`)
and rolls back — an unrecorded commit attempt is the one thing the sweeper could mislabel.

**The terminal funnel.** Every terminal path first reads the boundary:

| Boundary at the terminal | Status | What publishes |
|---|---|---|
| Never attempted (a failing node, the deadline, an explicit or structural abort, a setup failure, a cancellation) | `FAILED` / `ABORTED` as before — the lease is rolled back | nothing; every provisional child inherits the root's status |
| Attempted, confirmation lost or the commit refused | **`OUTCOME_UNKNOWN`** (`pipeline_failed` event, payload `status: "OUTCOME_UNKNOWN"`, code `pipeline.execution.local_write_commit_failed`) | nothing: no `data_ready`, no success payload; every provisional child inherits `OUTCOME_UNKNOWN` |
| Confirmed | `SUCCESS` | the held result (`data_ready`) and terminal success; a delivery failure here sets `result_unavailable` and changes nothing else — the status stays `SUCCESS`, and the business SQL is never re-run. Before the terminal event the executor builds the announcement and reads the stored result back: a result lost since it was prepared (or a store or URL failure) is recorded on the terminal row itself (`result_unavailable`, with the prepared result's counts) and never announced (#1035 r3). A surviving header does not make a result readable: the store's `describe` and `page` answer absent when the header counts rows but the rows list is gone, so a rows-only loss is reported unavailable exactly like a loss of both keys (#1035 r4); a result that counts no rows has no list and stays a readable empty result. Availability is decided by the rows the read actually returned, not by an earlier existence check: a page range the header counts rows in that comes back empty or short — the list expired or was removed between the check and the row read — is absent too, while a page at or beyond the end stays a valid empty page (#1035 r5) |
| Attempted, then the instance died | settled by the stale sweep ([metadata-db §8.3](metadata-db.md#83-stale-execution-sweep)): confirmed → `SUCCESS` + `result_unavailable`; attempted → `OUTCOME_UNKNOWN`; neither → `ABORTED` `instance_lost` — one decision per execution made at write time by a single statement, so evidence that arrives while the sweep runs is never overtaken; each `OUTCOME_UNKNOWN` the sweep finds is alerted individually (ERROR `execution.outcome_unknown`, meter `datapipelines.executions.outcome_unknown_swept`) | nothing from the dead instance |

A commit that was attempted is never rolled back by the funnel: a cancellation or deadline arriving
inside the window does not interrupt the settle (the settle runs non-cancellable), and an
ancestor's cancellation still writes the terminal row before it propagates.

**Visible on every surface.** `OUTCOME_UNKNOWN` is a terminal status like `FAILED`: history and
the execution record ([REST §10](rest-api.md#10-execution-history)), the SSE stream (the existing
`pipeline_failed` event, its payload's `status` saying which), the MCP tools, the scheduler (run
state `unknown`, which blocks a retry exactly as an unreadable outcome does) and the result cursor
(`410 result.execution_failed`, `details.status: OUTCOME_UNKNOWN`). A replayed request with its
original `Idempotency-Key` inside the reservation TTL returns the same execution, unknown included.
The engine never replays writes to settle the uncertainty; the operator looks up the execution id
and checks the target before any deliberate new run.

**The execution budget bounds the commit.** The driver's `commit()` runs on a dedicated daemon
thread and the root waits for its answer for at most the execution's REMAINING budget (the existing
execution deadline — no new setting; a run without a deadline waits for the driver). When the budget
ends first the run is `OUTCOME_UNKNOWN` — the attempt stamp is already durable, so it is never
`FAILED`, `ABORTED` or `SUCCESS` — the execution slot and the executor thread are released, nothing
is announced, and the customer session is aborted. The abandoned commit is never confirmed: if the
driver answers later, its thread returns the connection and the recorded outcome stands (a late
success still lands in the customer database, which is exactly what `OUTCOME_UNKNOWN` says may
happen — the operator checks the target). A commit entered with the budget already spent is
abandoned at once.

**Rolling back.** The schema half is [metadata-db §7.5](metadata-db.md#75-rolling-back-v66-execution-commit-outcomes-1035):
a repeatable downgrade barrier makes a binary older than V66 refuse to start, and the documented
rollback block refuses while any unknown outcome or unsettled commit attempt exists. Drain first,
preserve unknown outcomes and their readability, then revert the executor.

### 16.6 Engine qualification (#1036)

**Ratified by the design record `pipeline-write-transactions.md` §3.2/§5/§7; implemented in #1036.**
§16.4's eligibility says which engines the transaction COVERS; qualification says which of them —
and which operations on them — real-driver evidence has proven keep the contract. Run admission
reads both, before the first business statement, so a covered but unproven combination is
REFUSED, never run as independent commits that silently downgrade the guarantee:

- An `Enroll` plan whose registration's engine has no qualified `transaction` row is refused with
  `pipeline.execution.local_write_refused`, `reason: unqualified_transactional_target`
  (`details.registration`, `dialect`, `qualification`, `qualification_reason`). Oracle today.
- An `Enroll` plan with an enrolled write whose operation is not qualified on the engine is refused
  with `reason: unqualified_write_operation` (`details.writes`: each write's `node_id`,
  `registration`, `via`, `operation` and `qualification`). Today the only unqualified operations
  on a qualified engine are the MySQL and SQL Server inserts, which DML admission
  ([pipeline contract §4.4](pipeline-contract.md#44-json-structure-dml-node)) refuses first with
  `dml_insert_unqualified`; this rule is the planner's own backstop.
- An insert whose declared key type was not measured on its engine is refused by DML admission
  with `dml_insert_unqualified` BEFORE any business statement, even where the engine returns keys
  for other types: the message reads "not qualified to return `<TYPE>` keys" and `details.key_type`
  names the type (PostgreSQL today: every type the contract admits is measured, so this is the
  rule a future key type meets, not a refusal a customer sees now). The node's own backstop reads
  the same decision before its input is read.
- At the first lease, a registration repointed since planning to an engine the transaction does
  not cover OR has not qualified is refused with `reason: registration_ineligible` and no lease.

The table below is `LocalWriteQualification.ROWS` (modules/datasources, beside the dialect
capabilities), row for row — `LocalWriteQualificationSpecDriftTest` fails on any difference. The
runtime reads the default storage only (the MyISAM row is a recorded limitation, not a check the
executor makes per table), and an insert is qualified only when BOTH key modes are, because which
one a run takes is decided per input row. Since #1036 round 2 an insert row also names the
**key type** it was measured with (`INTEGER`, `BIGINTEGER` or `STRING`, the contract's declared
canonical key types): a qualified row covers its own type only, a refused or unavailable engine's
row covers every type (`any`), and a type no row covers is refused — never admitted under another
type's evidence. `-` marks a row that has no key.

| Engine | Driver | Server | Storage | Operation | Key mode | Key type | Status | Reason |
|---|---|---|---|---|---|---|---|---|
| `POSTGRES` | org.postgresql:postgresql 42.7.13 | PostgreSQL 16 (postgres:16-alpine) | heap table | `transaction` | `none` | `-` | `qualified` | qualified: uncommitted rows hidden from a second connection, commit and rollback observed, statement timeout and lost commit acknowledgement end without a replay |
| `POSTGRES` | org.postgresql:postgresql 42.7.13 | PostgreSQL 16 (postgres:16-alpine) | heap table | `update` | `none` | `-` | `qualified` | qualified: affected_rows observed for zero and several matches, rolled back with the family |
| `POSTGRES` | org.postgresql:postgresql 42.7.13 | PostgreSQL 16 (postgres:16-alpine) | heap table | `delete` | `none` | `-` | `qualified` | qualified: affected_rows observed for zero and several matches, rolled back with the family |
| `POSTGRES` | org.postgresql:postgresql 42.7.13 | PostgreSQL 16 (postgres:16-alpine) | heap table | `writeback_append` | `none` | `-` | `qualified` | qualified: appended rows committed with the family and rolled back with it |
| `POSTGRES` | org.postgresql:postgresql 42.7.13 | PostgreSQL 16 (postgres:16-alpine) | heap table | `writeback_replace` | `none` | `-` | `qualified` | qualified: cleared with a transactional DELETE; old rows survive a later failure |
| `POSTGRES` | org.postgresql:postgresql 42.7.13 | PostgreSQL 16 (postgres:16-alpine) | heap table | `insert` | `generated` | `INTEGER` | `qualified` | qualified: the driver returns the declared column under its own label, correlated per row, for the key type of the row |
| `POSTGRES` | org.postgresql:postgresql 42.7.13 | PostgreSQL 16 (postgres:16-alpine) | heap table | `insert` | `supplied` | `INTEGER` | `qualified` | qualified: the driver returns the declared column under its own label, correlated per row, for the key type of the row |
| `POSTGRES` | org.postgresql:postgresql 42.7.13 | PostgreSQL 16 (postgres:16-alpine) | heap table | `insert` | `generated` | `BIGINTEGER` | `qualified` | qualified: the driver returns the declared column under its own label, correlated per row, for the key type of the row |
| `POSTGRES` | org.postgresql:postgresql 42.7.13 | PostgreSQL 16 (postgres:16-alpine) | heap table | `insert` | `supplied` | `BIGINTEGER` | `qualified` | qualified: the driver returns the declared column under its own label, correlated per row, for the key type of the row |
| `POSTGRES` | org.postgresql:postgresql 42.7.13 | PostgreSQL 16 (postgres:16-alpine) | heap table | `insert` | `generated` | `STRING` | `qualified` | qualified: the driver returns the declared column under its own label, correlated per row, for the key type of the row |
| `POSTGRES` | org.postgresql:postgresql 42.7.13 | PostgreSQL 16 (postgres:16-alpine) | heap table | `insert` | `supplied` | `STRING` | `qualified` | qualified: the driver returns the declared column under its own label, correlated per row, for the key type of the row |
| `ORACLE` | com.oracle.database.jdbc:ojdbc11 23.7.0.25.01 | Oracle Database (no environment) | heap table | `transaction` | `none` | `-` | `unavailable` | unavailable: no project-approved licensed Oracle test environment; qualification is unfinished |
| `ORACLE` | com.oracle.database.jdbc:ojdbc11 23.7.0.25.01 | Oracle Database (no environment) | heap table | `insert` | `generated` | `any` | `unavailable` | unavailable: no project-approved licensed Oracle test environment; qualification is unfinished |
| `ORACLE` | com.oracle.database.jdbc:ojdbc11 23.7.0.25.01 | Oracle Database (no environment) | heap table | `insert` | `supplied` | `any` | `unavailable` | unavailable: no project-approved licensed Oracle test environment; qualification is unfinished |
| `ORACLE` | com.oracle.database.jdbc:ojdbc11 23.7.0.25.01 | Oracle Database (no environment) | heap table | `update` | `none` | `-` | `unavailable` | unavailable: no project-approved licensed Oracle test environment; qualification is unfinished |
| `ORACLE` | com.oracle.database.jdbc:ojdbc11 23.7.0.25.01 | Oracle Database (no environment) | heap table | `delete` | `none` | `-` | `unavailable` | unavailable: no project-approved licensed Oracle test environment; qualification is unfinished |
| `ORACLE` | com.oracle.database.jdbc:ojdbc11 23.7.0.25.01 | Oracle Database (no environment) | heap table | `writeback_append` | `none` | `-` | `unavailable` | unavailable: no project-approved licensed Oracle test environment; qualification is unfinished |
| `ORACLE` | com.oracle.database.jdbc:ojdbc11 23.7.0.25.01 | Oracle Database (no environment) | heap table | `writeback_replace` | `none` | `-` | `unavailable` | unavailable: no project-approved licensed Oracle test environment; qualification is unfinished |
| `MSSQL` | com.microsoft.sqlserver:mssql-jdbc 12.10.2.jre11 | SQL Server 2022 16.0.4275 (pinned digest) | rowstore table | `transaction` | `none` | `-` | `qualified` | qualified: uncommitted rows hidden from a second connection, commit and rollback observed, statement timeout and lost commit acknowledgement end without a replay |
| `MSSQL` | com.microsoft.sqlserver:mssql-jdbc 12.10.2.jre11 | SQL Server 2022 16.0.4275 (pinned digest) | rowstore table | `update` | `none` | `-` | `qualified` | qualified: affected_rows observed for zero and several matches, rolled back with the family |
| `MSSQL` | com.microsoft.sqlserver:mssql-jdbc 12.10.2.jre11 | SQL Server 2022 16.0.4275 (pinned digest) | rowstore table | `delete` | `none` | `-` | `qualified` | qualified: affected_rows observed for zero and several matches, rolled back with the family |
| `MSSQL` | com.microsoft.sqlserver:mssql-jdbc 12.10.2.jre11 | SQL Server 2022 16.0.4275 (pinned digest) | rowstore table | `writeback_append` | `none` | `-` | `qualified` | qualified: appended rows committed with the family and rolled back with it |
| `MSSQL` | com.microsoft.sqlserver:mssql-jdbc 12.10.2.jre11 | SQL Server 2022 16.0.4275 (pinned digest) | rowstore table | `writeback_replace` | `none` | `-` | `qualified` | qualified: cleared with a transactional DELETE; old rows survive a later failure |
| `MSSQL` | com.microsoft.sqlserver:mssql-jdbc 12.10.2.jre11 | SQL Server 2022 16.0.4275 (pinned digest) | rowstore table | `insert` | `generated` | `any` | `refused` | refused: the driver labels the key GENERATED_KEYS (SCOPE_IDENTITY()), not the declared column |
| `MSSQL` | com.microsoft.sqlserver:mssql-jdbc 12.10.2.jre11 | SQL Server 2022 16.0.4275 (pinned digest) | rowstore table | `insert` | `supplied` | `any` | `refused` | refused: the driver labels the key GENERATED_KEYS, not the declared column, and returns a NULL key for a supplied key on a column without IDENTITY |
| `MYSQL` | com.mysql:mysql-connector-j 9.7.0 | MySQL 8.4 (mysql:8.4) | InnoDB | `transaction` | `none` | `-` | `qualified` | qualified: uncommitted rows hidden from a second connection, commit and rollback observed, statement timeout and lost commit acknowledgement end without a replay |
| `MYSQL` | com.mysql:mysql-connector-j 9.7.0 | MySQL 8.4 (mysql:8.4) | InnoDB | `update` | `none` | `-` | `qualified` | qualified: affected_rows observed for zero and several matches, rolled back with the family |
| `MYSQL` | com.mysql:mysql-connector-j 9.7.0 | MySQL 8.4 (mysql:8.4) | InnoDB | `delete` | `none` | `-` | `qualified` | qualified: affected_rows observed for zero and several matches, rolled back with the family |
| `MYSQL` | com.mysql:mysql-connector-j 9.7.0 | MySQL 8.4 (mysql:8.4) | InnoDB | `writeback_append` | `none` | `-` | `qualified` | qualified: appended rows committed with the family and rolled back with it |
| `MYSQL` | com.mysql:mysql-connector-j 9.7.0 | MySQL 8.4 (mysql:8.4) | InnoDB | `writeback_replace` | `none` | `-` | `qualified` | qualified: cleared with a transactional DELETE; old rows survive a later failure |
| `MYSQL` | com.mysql:mysql-connector-j 9.7.0 | MySQL 8.4 (mysql:8.4) | InnoDB | `insert` | `generated` | `any` | `refused` | refused: the driver labels the key GENERATED_KEY (the session's LAST_INSERT_ID), not the declared column |
| `MYSQL` | com.mysql:mysql-connector-j 9.7.0 | MySQL 8.4 (mysql:8.4) | InnoDB | `insert` | `supplied` | `any` | `refused` | refused: the driver labels the key GENERATED_KEY, not the declared column, and returns no key row for a supplied key on a column without AUTO_INCREMENT |
| `MYSQL` | com.mysql:mysql-connector-j 9.7.0 | MySQL 8.4 (mysql:8.4) | MyISAM | `transaction` | `none` | `-` | `refused` | refused: a non-transactional table keeps its rows after the rollback; transactional tables (InnoDB) are a prerequisite |

**What the evidence observed (2026-11-21, `LocalTransactionDialectQualificationTest`, modules/dag,
25 cases on real servers with the pinned drivers, every effect read from a SECOND connection).**
Servers PostgreSQL 16.15, MySQL 8.4.11 (InnoDB) and SQL Server 16.00.4275; drivers pgjdbc 42.7.13,
Connector/J 9.7.0 and mssql-jdbc 12.10.2.0. The connection's own isolation was recorded, not set:
`READ_COMMITTED` on PostgreSQL and SQL Server, `REPEATABLE_READ` on MySQL. On all three: rows the
family wrote were invisible to the second connection until the single commit (on SQL Server the
second reader BLOCKS on the writer's locks — error 1222 under a short `LOCK_TIMEOUT` — rather
than seeing them); UPDATE/DELETE `affected_rows` matched zero and several rows; a failing node
rolled back every enrolled write, and a `replace` write-back's old rows survived the rollback; a
statement blocked on another session's row lock ended at the node's query timeout
(`pipeline.node.query_timeout`) and rolled back; a connection cut before the commit reached the
server ended `OUTCOME_UNKNOWN` (`commit_refused`) with the server rolling back; and a commit whose
acknowledgement was dropped ended `OUTCOME_UNKNOWN` (`commit_unanswered_within_budget`) with the
rows landed exactly once and nothing replayed. The driver key probe ran `DmlKeys.read` against each
engine: Connector/J labels the returned key `GENERATED_KEY` and mssql-jdbc `GENERATED_KEYS`, never
the declared column, so the strict per-row key correlation refuses both key modes there.

**Measured key types (#1036 round 2).** Every key type the contract admits
(`DmlKey.SUPPORTED_TYPES`: `INTEGER`, `BIGINTEGER`, `STRING`) and what pinned-driver evidence stands
behind it, per engine. Each admitted type is linked to a suite that runs a real insert on a real
server with the pinned driver, in both key modes, and reads the stored rows back on an independent
connection:

| Engine | Key type | Generated | Supplied | Evidence (real server, pinned driver) |
|---|---|---|---|---|
| `POSTGRES` | `INTEGER` | measured | measured | `LocalTransactionDialectQualificationTest`, the driver key probe and the enrolled insert (modules/dag): `DmlKeys.read` against pgjdbc returns the declared column for a generated and a supplied key, and the enrolled run commits both rows with the supplied id read back from a second connection |
| `POSTGRES` | `BIGINTEGER` | measured | measured | `DmlOperationResultsIntegrationTest` (tests/integration-tests): physical column `order_id`, empty input, correlation beyond 2^53, canonical JSON output |
| `POSTGRES` | `STRING` | measured | measured | `DmlKeyTypeQualificationIntegrationTest` (tests/integration-tests): `text`, `varchar(40)` and `uuid` key columns, one generated and one supplied row per run, input-order output with every id a JSON string, the payload-to-key read back on the test's own connection equal to the product's output, the empty staged input, and a later node's failure rolling the generated and the supplied key back |
| `MYSQL` | any | refused | refused | the driver labels the key `GENERATED_KEY`, not the declared column (`LocalTransactionDialectQualificationTest` key probe) |
| `MSSQL` | any | refused | refused | the driver labels the key `GENERATED_KEYS`, not the declared column (same probe) |
| `ORACLE` | any | unavailable | unavailable | no project-approved licensed test environment |

The `STRING` measurement is as wide as its fixtures and no wider. Measured physical column types are
`text`, `varchar(n)` and `uuid`; a `char(n)` column (blank-padded by the server, so a returned key can
differ from the one supplied) was **not** measured, and a key the server returns changed — for
example an upper-case UUID that `uuid` stores and returns in lower case — fails the node as
`pipeline.node.dml_key_correlation_failed` (`key_rewritten`), keeps no row (asserted by the same suite)
and never puts the key value in the diagnostic. `LocalWriteQualificationSpecDriftTest`
holds this document's table to the runtime matrix, but a drift test proves only that the two agree: the
measurements are the suites above, and removing a type's rows turns each of them red (the type is
refused before any business statement).

**Changing a row** is a code change with evidence: a new engine version, driver pin or operation
is QUALIFIED only after `LocalTransactionDialectQualificationTest` covers it against a real server
— never by editing the status. Oracle stays `unavailable` until a project-approved licensed test
environment exists; its runs are refused, not enrolled and not run as independent commits.

### 16.7 Operating the transaction (#1036)

**Configuration.** There is no opt-in and no flag: on deployment, every run of every version —
including versions saved long before the upgrade, schedules and published APIs — is planned by
§16.4 and admitted by §16.6. The isolation level is the customer database's. The one setting that
matters is the existing `datapipelines.executor.execution-timeout-seconds` (default `600`,
[configuration](configuration.md)), which bounds the whole run AND the commit wait (§16.5); keep
it.

**Before upgrading: the offline compatibility report.** It runs the SAME planner run admission
uses over every version the upgraded executor may run, and prints which it will enroll and which
it will refuse, and why — without starting the application and without touching a customer
database:

```
SPRING_DATASOURCE_URL=jdbc:postgresql://<metadata-host>:5432/<db> \
SPRING_DATASOURCE_USERNAME=<role> SPRING_DATASOURCE_PASSWORD=<password> \
  ./scripts/local-write-compatibility-report.sh [path/to/datapipelines-app.jar]
```

(the script runs `java -Dloader.main=co.datapipelines.application.compatibility.LocalWriteCompatibilityCli
-jar datapipelines-app.jar`; `DATAPIPELINES_PIPELINES_MAX_COMPOSITION_DEPTH` is honoured, and
`DATAPIPELINES_REPORT_JAVA_OPTS` carries extra JVM options such as `-Djava.io.tmpdir=<dir>`, split on whitespace).

- **What it inspects:** for every workspace, each pipeline's CURRENT version, every version a live
  pipeline schedule pins (payload schema 2), and every version a published API's current version
  pins (a `POST`/`PUT`/`DELETE` API may write). Pinned children are walked by the planner exactly
  as at run time. A version reached from several places is one line naming every source.
- **Which schema it reads:** the report runs BEFORE the upgrade, against the metadata store the
  previous release still owns, so it works on that schema and on the current one. A store without
  `published_endpoints.method` (before V65, #1037) is read through a read-only projection that
  labels every route `GET` — the label V65's own backfill gives every existing row — so a legacy
  route's pin is reported as `endpoint:GET:<path>`, none dropped and none reinterpreted; a store
  with the column is read as stored. It never applies a migration and never boots the application.
- **What it reads:** the metadata store only, through ONE session that is read-only on the client
  and on the server (`SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY`, so the server refuses
  a write with SQLSTATE `25006`); a `SELECT`-only role is enough and recommended. Registrations
  are resolved from metadata by name and engine; no credential is decrypted, no pool is built and
  no customer connection is opened — any such call is refused and fails the report.
- **What it prints (stdout):** one line per version —
  `workspace=<w> pipeline=<name> version=<n> source=<current|schedule:<name>|endpoint:<METHOD>:<path>> verdict=<unchanged|enrolled|refused|unreadable> [reason=<reason>] [details={…}]`
  — then `SUMMARY versions=<n> unchanged=… enrolled=… refused=… unreadable=…`. Details are
  identifiers only (registration names, node ids, the trail through children); no SQL, row, URL,
  host, user or password is printed. Library logging goes to stderr.
- **Exit:** `0` report produced; `1` it could not be (stderr names the exception class only, never
  the URL); `2` usage (no jar, no `SPRING_DATASOURCE_URL`).
- **Acting on it:** a `refused` version will be refused at its first run after the upgrade, with
  the same reason. Fix it first (one durable destination per run; DDL out of a writing run; an
  Oracle writer moved or accepted as refused), or accept the refusal knowingly. An `unreadable`
  line (a pin the store does not hold, a schema-1 schedule payload, a body that does not parse)
  was not inspected — check it by hand.

**Unknown outcomes.** Each execution records its outcome; `OUTCOME_UNKNOWN` is alertable on its own
(`datapipelines.executions.local_write_transactions{outcome="unknown"}`, and the stale sweep's
`execution.outcome_unknown` ERROR and `datapipelines.executions.outcome_unknown_swept`, §16.5). The
engine never re-runs business SQL to settle one. To investigate: look up the execution by its id
([REST §10](rest-api.md#10-execution-history), or the MCP execution tools) for its status, error
and timing; on the metadata database its `pipeline_executions` row shows `commit_attempted_at`
(the commit was called) and `commit_confirmed_at` (the driver confirmed it — absent on an unknown
outcome). Then check the target database for the run's writes BEFORE any deliberate new run;
re-run only once you know the first did not land, or make the re-run safe to repeat.

**Rolling back the executor.** Stop admitting runs (pause schedules, disable mutating APIs, stop
interactive traffic), let in-flight runs drain or abort them explicitly, preserve every unknown
outcome and its record (never rewrite one to `FAILED`), then revert the executor — the schema half
is [metadata-db §7.5](metadata-db.md#75-rolling-back-v66-execution-commit-outcomes-1035), whose
barrier refuses while an unknown outcome or unsettled commit attempt exists. A run admitted after a
downgrade runs as independent commits again (§16.2).

---

## Appendix A: Change Log

| Date | Version | Author | Change |
|---|---|---|---|
| 2026-12-21 | v1.56 | 809 (#809) | **§8.2:** the staging rows name DuckDB's cases and the three scratch codes — `pipeline.staging.scratch_exhausted` (retry after release; a delivery polls and ends `lake.capacity.busy`), `scratch_blocked` (permanent until an operator clears the scratch directory or raises `scratch-bytes`) and `scratch_limit_exceeded` (a database outgrows its grant) — each with its remedy, linking Staging §8.5. **§5.1:** step 8 and its note list the scratch refusals as setup failures (`failed_node_id = null`) for a standalone execution and a managed delivery, and leave a node's `scratch_limit_exceeded` a node failure. **§6.4.1:** the post-write budget check on either engine — H2's JVM-wide heap reading, DuckDB's `duckdb_memory()` sum and the separate locked `staging-memory-limit`. **§9:** the Lifetime paragraph names the table drop as H2's and describes DuckDB's close and finalizer. No behavior changed. |
| 2026-12-16 | v1.55 | 1289 (#1289, R02b result recovery) | **§6.4.2:** shared content is computed once by a server-owned computation and recorded before any execution is bound to it; claims, leases, continuation, invalidation and removal. The shipped application still grants nothing. |
| 2026-12-15 | v1.54 | 1288 (#1288, R02a result references) | **§6.4.2:** the store is addressed by a result reference; the binding commits with the success before any success event; the reuse decision, off in the shipped application. |
| 2026-12-15 | v1.53 | 1285 (#1285, F02a write admission) | **§16.4:** documents `SettledLocalWriteExecutor` wrapping `LocalWriteTransaction.withParticipant` for settled PostgreSQL writes (`dp_settlement` v1) while preserving V66 `CommitLedger` / `OUTCOME_UNKNOWN` and unchanged standalone System execution, plus the packaged operator check `scripts/check-write-settlement.sh`. |
| 2026-12-01 | v1.52 (no bump) | 846 (#846) | §5.3's heap bullet: a JavaScript body far past the heap limit is always stopped, usually as a HEAP refusal and sometimes as a timeout at the wall clock, when the sandbox's heap measurement loses the race (three measured runs of the breach suite's array-fill case; the suite accepts either stop for that one case; the cause is #1176). No behaviour changed. |
| 2026-11-21 | v1.52 | 1036 r2 (#1036) | **§16.6 (R2):** the matrix carries the measured key type per insert row (`LocalWriteQualification.insertStatus`/`qualifiedKeyTypes`), DML admission and the node backstop refuse an unmeasured key type with `dml_insert_unqualified` (`details.key_type`) before any business statement, and the new "Measured key types" table links every admitted type to its real-driver evidence — PostgreSQL `STRING` (`text`, `varchar`, `uuid`) added by `DmlKeyTypeQualificationIntegrationTest`; `char(n)` and an upper-case UUID are stated limits. **§16.7 (R1):** the offline report reads a pre-V65 store (legacy routes reported as `GET`) as well as the current schema, held by `LocalWriteCompatibilityPackagedIntegrationTest` (packaged command, V64 then current schema). The wrapper script also honours `DATAPIPELINES_REPORT_JAVA_OPTS` for extra JVM options. |
| 2026-11-21 | v1.51 | 1036 (#1036) | **§16.6 Engine qualification:** the runtime qualification matrix (engine, pinned driver, server, storage, operation, key mode, status, reason — `LocalWriteQualification.ROWS`, held to this table by `LocalWriteQualificationSpecDriftTest`) and the admission rules that read it: `unqualified_transactional_target` (Oracle, unavailable), `unqualified_write_operation`, and the enlist re-check; what the real-server evidence observed on PostgreSQL, MySQL and SQL Server; MySQL/SQL Server inserts and non-transactional MySQL storage stay refused. **§16.7 Operating the transaction:** no opt-in, the execution timeout, the offline compatibility report (`scripts/local-write-compatibility-report.sh`: current, schedule-pinned and API-pinned versions through the same planner, read-only, no customer connection), investigating an unknown outcome, and draining before an executor rollback. §16.4 points at both. |
| 2026-11-21 | v1.50 | 1035 r5 (#1035) | **§16.5** the confirmed row: the Redis store judges a result by the rows its read returned — a range the header counts rows in that reads back empty or short (rows lost between the existence check and the row read) is absent, so the read-back reports `result_unavailable` and withholds `data_ready`; pages beyond the end and zero-row results are unchanged. |
| 2026-11-21 | v1.49 | 1035 r4 (#1035) | **§16.5** the confirmed row: a stored result whose header survives but whose rows list is gone is lost, not an empty result — the Redis store's `describe` and `page` answer absent for it, so the read-back reports `result_unavailable` and withholds `data_ready`; a genuine zero-row result is unchanged. |
| 2026-11-21 | v1.48 | 1035 r3 (#1035) | **§16.5** the confirmed row: the held result is read back from the store after the confirmation, before the terminal event; a lost result is `SUCCESS` with `result_unavailable` on the terminal row (with the prepared counts) and no `data_ready`. Every caller run's terminal row now carries its result counts. |
| 2026-11-21 | v1.47 | 1035 r2 (#1035) | **§16.5** corrected after the review: a held child's completion reaches no history surface until the root settles, and the settlement publishes its terminal event with the root's outcome (R2); the hung commit is bounded by the execution budget and ends `OUTCOME_UNKNOWN` instead of "Not bounded" (R3); the stale sweep decides in one statement and alerts per unknown (R1/R4). |
| 2026-11-20 | v1.46 | 1035 (#1035) | **§16.5 The commit boundary and `OUTCOME_UNKNOWN`:** nothing is exposed before the root's commit (held result, provisional children, no child `data_ready`); the durable `commit_attempted_at`/`commit_confirmed_at` boundary stamped around the customer commit; the terminal funnel (never attempted → rollback statuses, attempted → `OUTCOME_UNKNOWN`, confirmed → `SUCCESS` with `result_unavailable` kept separate from the status); the stale sweep's three-way label; the surfaces that show it; the unbounded hung commit stated. §16.4's "FAILED, outcome unknown" and "#1035 owns" prose corrected. |
| 2026-11-20 | v1.45 | 1034 (#1034) | §16.4 gains **DML results inside the transaction**: an insert's per-row execution and key correlation on the participant connection, its result staged/materialized before the commit and unpublished until the settle, and the node-local transaction a multi-row insert takes off the family transaction; and **DML admission over the pinned family**: the write-set walk applies the DML shape rules and the current insert qualification to the root and every reachable pinned child before any business write, the refusal naming the child, with the per-execution and per-node checks kept as backstops. |
| 2026-11-18 | v1.44 | 1033 (#1033) | §16 gains the exception the blockquote now carries and **§16.4: the single-registration local write transaction** — automatic root-only planning of the durable write set (DML-with-datasource source, DQL/PIPELINE `output.target: "datasource"`, external DDL counted separately; registrations unique by name; POSTGRES/MYSQL/MSSQL/ORACLE eligible), refusal with `pipeline.execution.local_write_refused` before any business write, the lazy one-connection lease with participant writes withholding committed evidence, root-only single commit after result materialization (terminal success after it), rollback on every other terminal path, the unknown-outcome honesty on a refused/lost commit ack (`pipeline.execution.local_write_commit_failed`, no re-run), and the §4.1 meter `datapipelines.executions.local_write_transactions`. The §16.1 seam table row and §16.2's atomic-parts paragraph carry the pointer; §16.3's rejections stand. |
| 2026-11-12 | v1.43 | #905 review F1 | §10.1 shutdown and crash: the result-history write deferred behind an unconfirmed insert is also an in-memory continuation that can remain pending after the execution finishes and be lost on process exit. |
| 2026-11-12 | v1.42 | #905 result columns survive write ordering | §10.1 "lifecycle writes are bounded too" paragraph: the result-history write (`recordResult`) is ordered behind an unconfirmed RUNNING insert like the terminal UPDATE, and the terminal UPDATE keeps recorded result columns (writes them only when given values); a result write matching no row is one WARN. |
| 2026-11-12 | v1.41 | #821 invariants count a table caller output | §6.3.4 invariants paragraph: the recorded gap is closed — a `table` caller output's gated rows count with its inputs toward `max-input-rows` (refused as `pipeline.script.invariants_too_large`), a tempdb output's gated rows are not counted twice, and nothing changes when no invariant is declared (record §5.4: rows + rejects + table inputs). |
| 2026-11-12 | v1.40 | #463 review F1 | §8.2: distinguish measured rows from the fixed LAKE, ORACLE and MSSQL limits, record the host-run MSSQL experiment, and state the lifecycle and write-refusal claims at their measured scope. |
| 2026-11-12 | v1.39 | #463 read-only execution at the connection | §8.2: read-only paths (dashboard sources, published GET endpoints, their composed children) run each DQL node's datasource statements in the per-lease read-only mode; the restore-and-evict guarantee, the failure codes, the write-shaped-DQL behaviour change, the honest limit, and the measured per-dialect table (`DATABASE` on Postgres, MySQL and SQLite) held to the code by `ReadOnlyEnforcementSpecDriftTest`. |
| 2026-11-12 | v1.38 | 325 (#325) | §10.1: a terminal write never overtakes its unconfirmed RUNNING insert — the UPDATE is ordered behind the insert's completion handle (dispatched after it lands, dropped with a WARN if it fails), counted once, no second lifecycle wait; the composition no longer ends as a sweep-marked ABORTED. A fail-closed run's late insert is still reaped by the sweep beside its `record_unwritable` trail (stated). |
| 2026-11-06 | v1.37 | #708 the Prometheus scrape | §5.3: the abandoned-evaluation gauge is `datapipelines.script.evaluations.abandoned` — renamed from the un-prefixed `script.evaluations.abandoned`, which broke observability §4.1's `datapipelines.` prefix rule (the failure-flow and telemetry record §7). The meter is unchanged otherwise. |
| 2026-11-04 | v1.36 | #780 script-invariants docs | §4's pool bullet points at configuration §3.28 for the configured bounds (the stale "4/64 design defaults; 7c lands the configuration block" and "the catalog row arrives with that lane" are gone) and names `pipeline.script.pool_exhausted`; §5.4's invariant paragraph states the read-back bound's COMBINED count — rows + rejects + table inputs, row mode adding the streamed input and a caller output's buffered rows and rejects — and records the known gap (a `table` caller output's gated rows are not counted). No behaviour change. |
| 2026-10-25 | v1.35 | #711 | The ambient-read table names JSONata's `$random()` / `$shuffle()` refusals, including `$eval` and aliases. |
| 2026-10-22 | v1.34 | 8b (#8) | §5.3 documents both engines, the per-engine bounds and structured console logging. |
| 2026-10-21 | v1.33 | #640 the script-node rename (script-node-rename lane, V50, owner ruling 2026-10-20) | **The TRANSFORM node is the SCRIPT node throughout**: the node-type prose and its section anchors, the `pipeline.script.*` refusal codes, the `datapipelines.script.*` budget keys and the meter `script.evaluations.abandoned` (was `transform.…`). A rename only: no behaviour, route, permission or key change beyond the names, and no alias (the ruling). The visualization block's `transform` key, `transform.template` / `transform.inputs` and the CSS/SVG sense keep their word. |
| 2026-10-20 | v1.32 | #569 | The concurrency gauge is bound by the execution-slot bean, once per instance. Executor construction does not register it; rebinding the same pool is a no-op and a different pool fails fast. |
| 2026-10-03 | v1.31 | #403 never-started reservation release | **§11.2/§11.3**: REST and MCP release before-start failures using atomic execution-id compare-and-delete; started reservations stay claimed. Stored JSON field names corrected to camelCase; crashed originals and attached followers retain the id-free 410. |
| 2026-10-02 | v1.30 | 328 (#328) the result history gains the schema | **The result-history bookkeeping** (`recordResult` — the surfaces' write that fills `result_row_count` / `result_size_bytes` after `execute` returns the result ref) now also records `result_schema_json` (V47) — the materialized result's columns as the driver reported them, `{name, type, nullable}` (pipeline-contract §3.3.1). History, not availability: it survives the Redis TTL, and the release flip copies it. Past the record bounds (256 columns, 128 characters per name) the record is NULL with a `warn` — never a failed execution. A `direct`/`directSink` delivery (a PIPELINE child, a dashboard refresh) writes no stored result and therefore no record, exactly as it writes no row count. |
| 2026-10-02 | v1.29 | lane 324 (#324) | §11.2: the retry's behaviour inside the original's start window is stated — a retry landing before the original's first event (up to the 10 s lifecycle write bound) waits for it (the attach follows the log for ~15 s, above the bound) and then streams the original's events, instead of the premature `410` with an id whose row did not resolve yet; a never-started original answers the id-free `410 result.expired` (`reason: original_not_started`), an expired log keeps `reason: event_log_expired` with the id. The attach consults the execution row; no new config key (the wait is the log follower's existing give-up patience). |
| 2026-09-30 | v1.28 | lane 336 (#336 D5) | §10.1's Failures paragraph: the terminal row's two degraded diagnostics are now stated — an unserializable context snapshot logs the failure's class (the row keeps its insert-time `parameters_json`, unchanged), and an unreadable aborted-duration read records 0 with a WARN that the duration is unknown (metadata-db §8.3's terminal-row rule kept; never a fabricated duration). |
| 2026-09-30 | v1.27 | lane 336 (#336 D1) | §6.4 gains **the source connection's streaming commit** rule: `SourceStreaming.enable`'s out-of-autocommit and the finally's unconditional commit were documented in the code only, and the commit's own refusal was discarded (`runCatching`) on every path — a successful node whose finalizing commit refused reported SUCCESS. Now: on a node that returned, a refused commit fails it with the new catalogued `pipeline.node.commit_failed` (§13.4, 502); on a failing or cancelled node the refusal is `addSuppressed` to the primary failure, which stays the verdict. |
| 2026-09-29 | v1.26 | L2 (#10) the dashboard runtime | §5.3 gains the **dashboard refresh** row: `ExecutionSlots.acquireInstanceOnly` — all-or-none, instance-only, bounded-wait admission with one lease per execution and no per-user slot. `ExecutionTrigger.DASHBOARD` (V43) is a root execution whose caller node streams into an in-memory `directSink` (the second caller of `ExecuteRequest.directSink`, after a PIPELINE child): it writes NO stored result and no `result_row_count`, and only its refresh's abort cancels it. `ResultBytes` (public) is the ONE row-byte accounting the result store and the dashboard collector share; `RefreshAbortFlags` (`dp:refresh-abort:{refresh_id}`) is the refresh-level twin of `CancellationFlags`. |
| 2026-09-29 | v1.25 | the 306 merge's security pass (#311) | §10.1: the terminal UPDATE that matches no row is counted (`lifecycle_write_failed`) and logged, and the composition of the two late-landing cases is stated (#325); the bound now reaches the emitter's caller-side wait through `ExecutorConfig` (the bean had not copied it); the lifecycle failure lines log class + SQLState at WARN (§3.4G). |
| 2026-09-29 | v1.24 | 306/#311 (the execution row's order and bounds) — numbered after 266's v1.21 | §10.1: the RUNNING row is written BEFORE the live send (#306 — an id never reaches a client before the id resolves; the started hook still runs first, the scheduler barrier is unchanged); the two lifecycle writes gain `datapipelines.executor.lifecycle-write-timeout-seconds` (#311) in two layers — a JDBC `queryTimeout` on the two statements plus the emitter's caller-side wait (a statement timeout cannot reach a never-answering database; measured) — with the outcomes stated (`recorded = false` / the row left RUNNING for the stale sweep, counted `datapipelines.executions.lifecycle_write_failed`), and the "honest limit" paragraph replaced by the residual that remains (an abandoned statement holds its pool thread until the database answers). |
| 2026-09-29 | v1.23 | the 307 merge's security pass (#314) | §5.3's depth bullet: on the save and validate paths the compile-time ceiling's refusal is the templates validator's failure list (`template.validation.syntax_error`, `invariant_invalid` for an invariant, `details.kind: DEPTH`) — the merged branch let `ScriptResourceLimitException` escape `validate` as the catalogued 500 on every save path; the skill's transforms-evaluation sentence says the same. |
| 2026-09-29 | v1.22 | lane 307 (#314) | §5.3's depth bullet gains the compile-time nesting ceiling: the library's parser recurses per level and 500 nested brackets overflowed a 256 KB stack inside the parse (measured; the conformance suite's 1-in-13 red), so `compile` refuses past a fixed ceiling of 64 bracket levels before the library parses (`pipeline.transform.resource_limit`, kind DEPTH — no new code), and both boundaries turn any residual stack overflow into the same refusal. The evaluate-time bound and every measured outcome are unchanged; the ceiling is a stack-safety constant, not a config key. |
|---|---|---|---|
| 2026-09-26 | v1.19 | 260 the depth-accounting fix (#260) | §5.3's script-engine bullet and the honest-bounds table re-measured: the library `Timebox` returned early on `isParallelCall` frames (second and later object pairs/arguments), leaking one depth unit per item on set-level shapes and skipping the clock check in those frames — the engine now counts every evaluate entry/exit itself. Deep-recursion row outcome UNCHANGED (the loop is tail-recursive; the library trampolines it; TIME catches it — the trampoline, not `isParallelCall`, is the mechanism); a non-tail-recursive lambda nests for real and depth refuses it at `max-depth` nested calls. No table outcome flipped; the doc never hand-writes the numbers. |
| 2026-09-25 | v1.18 | scheduler lane 1 (#9) | §5.3 gains the scheduler's row: `ExecutionSlots.acquire` returns a `SlotLease` taken before the scheduler claims a run's start (acquire-before-claim, R4), carried in `ExecuteRequest.slotLease` and adopted by `withSlot`; `max-concurrent-runs` is the system identity's per-user bound. Executions a schedule fires carry `triggeredVia = SCHEDULE` ([Enums §18](enums.md#18-executiontrigger--how-execution-was-initiated)); they run the ordinary path — same emitter, same `execution_events`, no SSE consumer — and a scheduled launch fails closed: the execution runs only once its `RUNNING` row is written (the recording emitter's `failClosedOnRecord`). Status caught up (it read v1.14 after v1.17's row). |
| 2026-09-24 | v1.17 | 7c the TRANSFORM node (#7) | §6.3.4: the TRANSFORM node's executor — per-mode driving (row streams `result-batch-size` batches off one cursor into `stageRows` sequences; rejects take a second pass; table/value load capped-before-loading and evaluate once), every evaluation on §5.3's pool under the node deadline minus `cancel-grace-seconds`, the §5.1 cover/nullable input checks, the type gate with batch and row numbers, invariants read back from the WRITTEN tempdb tables under `max-input-rows` (and unbounded streaming with none declared), strict, §5.5 atomicity (the sibling table dropped by the executor), the caller-supplied skip, and the lease answer (a `withQuery` read may be open while `stageRows` writes — different connections of the execution's pool, `max-connections` ≥ 2). §6.5: a TRANSFORM reads the same staged tables; §7: `rows_in` / `rows_rejected` / `invariants_checked` on `NodeResult`/`NodeStats`; §8.2: the §13.18 family documented as carried codes. |
| 2026-09-23 | v1.16 | 7a merge review (#7) | §5.3 "The script engine seam": the evaluation pool is a **bulkhead** — an abandoned evaluation's thread keeps its slot until it ends (the thread, not the caller, returns the permits), so at most `size` evaluation threads are alive, abandoned ones included; a caller waits for a slot at most its own wall clock, then gets the pool-exhausted refusal. The v1.15 wording ("the next evaluation gets a fresh thread immediately") described a pool that released the slot at abandonment, which let every runaway add one more live thread with no ceiling. The pad-bomb row's "bound that held" reads accordingly. |
| 2026-09-23 | v1.15 | 7a transform engine seam (#7) | §5.3 gains "The script engine seam": the `modules/scripting` library seam (7a) and the evaluation-pool contract the TRANSFORM node (7c) will wire in — every production evaluation on its own bounded, abandoning, thread-replacing pool; the honest-bounds table GENERATED from the breach suite's measured record (2026-09-23, jsonata 0.9.10, 512m JVM), including the measured corrections: lambda recursion is caught by TIME (the library's depth counter skips `isParallelCall` frames), `$join` is refused by the library's own argument cap, and the record's regex bomb is measured resistant on `java.util.regex`. The in-process honesty sentence is the record's own: a heap bound is not enforceable in-process; input and output caps bound a well-formed evaluation; a malicious body can still exhaust the heap. |
|---|---|---|---|
| 2026-09-17 | v1.14 | #143/#130 live-stream delivery | §15 grace row: on a CANCELLED execution the unwind's body wait is bounded by the cancel machinery's re-issue horizon (the window `Statement.cancel()` is still being re-issued, 086 A1) in addition to `cancel-grace-seconds` — a body the cancel cannot stop (e.g. a staging drain) no longer holds the `execution_aborted` frame behind the full abandonment grace. Timeout and ancestor paths keep the full grace; the abandon WARN and the statement abandonment itself are unchanged. Delivery guarantee stated in [REST API §10.4](rest-api.md#104-cancel-execution). |
| 2026-09-17 | v1.13 | 156 query timeout settings (#2) | §5.3's "JDBC query timeout (per node)" row and "Three budgets" table: the statement bound is now node `settings.query_timeout_seconds` > pipeline `settings.query_timeout_seconds` > the datasource's `query_timeout_seconds` > the operator's per-dialect default (`node-query-timeout-seconds-by-dialect.<dialect>`, Configuration §3.2) > the flat application default, resolved by `ExecutorConfig.queryTimeoutSecondsFor`. `pipeline.node.query_timeout`'s detail gains `source` naming the resolved tier. New save-time exception to "documented, not enforced across keys": a node's own `query_timeout_seconds` may not exceed that SAME node's own effective `timeout_seconds` (`pipeline.validation.node_query_timeout_invalid`) — both fully known at save, under one author's control. |
| 2026-09-17 | v1.12 | 149 correction / #125 review R149-4 | §10: a rollback after a failed `commit()` is not evidence — the write-back runner reports `rolled_back` only for failures before the commit attempt; a lost acknowledgement stays unknown. |
| 2026-09-17 | v1.11 | 149 correction / #125 review | §10: `committed` is commit evidence decided by the tracker, independent of the node outcome (kept on failure after a confirmed commit, `false` only on a confirmed undo, absent when unobserved); staging reports a dropped partial table (`partialTableDropped`); the result store enters `fetching` before the lazy `hasNext()`. |
| 2026-09-16 | v1.10 | 149 / #125 measured node operations | §10: **`NodeProgress`** — one measured operation per node attempt (`NodeOperationTracker`, `NodeOperations`), the writers' observers (staging `StageObserver`, write-back, result store, the composition sink), the per-execution 250 ms pump, first-entry samples taken at the entry instant, the periodic cadence `progress-sample-interval-seconds`, the terminal flush before the node event under a per-tracker lock, the seal against abandoned driver bodies, what each interval measures, and the ordering rule. Wire contract in [REST API §6.4.9](rest-api.md#649-node_progress). |
| 2026-09-16 | v1.9 | 146 / #118 H2 staging pool | §6.3 tempdb source, §6.4.1, §9 (lease contract table, Concurrency, new cleanup-versus-abandoned-lease paragraph), §12.1 two rows, §13 and §14 updated from the single `Mutex`-guarded connection to the bounded per-execution pool: one owner per leased connection, never nested, session state per lease, `close()` never waiting on a lease still inside the driver. Links re-pointed at Staging §9's new anchors. |
| 2026-09-09 | v1.8 | T202 node query timeout | §8.2 gains the `pipeline.node.query_timeout` row: `CancellationHandle.whileExecuting` converts a driver error that arrives after the statement's own timeout into `NodeQueryTimeoutException`. |
| 2026-09-07 | v1.7 | 086 cancel race | §8.3.2: the **registration window** named as a defect the executor owns, not a driver caveat — between `withStatement` registering a statement and the runner entering `executeQuery` the driver holds no command, and a `cancel()` landing there is dropped, so the query runs its full length under an already-cancelled coroutine. Two mechanisms close it, both documented: the **cancel latch** (`whileExecuting`, added to `CancellationHandle` in §8.3.1 and wrapping every one of the seven blocking driver calls — it reads the handle's `abortReason` AND the coroutine's liveness, the second being what carries the guard onto a composed child whose own handle a family cancel never touches) and **cancel re-issue** (`cancelStatements()` re-issues `Statement.cancel()` at 25 ms for up to 2 s while a statement stays registered, covering the driver's own parse-and-plan prologue, which no check of ours can see). `node-query-timeout-seconds` is unchanged as the backstop past that window. New MEASURED table: `Statement.cancel()` in flight is honoured by all five bundled dialects (H2, Postgres, MySQL, SQLite, DuckDB) — so the old "some drivers, some statement kinds" caveat describes none of them — and a cancel issued before registration is dropped by all five, so the window is universal rather than an H2 quirk. |
| 2026-09-02 | v1.4 | 051 auth/config sweep | §8.3 gains the descendant sentence (T20): an in-flight child stopped by an ancestor’s cancellation or expired deadline ends ABORTED — carrying the family’s abort reason (a DELETE’s `cancelled` survives onto every descendant’s row; an ancestor timeout also records `cancelled`, since no catalogued reason exists for it) — never FAILED, which would misattribute the stop to the child’s own pipeline. Scope liveness, not exception shape, tells “my deadline” from “an ancestor’s” |
| 2026-08-05 | v1.0 | initial draft | Initial DAG executor spec: ~150-line `Dag<T>`, parallel execution via coroutines, fail-fast, SSE integration, idempotency |
| 2026-08-07 | v1.2 | consistency campaign | Applied [SPEC-REVIEW-2026-08](SPEC-REVIEW-2026-08.md) §2.6 — **D1**: terminal-node auto-detection replaced by caller-node resolution (§4.1, §5.1, §5.2); omitted `output` resolves to `NodeOutput.Caller` at deserialization; zero-caller executions emit no `data_ready`; executor asserts nothing about DAG position. **D5**: `pipeline.staging.h2_creation_failed` → `pipeline.staging.creation_failed`; `idempotency.key_reused_for_different_request`; §8.2 table completed and re-pointed at pipeline-contract §13. **D6**: `StagingFactory.create(executionId, engine)` declared canonical; no `DB_CLOSE_DELAY`; explicit `DROP ALL OBJECTS` + close in `finally`; single connection Mutex-guarded and §12.1's "no concurrent tempdb access" claim corrected. **D7**: new §8.3 Cancellation — per-node `Statement` registry, `Statement.cancel()` before coroutine cancel, three triggers (DELETE / disconnect grace / shutdown), `execution_aborted` terminal event. **D8**: §5.3 limits reference configuration.md keys instead of restating defaults. **D9**: §6.4.2 caller path materializes the ResultSet into the Redis result store inside `connection.use`, enforcing `result.max-size-bytes` (`result.too_large`) and failing with `result.storage_unavailable`; `data_ready` built from the stored result. **[M]**: semaphore permit now acquired after `awaitAll(deps)` (chain-deadlock fix); execution-slot acquisition added; `withTimeout(execution-timeout-seconds)`; `node_completed` success-only and single `NodeFailed` emission; `NodeResult` defined with `callerResultRef` and its projection to `NodeStats` (§7); `PipelineExecutionFailed` constructor aligned with §8.1; `NodeExecutionException` passes `cause` to `Throwable` instead of shadowing it; `Dispatchers.IO` → `ExecutorDispatcher`; `Dag` dead no-op loop removed and `dependencies[id]!!` → `emptySet()` default; `independentBatches()` marked diagnostic/UI-only (§3.3); §4 retitled "Executor-Facing Model" and §8.3 "Cancellation" to fix inbound anchors; "(future)" removed from the observability link. |
| 2026-08-10 | v1.3 | P4 Gate C doc-sync | Aligned the frozen spec with the merged `dag` module (P4 Gate C fix cycle). Additive/corrective only — no anchor renamed, no code changed. **§3.1**: shipped `Dag<T>` precomputes the reverse-edge index and detects cycles with an iterative three-colour DFS; `dependenciesOf` defaults to `emptySet()`; `DagBuilder.build()` runs the cycle check itself. **§5.1**: admission re-ordered — parameter binding stays pre-stream (400-class, no events), `execution_started` is emitted **before** staging creation and registry registration, so `pipeline.staging.creation_failed`/`engine_unavailable` surface as `execution_started` + `pipeline_failed` instead of zero events; step 13 added for catalogued setup failures; step 14 resolves the stored result before the terminal event. **§5.2**: collaborators grouped behind `NodeRunner` with a `pipelineExecutor(...)` factory preserving the spec's construction shape; `cancellationFlags`, `metrics` and `resultUrls` (required, no default) added. **§5.3**: the execution timeout now cancels registered statements, with the residual driver-`queryTimeout` overshoot stated. **§6.1**: `render(ref, context, maxOutputChars)` — the third argument is the per-execution output budget. **§6.4.1**: new `tempdb`→`tempdb` subsection (single `CREATE TABLE … AS` under `withConnection`, non-reentrant mutex, `SELECT COUNT(*)` row count, explicit budget re-check, five §8.2 rows unreachable on that shape). **§6.4.2**: `materialize(executionId, resultSet, sourceDialect, ttlSeconds)`; source-dialect column mapping; the stored result is read back **before** `pipeline_completed` and a vanished result fails with `result.storage_unavailable`. **§6.4.3**: `writeback(rs, output, sourceDialect)`; `REPLACE` truncate under a savepoint; target-missing by SQLState `42S02`/`42S03`/`42P01`; batch counts summed. **§7.1**: `completedAt` added; `rowsOut` for a CTAS node is a post-create `SELECT COUNT(*)`. **§7.2**: an `ABORTED` row may carry `error_code`/`error_message` when the executor stopped a mid-flight node, distinguishable by non-null `started_at`. **§8.1**: `PipelineException` extends the shared `DatapipelinesException` (module-structure §4.3); `PipelineConcurrencyLimitException(scope, limit)`. **§8.2**: `pipeline.staging.table_already_exists` row added; a collaborator's own catalog code always wins (the phase table covers raw driver/unknown exceptions only); runtime identifier refusals report phase codes, never `pipeline.validation.invalid_identifier`. **§8.3.1**: `withStatement` body is `suspend`; `abortReason` and `cancelStatements()` added to `CancellationHandle`; `CancellationFlags` and the `dp:cancel:{execution_id}` key documented. **§9**: the `Staging` interface block replaced by a pointer to [Staging §10](staging.md#10-the-staging-interface) (only `StagingFactory.create` stays canonical here), plus why tempdb reads run through `withConnection` + a registered statement rather than `withQuery`. **§10**: `correlation_id` is a wire guarantee met by the projecting layer; wire-projection note for `web`. **§15.3**: metric table aligned to [Observability §4.1](observability.md#41-metric-naming) as the tag authority (`nodes.rows_out` has no `source` tag; `staging.rows` covers both staging paths; `result.bytes_written`/`result.writes{outcome}` added). Throughout: `DROP ALL OBJECTS` corrected to the catalog-driven staged-table drop the shipped `close()` performs. |
| 2026-08-05 | v1.1 | propagation | Aligned with v1.1 Pipeline Contract. `NodeType.SQL` → `NodeType.{DQL, DML, DDL}`. `NodeSource.Staging` → `NodeSource.Tempdb`. Replaced `outputTable: String?` with sealed `NodeOutput` (Tempdb/Caller/Datasource). `executeNode` now dispatches on `type` then `output.target`. Added DML/DDL execution paths. Added write-back execution path (WritebackRunner) for `output.target: "datasource"`. Terminal auto-detected via `detectTerminal(dag)` instead of read from `pipeline.terminalNodeId`. Renamed §9 from "H2 Lifecycle" to "Tempdb Lifecycle" (engine-agnostic). |
| 2026-08-17 | v1.4 | pipeline composition substrate | New §6.6, executor-only (no wire or catalog change): `direct` result delivery — a child execution carries a `DirectResultSink` on its `ExecuteRequest` and its caller ResultSet streams to the parent executor, bypassing §6.4.2's store; `ResultStore.materializeRows` stores an already-decoded schema + rows under the §6.4.2 contract so a parent PIPELINE node can re-publish a child's result to its own caller; only ROOT executions take a concurrency slot (a child request carries `rootExecutionId` and skips §5.1 step 2); family cancellation — a child reads its root's `dp:cancel:` flag as well as its own. |
| 2026-08-17 | v1.5 | pipeline composition wiring | The §6.6 runtime lands: `NodeExecutionContext` carries the principal, the family root and the depth counter; the `pipelineExecutor(...)` factory takes the `SubPipelineRunner` port (implemented by `web`'s `SubPipelineExecutionRunner` — child invocation, per-target `directSink` adapters, runtime depth backstop, child-failure mapping); `Staging.stageRows` / `WritebackRunner.writebackRows` are the already-decoded write paths the adapters reuse; `NodeResult`/`NodeStats` gain `child_execution_id` (§7.1/§7.2 sketches updated). Doc fixes: §1's dispatch enumeration and §4's `NodeType` sketch gained `PIPELINE`. |
| 2026-08-27 | v1.6 | workspaces readonly slice | §8.2: new row `pipeline.node.datasource_readonly` (500) and the flip-window paragraph — the executor's per-node readonly backstop (workspaces design 2026-08-16 §6 layer 2a, D10) re-reads the LIVE registry entry past the datasources §6.3 cache, covers all three write shapes (DML/DDL source in the node runner pre-lease; `output.target: "datasource"` in the write-back shell both row sources share) and composed children (same runner, own execution). No classification change to any existing row. |
| 2026-09-07 | v1.7 | 087 connector seams | §6.4.3: **write-back identifiers are quoted in the TARGET dialect's vocabulary**, routed through `DialectAdapter.quoteIdentifier` ([Datasources §4.2](datasources.md#42-dialect-adapter-interface)) — backticks for MySQL, brackets for MSSQL, the doubled `"` everywhere else. They were `"…"` unconditionally, which a MySQL server without `ANSI_QUOTES` reads as string literals: `INSERT INTO "orders" ("order") VALUES (?)` is a syntax error there, and the failure is invisible until a table or column is named like a reserved word — the case quoting exists for. §6.4.1's tempdb CTAS is unchanged: its target is the staging engine, whose vocabulary IS the doubled `"`. No wire, catalog or classification change. |
| 2026-09-26 | v1.18 (no bump) | #194 lane A | §3: `Dag<T>` now lives in `modules/graph` (same package, `co.datapipelines.dag`), moved byte-identical so the parameter engine can use it without depending on the executor. No behaviour, API or import changed. |
| 2026-09-28 | v1.19 (no bump) | lane 283 (#289) | §5.3's honest-bounds note: the breach suite runs in its own task, `:modules:scripting:breachSuite` (its own source set and 512m JVM, under `check`); the report's path and the table are unchanged. No behaviour changed. |
| 2026-09-28 | v1.20 | lane 298 (#272) | §5.3: the honest-bounds table gains the two hook-rebind rows (REFUSED at compile, and through the `$eval` shadow; both measured UNBOUNDED before the fix) and the owner's ruling — the pool is the sandbox bound, the between-steps hooks a runaway guard. The engine refuses a body that binds a `__` name and rethrows the refusal that escaped (the cause chain, then one still pending under a library replacement). |
| 2026-09-29 | v1.21 | lane 266 (#266), with its correction round 266b — the brief named v1.20, which lane 298 had taken | New **§10.1 How an emitted event becomes durable**: `emit` still awaits its durable writes (the #266 ruling); the event row and the replay-log entry go through two `BatchingWriter`s (`modules/persistence`, partitioned by execution id — per-execution FIFO, group commit, no linger at idle), the RUNNING insert and the terminal UPDATE stay direct single statements; `appendAll`'s one-transaction batch with the `ON CONFLICT (execution_id, event_id)` retry dedup and the content check that still refuses a lost count; poison isolation; the bound (at most `2 × record-max-wait-ms` per store, then `indeterminate`) and its honest limit (the two direct row writes have none); cancellation, shutdown and crash semantics. 266b: the replay-log row says what the code does — one Lua script (`EVALSHA`) on the shared connection, `RPUSH`es of at most 1,000 values, one `PEXPIRE` (it said "pipelined `MULTI`/`EXEC`", which the lane measured and replaced); the replay serves ids in event-id order; a failure's WARN names class and SQLState, never the store's message. |
