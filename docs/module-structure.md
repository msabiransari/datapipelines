# Module Structure Specification

**Status:** v1.37 (frozen contract — additive-only changes after this point)
**Owner:** datapipelines.co core
**Depends on:** (all other specs — this spec operationalizes them into code structure)
**Last updated:** 2026-12-12

---

## 1. Purpose

This spec defines how the datapipelines.co codebase is organized into **Gradle subprojects (modules)**, the **dependency direction** between them, the **version catalog** for pinned dependencies, and the **build / test conventions** that apply to every module.

A multi-module structure (vs. a single monolithic codebase) gives us:
- Clear **ownership boundaries** — each spec maps to one module.
- Independent **testability** — modules are unit-tested in isolation.
- Future **artifact extraction** — `typesystem` could be published as a client library; `mcp-server` could be embedded in another product.
- Build **incrementality** — change in `templates` doesn't rebuild `dag`.

---

## 2. Design Principles

1. **One module per spec.** Each major spec becomes a Gradle module. The spec is the contract; the module is the implementation.
2. **Layered dependencies, no cycles.** Foundational modules (typesystem) depend on nothing internal. Higher-level modules depend on lower. The dependency graph is a DAG, like pipelines.
3. **Kotlin-first.** Kotlin DSL for Gradle (`build.gradle.kts`). Kotlin code for implementations. Java interop where libraries require it.
4. **Version catalog.** All third-party dependency versions pinned in `gradle/libs.versions.toml`. No version literals in module build files.
5. **Convention over configuration.** Common build settings (Kotlin version, JVM target, test framework, linting) defined once in the root `build.gradle.kts`, applied via `common-conventions` plugin.
6. **Test parallelism.** Each module's tests run independently. Root `test` aggregates results. Integration tests in a separate module to keep unit-test runs fast.

---

## 3. Module List

```
datapipelines/
├── settings.gradle.kts
├── build.gradle.kts                     # root build, applies conventions
├── gradle/
│   └── libs.versions.toml               # version catalog
├── buildSrc/
│   └── src/main/kotlin/
│       ├── CommonConventionsPlugin.kt
│       └── KotlinConventionsPlugin.kt
├── modules/
│   ├── typesystem/                      # [Type System spec]
│   ├── graph/                           # the generic Dag<T> primitive, layer 0 (§5.17)
│   ├── dependency-contract/             # the neutral business-object dependency contract, layer 0, #868 (§5.22)
│   ├── promotion-test-family/           # synthetic rank-7 promotion family fixture — TEST-ONLY, layer 1, #1290 (§5.27)
│   ├── authorization/                   # versioned authorization contracts, layer 0, #1284 (§5.26)
│   ├── persistence/                     # the generic batching writer — ordered group commit, layer 0 (§5.19)
│   ├── log-capture/                     # the shared test log capture — TEST-ONLY, layer 0, #756 (§5.23)
│   ├── js-rendered/                     # the chart engine — the product's own JavaScript, layer 0, #985 (§5.24)
│   ├── calculators/                     # [Calculators catalog] — pure kinds, layer 0 (§5.14)
│   ├── scripting/                       # Script engine seam, layer 0 (§5.15)
│   ├── locale/                          # the shipped message packs of the presentation locale, layer 1, #1247 (§5.25)
│   ├── styles/                          # the DP Pages stylesheets and theme tokens, layer 0, #1347 (§5.28)
│   ├── components/                      # the DP Pages packaged component catalog and renderer, layer 2, #1347 (§5.29)
│   ├── pipeline-contract/               # [Pipeline Contract spec]
│   ├── pages/                           # DP Pages: designs, compiler, shared ports, route reservations, layer 3, #1347 (§5.30)
│   ├── pages-store/                     # Pages operator process and protected profile (#1349)
│   ├── templates/                       # [Templates spec]
│   ├── datasources/                     # [Datasources spec]
│   ├── staging/                         # [Staging spec]
│   ├── dag/                             # [DAG Executor spec]
│   ├── parameters/                      # the parameter engine — parameter sets, #194 (§5.18)
│   ├── visualization/                   # visualizations and dashboards — the two documents and their lifecycle, #10 (§5.20)
│   ├── lake/                            # the managed lake — Iceberg catalog on DP's Postgres, leases, fence, #785 (§5.21)
│   ├── auth/                            # [Auth spec]
│   ├── scheduler/                       # [Scheduler reference] — durable occurrences, #9 (§5.16)
│   ├── application/                     # cross-aggregate use cases (§5.13)
│   ├── mcp-server/                      # [MCP Server spec]
│   ├── web/                             # REST API, SSE, Thymeleaf UI
│   └── app/                             # Spring Boot entry point, assembles everything
├── tests/
│   ├── integration-tests/           # cross-module integration tests
│   └── browser-tests/               # Playwright browser suite — runs in `build`/`check` like every module's `test` (`./gradlew browserTest` runs it alone)
└── docs/                                # these specs
```

### 3.1 Module responsibility matrix

| Module | Spec | Responsibility | Owns persistence for |
|---|---|---|---|
| `typesystem` | [type-system.md](type-system.md) | The 11 canonical types, per-dialect mappers, H2 mapping, schema envelope. Foundation. | — (no persistence) |
| `graph` | [dag-executor.md §3](dag-executor.md#3-dag-data-structure) (this spec, §5.17) | The generic DAG primitive — `Dag<T>`, `DagBuilder<T>` (topological order, cycle detection, reverse index). Stdlib only, no internal dependencies: moved out of `dag` (#194) so a module below the executor can build a graph without inheriting the executor's dependency set. Package `co.datapipelines.dag`, kept on purpose. | — (no persistence) |
| `dependency-contract` | (this spec, §5.22; the dependency-graph design record) | The neutral business-object dependency contract (#868 G1): immutable graph types (`ObjectRequest`, `Node`, `Edge`, `GraphSnapshot`), the closed §11.1 vocabularies, the provider contract and its conformance harness, the DI-assembled `FamilyRegistry`, the bounded `DependencyWalker` and its internal fingerprint, `GraphLimits` and `Deadline`; the §11.1 wire schema and payload goldens as main resources. Kotlin/JDK only, no internal dependencies. | — (no persistence; providers read through their families' repositories in `application/dependencies`) |
| `promotion-test-family` | (this spec, §5.27) | TEST-ONLY (#1290 P01a): synthetic rank-7 composite-key promotion extension fixture proving a new `PromotableFamily` plugs into the registry, planner, adapter and PostgreSQL test harness without editing shared promotion core. Consumed by `testImplementation` alone; `verifyModuleDependencies` refuses any non-test edge and integration tests assert exclusion from `bootJar`. Depends only on `dependency-contract`. | — (test harness provisions scratch schema outside product Flyway) |
| `authorization` | (this spec, §5.26) | Versioned authorization contracts, fixture validation, frozen System surface inventory (#1284), and pure Business metadata ports, values, and deterministic fixtures (#1292). Kotlin/JDK only, no internal dependencies. | — (no persistence) |
| `persistence` | [DAG Executor §10](dag-executor.md#10-sse-event-integration), [Auth §10](auth.md) (this spec, §5.19) | The generic batching writer (#266) — `BatchingWriter<T>`: an ordered, bounded, partitioned group commit in front of ONE store, with a bounded wait that falls back to the caller's own write, a singles retry that isolates a poison row, and a bounded shutdown drain. Knows no store: each supplies a `BatchSink`. Stdlib, coroutines and slf4j only. | — (writes whatever its sinks write; owns no table) |
| `log-capture` | (this spec, §5.23) | TEST-ONLY (#756): the one shared Logback snapshot capture — `SnapshotListAppender` (appends and snapshot reads under the list's own monitor, #362/#391), `capturingLogEvents(logger, …)` and the root-logger `capturingLogs(…)`. Consumed by `testImplementation` alone; `verifyModuleDependencies` refuses any other edge into it. Logback only, no internal dependencies. | — (no persistence) |
| `js-rendered` | the js-rendered charts design record (this spec, §5.24) | The chart engine (#985, F1): the product's own JavaScript that turns a chart document plus its rows into primitives (`rect`, `line`, `path`, `circle`, `text`, `group`), never markup — classic script files on one namespace, `JsRendered`, in the fixed order of `LOAD-ORDER.txt`, run unchanged in a browser page and in the server's GraalJS sandbox; one template per chart type (`types/bar.js`). `JsRenderedEngineFiles` lists and concatenates the files for a JVM caller. No internal and no external dependency, no bundler, no npm. | — (no persistence) |
| `scripting` | (this spec, §5.15) | The script engine seam: `ScriptEngine` (JSONata in-process; JavaScript in a GraalJS isolate, #8), one registry wired in web and injected into the validator, test runner and node support, the evaluation pool, the type gate, canonical JSON. Pure library — evaluates untrusted script bodies with no I/O surface. | — (no persistence) |
| `locale` | (this spec, §5.25; the DP Locale design record) | The shipped message packs of the deployment's presentation locale (#1247): English (US) and Arabic (UAE) as JSON resources, their manifest, the one validator the build and the running product share, text direction, whole-message substitution and integral plurals; and the typed display of values, money, dates and times (#1248). Plain text only: no HTML, no Spring, no request. | — |
| `styles` | the DP Pages records (this spec, §5.28) | The DP Pages stylesheets (#1347): the status sheet and one sheet per theme preset and accent, generated from typed theme tokens, each with its SHA-256 and CSP hash source. No internal and no external dependency. | — (no persistence) |
| `components` | the DP Pages records (this spec, §5.29) | The DP Pages component catalog (#1347): the closed set of FreeMarker component, layout and part templates on its own classpath-only engine, passive-HTML and PNG checks on jsoup and the JDK, the bounded UTF-8 writer, and the document, fragment and status renderer that takes its locale and direction from an isolated `SitePresentation`. | — (no persistence) |
| `pages` | the DP Pages records (this spec, §5.30) | DP Pages domain (#1347): page and shape designs, the one compiler behind validate, save, receive and release, the source-reader and authority ports with their stock refusing implementations, the production route reservations and their matcher, the live and saved-sample renderers and the Pages error codes. Spring-free. | — (no persistence in P1) |
| `pages-store` | Pages deployment custody | Standalone operator. Only the SQL settlement package crosses from Application. |
| `pipeline-contract` | [pipeline-contract.md](pipeline-contract.md) | Pipeline JSON model, validation, ExecutionContext type. | `PipelineRepository` → `pipelines`, `pipeline_versions` |
| `templates` | [templates.md](templates.md) | Freemarker integration, library macros, template registry, versioning. | `TemplateRepository` → `templates`, `template_versions` |
| `datasources` | [datasources.md](datasources.md) | Connection registry, HikariCP pools, dialect adapters, credential encryption. | `DatasourceRepository` → `datasources` |
| `staging` | [staging.md](staging.md) | H2 lifecycle, staging interface, type-aware batch inserts. | — (tempdb is per-execution, never persisted) |
| `dag` | [dag-executor.md](dag-executor.md) | DAG data structure, executor (coroutines), node runner, SSE event emitter interface, Redis-backed result store. | `ExecutionRepository` → `pipeline_executions`; `ExecutionEventRepository` → `execution_events`; Redis keys for results / idempotency / cancel flags |
| `auth` | [auth.md](auth.md) | Users, workspaces + membership (resolution, provisioning, CRUD/member rules — 019's recorded placement: the workspace is an identity concept, membership-checked on every authenticated request exactly like `users`), API keys, JWT sessions, scopes, audit log, and optional Business metadata JDBC repositories and setup service (`BusinessMetadataConfiguration`, #1292). | `UserRepository` → `users`; `WorkspaceRepository` → `workspaces`, `workspace_members` (metadata-db §4.11/§4.12); `ApiKeyRepository` → `api_keys`; `AuditLogger` → `audit_log`; `Business*Repository` → optional `business_auth.*` (metadata-db §4B) |
| `scheduler` | [scheduler.md](scheduler.md) | The pipeline-agnostic scheduler (#9): schedules, their occurrence function, the one dispatcher over db-scheduler, runs and their append-only trail, the generic executor port, capacity admission and reconciliation. Knows no pipeline semantics — the executor adapter lives in `web` (§5.16). | `ScheduleRepository` → `schedules`; `ScheduleRunRepository` → `schedule_runs`, `schedule_run_events`; db-scheduler owns `scheduled_tasks` (created by `app`'s V38) |
| `parameters` | [parameter-engine design record](superpowers/specs/2026-09-21-parameter-engine-design.md) (this spec, §5.18) | The parameter engine (#194): the parameter-set definition model and its strict binding, the save-time validator (the record's §4), the expression AST, the set's dependency graph (over `graph`'s `Dag<T>`), the versioned lifecycle, the `parameter.*` codes and `datapipelines.parameters.*`. A single-aggregate module: the selector runtime arrives in lane C, the surfaces and the templates reverse arrow in lane D (`application`). | `ParameterSetRepository` → `parameter_sets`, `parameter_set_versions` (created by `app`'s V39) |
| `visualization` | [dashboards.md](dashboards.md), the [dashboard implementation spec](superpowers/specs/2026-09-28-dashboard-implementation-spec.md) (this spec, §5.20) | Visualizations and dashboards (#10): the two documents and their strict binding, the save-time validators, the name grammars, the versioned lifecycle (draft/release with the two cascades, discard, restore, purge, switch, import), the transfer service (export/import envelopes), the `visualization.*`/`dashboard.*` codes and `datapipelines.visualization.*`. A two-aggregate module whose cross-aggregate facts — a pinned pipeline release, a pinned set's parameters, a script's contract, the release evidence — arrive through ports it declares. | `VisualizationRepository` → `visualizations`, `visualization_versions`; `DashboardRepository` → `dashboards`, `dashboard_versions` (created by `app`'s V42, with the two test-evidence tables L4 writes) |
| `lake` | the dp-lake design record, [configuration.md §3.36](configuration.md#336-managed-lake-dp-lake-785) (this spec, §5.21) | The managed lake (#785, dp-lake P2 onward): Iceberg's `JdbcCatalog` on DP's own metadata Postgres behind a per-lease fenced connection pool, the §8a lease protocol, deferred file deletes, the S3 client and the after-Flyway boot check. Off unless `datapipelines.lake.enabled=true`. | `LakeLeases` → `lake_leases`; Iceberg's `JdbcCatalog` (through `LakeCatalogs`) → `iceberg_tables`, `iceberg_namespace_properties`; the V53 triggers → `lake_table_revisions`; reads `lake_control` |
| `application` | (this spec, §5.13) | **Cross-aggregate use cases** — the ones that need more than one domain module and so belong to none of them. Sits below `web` and `mcp-server` so both surfaces share one implementation (ARCH-AUDIT-2026-08 S4, ruling R6). | — (delegates to the owning modules' repositories) |
| `mcp-server` | [mcp-server.md](mcp-server.md) | MCP transport (Streamable HTTP), tool/resource/prompt definitions. Thin adapter over the same services the REST layer uses. | — (delegates to the owning modules' repositories) |
| `web` | [rest-api.md](rest-api.md) | Spring Boot REST controllers, SSE endpoints, Thymeleaf UI, error handling, CORS. | — (delegates); Redis keys for the post-completion SSE event log and per-user rate-limit counters |
| `app` | (this spec) | Spring Boot `main()`, assembles all modules, configuration, runnable JAR, **Flyway dependency + migration scripts**. | Owns schema *creation* (Flyway), not data access |
| `tests/integration-tests` | (this spec) | Cross-module integration tests (Testcontainers for real databases). | — |
| `tests/browser-tests` | (this spec §5.12) | Mechanical browser E2E of the UI golden paths (Playwright for Java, chromium-only). Runs in `build`/`check` like every module's `test`; `./gradlew browserTest` invokes it ALONE. Only `siteShots` (a demo deployment needed) is outside `build`/`check`. | — |

The P4 storage boundary lives in `modules/pages-store`. Under exclusive deployment control, P4 uses
`BindingCustody.reserve` with the exact authoritative pin, independently verified physical tuple and
protected target name. The serving repository calls `RegistryReader.verified` with its peer pin
before looking up the full tuple. Detach retains the selection. Only custody reads the operator profile.

For base capture, `BackupExclusion.withReady` owns the participant fence through establishment of
recoverable points. Bind `ArchiveMembership` to the complete enrollment and witness head. P4 implements
`ParticipantArchive` for physical capture, predecessor verification, extension and held recovery
evidence. `HeldArchive.inspect` checks the workspace, installation, exact participant set, generation,
pin and scope before a verification result can leave the operator process. P4 verifies the signed material.
The evidence ID confers no release authority. The default runtime refuses unbound physical work.


#### Persistence ownership rule (normative)

1. **Repositories live in their owning domain module**, never in a shared `persistence` module and never in `web`. Each owning module takes `org.springframework:spring-jdbc` (via `spring-boot-starter-jdbc`) and uses `NamedParameterJdbcTemplate` per §8.1.
2. **The schema is owned by one module: `app`.** The Flyway dependency (`flyway-core` + `flyway-database-postgresql`) and every migration script under `src/main/resources/db/migration/` live in `app` only. Domain modules read and write tables; they never create or alter them. Since #1236 they could not if they tried: the application's login owns nothing, and only the migration login, which `app`'s Flyway alone uses, may alter the schema ([Metadata DB §7.9](metadata-db.md#79-the-privilege-split-v70-1236)). DDL authority is [Metadata DB §4](metadata-db.md#4-table-definitions); the migration file layout is [Metadata DB §7.1](metadata-db.md#71-file-structure).
3. **Redis is a dependency of exactly two modules**: `dag` (result store, idempotency keys, cancellation flags) and `web` (post-completion SSE event log, per-user rate-limit counters, and — since 050 — the datasource pool-invalidation pub/sub channel, the one Redis *message* beside all the Redis *state*). Both take `spring-boot-starter-data-redis` (Lettuce client, the starter's default). No other module talks to Redis.
4. **The `DataSource` bean for the metadata DB is a single app-level bean** (Spring Boot autoconfiguration from the `spring.datasource.*` keys defined in [configuration.md §3](configuration.md)). Modules inject `NamedParameterJdbcTemplate`, never construct their own pool. This is distinct from the *user* datasource pools owned by `ConnectionPoolManager` in the `datasources` module.

---

## 4. Dependency Direction

### 4.1 Layered dependency graph

This diagram is a **rendering of the normative table in §4.2** — it carries no information the table does not. When the two disagree, §4.2 wins and the diagram is the bug. `verifyModuleDependencies` checks that every module the table names appears below; edge fidelity (the `←` lists) is a human read against the table, because ASCII arrows cannot be parsed honestly.

```
layer 0 — no internal deps
┌──────────────┐ ┌─────────┐ ┌───────────────┐ ┌─────────────────────┐
│  typesystem  │ │  graph  │ │  persistence  │ │ dependency-contract │
└──────────────┘ └─────────┘ └───────────────┘ └─────────────────────┘
┌───────────────┐
│ authorization │  ← application (pure write admission/settlement values and ports, #1285),
└───────────────┘    tests/integration-tests (contracts and System inventory)
┌───────────────┐
│  log-capture  │  TEST-ONLY ← testImplementation of persistence, datasources, auth, dag, parameters,
└───────────────┘               lake, application, web, app, tests/integration-tests — never a runtime edge (§5.23)
┌──────────┐
│  styles  │  the DP Pages stylesheets ← components (no edge), pages (the theme sheets, §5.28)
└──────────┘
┌───────────────┐
│  js-rendered  │  the chart engine (JavaScript resources) ← application (the ChartEngine port's
└───────────────┘                                            implementation and the chart guards, §5.24),
                                                             web (the page loads the engine's files)

layer 1 — typesystem (auth also persistence)
┌──────────────┐ ┌─────────────┐ ┌──────────────┐ ┌───────────┐ ┌────────┐
│ calculators  │ │  scripting  │ │ datasources  │ │  staging  │ │  auth  │  ← typesystem
└──────────────┘ └─────────────┘ └──────────────┘ └───────────┘ └────────┘  auth ← typesystem, pipeline-contract (the SearchNeedle rule only), persistence
┌──────────────┐
│    locale    │  ← typesystem (the presentation message packs, §5.25)
└──────────────┘
┌───────────────────────┐
│ promotion-test-family │  TEST-ONLY ← dependency-contract; testImplementation of web,
└───────────────────────┘               tests/integration-tests, tests/browser-tests — never a runtime edge (§5.27)

layer 2
┌───────────────────┐
│ pipeline-contract │  ← typesystem, calculators
└───────────────────┘
┌──────────────┐
│  components  │  ← typesystem, locale (the DP Pages catalog and renderer, §5.29)
└──────────────┘

layer 3
┌──────────────┐ ┌─────────────┐
│  templates   │ │  scheduler  │  templates ← typesystem, pipeline-contract, scripting
└──────────────┘ └─────────────┘  scheduler ← typesystem, pipeline-contract (the name grammar only)
┌──────────┐
│  pages   │  ← components, styles, typesystem, locale, dependency-contract, pipeline-contract (§5.30)
└──────────┘

layer 4
┌──────────────┐ ┌──────────────┐ ┌────────┐
│     dag      │ │  parameters  │ │  lake  │  dag ← typesystem, calculators, pipeline-contract, templates,
│  (executor)  │ │              │ │        │        datasources, staging, scripting, graph, persistence
└──────────────┘ └──────────────┘ └────────┘  parameters ← typesystem, graph, pipeline-contract, templates, datasources
                                              lake ← typesystem, persistence, pipeline-contract, auth, scheduler
                                                     (allowed ahead: datasources, staging)

layer 5
┌─────────────────┐
│  visualization  │  ← typesystem, pipeline-contract, templates, parameters
└─────────────────┘

layer 6
┌──────────────┐
│ application  │  ← typesystem, scripting, pipeline-contract, templates,
│ (use cases)  │    datasources, dag, auth, parameters, visualization,
│              │    dependency-contract, scheduler, js-rendered, authorization, pages
└──────────────┘

layer 7
┌──────────────┐
│  mcp-server  │  ← typesystem, calculators, pipeline-contract, templates,
│              │    datasources, dag, auth, application, parameters, visualization
└──────────────┘

layer 8
┌──────────────┐
│     web      │  ← typesystem, calculators, scripting, pipeline-contract, templates,
│              │    datasources, staging, dag, auth, application, mcp-server, scheduler,
│              │    parameters, persistence, visualization, lake, dependency-contract,
│              │    js-rendered, pages, log-capture (test), promotion-test-family (test)
└──────────────┘

layer 9
┌──────────────┐
│     app      │  ← web, datasources, typesystem, components (archive digest only), pages (archive digest only)
└──────────────┘

layer 9 — deployment operator, outside the server
┌──────────────┐
│ pages-store  │  ← pages, application (write-settlement resources only; test-only: classes)
└──────────────┘

layer 10 — the test suites
┌─────────────────────────┐ ┌─────────────────────┐
│ tests/integration-tests │ │ tests/browser-tests │  ← app, web (integration-tests: + auth, pipeline-contract,
│                         │ │                     │         dependency-contract, log-capture, authorization,
│                         │ │                     │         application, promotion-test-family, pages, locale,
│                         │ │                     │         pages-store [distribution input only];
│                         │ │                     │         browser-tests: + js-rendered, promotion-test-family)
└─────────────────────────┘ └─────────────────────┘
```

### 4.2 The dependency rule (machine-checkable)

There is **one** layering rule, and it is a table lookup, not a judgment call:

> **A module's `dependencies { implementation(project(...)) }` block MUST list a subset of its row below, and every module it uses at compile time MUST be listed explicitly (no reliance on transitive `api` leakage).**

| Module | Allowed internal dependencies (exhaustive) |
|---|---|
| `typesystem` | *(none)* |
| `graph` | *(none)* |
| `dependency-contract` | *(none)* |
| `promotion-test-family` | `dependency-contract` |
| `authorization` | *(none)* |
| `log-capture` | *(none)* |
| `js-rendered` | *(none)* |
| `persistence` | `log-capture` |
| `calculators` | `typesystem` |
| `scripting` | `typesystem` |
| `locale` | `typesystem` |
| `styles` | *(none)* |
| `components` | `typesystem`, `locale` |
| `pages` | `components`, `styles`, `typesystem`, `locale`, `dependency-contract`, `pipeline-contract` |
| `pipeline-contract` | `typesystem`, `calculators` |
| `templates` | `typesystem`, `pipeline-contract`, `scripting` |
| `datasources` | `typesystem`, `persistence`, `log-capture` |
| `staging` | `typesystem` |
| `auth` | `typesystem`, `pipeline-contract`, `persistence`, `log-capture` |
| `scheduler` | `typesystem`, `pipeline-contract` |
| `dag` | `typesystem`, `calculators`, `pipeline-contract`, `templates`, `datasources`, `staging`, `scripting`, `graph`, `persistence`, `log-capture` |
| `parameters` | `typesystem`, `graph`, `pipeline-contract`, `templates`, `datasources`, `log-capture` |
| `visualization` | `typesystem`, `pipeline-contract`, `templates`, `parameters` |
| `lake` | `typesystem`, `persistence`, `datasources`, `staging`, `pipeline-contract`, `scheduler`, `auth`, `log-capture` |
| `application` | `pages`, `typesystem`, `scripting`, `pipeline-contract`, `templates`, `datasources`, `dag`, `auth`, `parameters`, `visualization`, `dependency-contract`, `scheduler`, `js-rendered`, `authorization`, `log-capture` (test) |
| `mcp-server` | `typesystem`, `calculators`, `pipeline-contract`, `templates`, `datasources`, `dag`, `auth`, `application`, `parameters`, `visualization` |
| `web` | `typesystem`, `calculators`, `scripting`, `pipeline-contract`, `templates`, `datasources`, `staging`, `dag`, `auth`, `application`, `mcp-server`, `scheduler`, `parameters`, `persistence`, `visualization`, `lake`, `dependency-contract`, `js-rendered`, `pages`, `log-capture`, `promotion-test-family` |
| `app` | `web`, `datasources`, `typesystem`, `components`, `pages`, `log-capture` |
| `pages-store` | `pages`, `application` |
| `tests/integration-tests` | `app`, `web`, `auth`, `pipeline-contract`, `dependency-contract`, `log-capture`, `authorization`, `application`, `promotion-test-family`, `pages`, `locale`, `pages-store` |
| `tests/browser-tests` | `app`, `web`, `js-rendered`, `promotion-test-family` |

Notes on the shape (explanatory, not additional rules):

- The table is acyclic by construction, so "no cycles" needs no separate rule — Gradle enforces it anyway.
- `calculators`' row is the shortest one in the table on purpose (072, calculators design §0.4/C12). A calculator kind is a **pure function of its inputs**; a row that admitted `datasources` or `dag` would make that a hope rather than a fact, and the executor's freedom to evaluate a kind anywhere, in any order, rests on it. Adding an entry to that row is the edit a reviewer must refuse.
- `scheduler` lists `pipeline-contract` for exactly ONE thing, the published `PipelineNameGrammar` (a schedule is named like a pipeline — scheduler design revision §6, A2); its `SchedulerBoundaryTest` fails on any other `co.datapipelines.pipeline` import, so the edge cannot quietly become pipeline knowledge. It lists no `dag`, `auth` or `application`: the executor adapter, the capacity lease and the system principal live on `web`'s side of its port.
- `auth` (#504b) lists `pipeline-contract` for exactly ONE thing, the shared search-needle rule — `SearchNeedle` and its typed refusal, the same rule every search-owning service applies at its door; its `AuthBoundaryTest` fails on any other `co.datapipelines.pipeline` import, so the edge cannot quietly become pipeline knowledge.
- `parameters` (#194) declares all five of its edges — `typesystem` (the shared value validator, `LogicalType`), `graph` (`Dag<T>`), `pipeline-contract` (`TemplateRef`, the name grammars, the `TemplateDryRenderer` / `DatasourceRegistry` / `TemplateVersionStatuses` / `TemplateReleaser` ports it validates and releases through, `ReadLens`, `AuthoringGuard`), and since lane C `templates` (the selector runtime renders a pinned template through `WorkspaceTemplateEngines`) and `datasources` (it runs through the registry's pools, `ReadOnlyStatementLease` and `ResultRowReader`). Since lane D the `parameters` edges of `application`, `mcp-server` and `web` are DECLARED (the record's §2.4): the surfaces compile against the engine, the reverse-arrow composition in `application`, the six tools in `mcp-server`, the routes and the wiring in `web`.
- `dependency-contract` (#868) has no internal dependencies, like `graph` and `log-capture`: the dependency-graph record's neutral core (§3.1) must give datasource, API and schedule identities a home that is not pipeline-specific, and it must stay below every family so each family's adapter can sit on it. `application` declares it (the release adapters and the REPEATABLE READ planning walk in `application/dependencies`) and `web` declares it (the release wiring). `application` also lists `scheduler`, allowed ahead for the schedule family's provider (G2/#786) and undeclared until something compiles against it; the edge is acyclic because `scheduler` depends only on `typesystem` and `pipeline-contract` (record §3.1 [R31; F7]).
- `persistence` (#266) has no internal dependencies in its main sources; its tests depend on `log-capture` (#756). Like `graph`, it is a primitive every store-owning module can sit on. `auth` lists it for the audit log's writer and `web` for the execution-event record's and the replay log's; `dag` uses the failure-shape and scheduled-job primitives, without the batching queue: its repository offers the batch statement (`ExecutionEventRepository.appendAll`), while the queue in front of it is `web`'s wiring.
- `visualization` (#10) sits above `parameters` and below `application`: it declares `typesystem`, `pipeline-contract` (the name grammar, `ReadLens`, `AuthoringGuard`, the template ports it validates and releases through) and `parameters` (the production `ParameterSetFacts` reads a pinned set release through `ParameterSetRepository`). `templates` is allowed and NOT declared — every template fact reaches it through `pipeline-contract`'s ports. The pipeline facts a dashboard needs (released? read-only? the caller output columns) arrive through its `PipelineReleaseFacts` port, which `application` implements over `ReadOnlyPipelineRule` (L1b), so no `dag` edge exists. Since L1b the `visualization` edges of `application` (`PipelineReleaseFactsReader`, that port's implementation), `mcp-server` (the eleven `visualizations_*` / `dashboards_*` tools) and `web` (the two controllers and `VisualizationConfiguration`, the module's only Spring wiring) are DECLARED.
- `lake` (#785) is the dp-lake design record's module (§3a, call 12) with the record's full edge set: `typesystem`, `persistence` (`FailureShape`, the SQLState walk a catalog failure is classified by) and `pipeline-contract` (`PipelineErrorCodes.Lake`) are declared by P2, `auth` by P3 (#798: the definitions write their audit rows through `AuditEventSink`) and `scheduler` by P6 (#957: the maintenance worker is a `KeyedSystemJob`; the scheduler's db-scheduler dependency is `implementation`, so no lake source can compile against a db-scheduler type); `datasources` and `staging` are allowed ahead for the later phases and stay undeclared until something compiles against them. `web` lists `lake` for the after-Flyway boot check (`LakeCatalogStartupCheck`).
- `dag` does **not** list `auth`: the executor is handed an already-authenticated principal by its caller. `mcp-server` **does** list `auth` (it authenticates its own transport, [MCP Server §3.2](mcp-server.md)) and `dag` (the `pipelines_execute` / `executions_*` tools drive the executor directly rather than looping back through HTTP).
- `web` lists everything it touches **explicitly**. It could reach most of these transitively through `mcp-server`; declaring them is what makes the table checkable.
- `application` is where a use case goes when it needs MORE THAN ONE aggregate. The rule, in one sentence: **cross-aggregate use cases live in `application`; single-aggregate ones live with the aggregate that owns them.** `PipelineService` is therefore in `pipeline-contract`, and `ExecutionLauncher` — which needs the pipeline aggregate AND `dag`'s reservation store — is in `application`. Nothing in `application` may import a `web` or `mcp` type; `ArchitectureGuardTest` fails the build on one.
- `app` lists `web` for its main sources and `log-capture` for its tests. It contains `main()`, configuration (including the single `metadataTransactionManager`, §8.5), logback config, and the Flyway migrations (§3.1) — no domain code. Since #1135 it also lists `datasources` for exactly one thing: the logback configuration's `IdentityStatementLogFilter` reads `IdentityStatementScope`, the thread mark the read-only lease sets while a statement binds an end user's id, so driver and pool diagnostics are refused at the log boundary before they are formatted; `typesystem` supplies the supported presentation locale registry to startup validation and `Dialect` to the boundary test.
- `log-capture` (#756) is the one **test-only** module: the shared Logback snapshot capture that replaced nine module-local test-source copies. It is listed in the nine rows whose test sources capture logs (`persistence`, `datasources`, `auth`, `dag`, `parameters`, `lake`, `web`, `app`, `tests/integration-tests`), and every one of those edges is a `testImplementation`: `verifyModuleDependencies` fails when any configuration whose name does not start with `test` declares it (its `testOnlyModules` set), so test tooling never reaches a runtime classpath. `persistence`'s row is therefore no longer empty, but its main sources still have no internal dependency. The §4.3 "no `common` module" rule is unchanged: this module holds one fixture and carries its own guard.
- `promotion-test-family` (#1290, #1291) is a second **test-only** module (`verifyModuleDependencies` `testOnlyModules`): it depends only on `dependency-contract` and supplies a synthetic rank-7 composite-key `PromotableFamily` fixture discovered on test classpaths via `ServiceLoader` (`PromotableExtensionTestSpi`). Only `web`, `tests/integration-tests` and `tests/browser-tests` declare it, strictly via `testImplementation`, and `PromotionFamilyExtensionIntegrationTest` proves it is absent from `bootJar`.
- `js-rendered` (#985) has no internal dependencies: the chart engine is JavaScript resources and one Kotlin object that lists them, and it must sit below every module that draws a chart. It is NOT test-only (unlike `log-capture`). `application` declares it from main sources since #986 (F2): `JsRenderedChartEngine`, the `ChartEngine` port's implementation, loads the engine files as the scripting module's trusted-code program (§5.15). Its tests add one `testImplementation` edge to the consumable `jsRenderedTestData` configuration (Node's emitted results and the invariant checker) for the chart guards (§5.24). `web` declares it from main sources since #987 (F3): `ui/JsRenderedAssetConfig` serves the engine's files to the page from this module's resources, in the order `JsRenderedEngineFiles` gives, so the page and the server run the same files. Since #1064 `ui/ClientLibraryConfig` also serves the datapipelines-dashboard client an embedding page loads: `/js/datapipelines.js`, the engine's files in the order `JsRenderedEngineFiles` gives followed by the runtime's five files, and `/css/datapipelines.css`, the product's six stylesheets, joined from the same classpath sources once per process — no generated file and no new edge.
- `locale` (#1247) lists `typesystem` alone: the supported locale tags (`SupportedPresentationLocales`) and the logical types live there. It is the producer of presentation text, so every surface that shows some sits above it, and it knows none of them. Web, MCP, auth and Spring stay off its row; a consumer adds its own edge to `locale` when it ships.
- DP Pages (#1347) adds three modules. `styles` is a leaf: CSS resources and the typed tokens they are generated from. `components` lists `typesystem` (`LogicalType`, which decides how a formatted cell is isolated) and `locale` (`SitePresentation`, an `api` edge because its renderer takes one). `pages` lists `components` and `styles` (the catalog and the theme sheets it renders with), `typesystem` (the strict structured-body decoder and `LogicalType`), `locale` (presentation, kept out of its public signatures), `dependency-contract` (`DeclaredPin` and `FamilyKey`, which every compiled shape and pipeline pin is built through) and `pipeline-contract` (`OrgContext`, `ContextKeys` and `PipelineNameGrammar`, the reserved selectors and the pipeline reference grammar). `web` lists `pages` for `ui/PagesHtmxRuntime`, the Pages `HtmxRuntimeProvider` over its packaged htmx, and `config/PagesAuthorityConfiguration`, the two stock refusing authority beans. `tests/integration-tests` lists `pages` and `locale` for the reservation parity, the compiler contexts and the production-authority boot. In #1348, `application` adds `pages` for design commands, exact release pins and the promotion adapters. The design repositories live in `pages`.
- A module may use `api(project(...))` instead of `implementation(...)` only where its own public API exposes the other module's types (e.g. `pipeline-contract` exposes `ColumnSchema` from `typesystem`). The allowed-set is the same either way.

**Enforcement:** a Gradle verification task compares each subproject's declared project dependencies against this table and fails the build on any extra entry. Adding an edge means editing this table first — that is the review gate.

### 4.3 Cross-cutting concerns

Some concerns touch every module:
- **Logging** — SLF4J + Logback (or structured logging via `minlog`/`logstash-logback-encoder`). Each module logs via SLF4J API; the actual logback config lives in `app`.
- **Error handling** — every module's exceptions extend a base `DatapipelinesException`, which lives in `typesystem`. There is deliberately **no `common` module**: the §4.2 table is exhaustive, and a catch-all module is where layering rules go to die. The test-only `log-capture` (§5.23) is not one: it holds a single test fixture, and `verifyModuleDependencies` refuses every non-test edge into it.
- **Configuration** — typed config classes per module, composed into the global `app` config.
- **Metrics** — Micrometer API in modules, actual metrics registry configured in `app`.

---

## 5. Module Specs (Detailed)

### 5.1 `typesystem`

**Dependencies (internal):** none.

**Dependencies (external):** `com.fasterxml.jackson.module:jackson-module-kotlin` (JSON for the schema envelope). Jackson is the project-wide JSON library — the `@JsonValue` / `@JsonCreator` enum mapping in [Enums §1](enums.md) is normative, so there is no second serialization stack.

**Public API:**
- `LogicalType` enum
- `ColumnSchema` data class
- `IngressTypeMapper` interface + per-dialect implementations (`PostgresTypeMapper`, `OracleTypeMapper`, `MssqlTypeMapper`, `MysqlTypeMapper`, `H2IngressMapper`, `DuckDbTypeMapper`, `SqliteTypeMapper`)
- `H2IngressMapper` (H2 JDBC metadata → canonical `ColumnSchema`) and `H2EgressMapper` (canonical → H2 DDL type string + `java.sql.Types` code) — **two objects, not inverses**; signatures in [Staging §5.3](staging.md#53-mappers-and-helper-signatures)
- `JsonEncoder` (canonical value → wire representation)
- `SchemaEnvelope` data class
- `co.datapipelines.typesystem.jdbc` (#816 and #1229 — [Datasources §5.8](datasources.md#58-the-author-sql-guard-on-duckdb-and-lake-leases)): `DuckDbAuthorSqlGate` (`REFUSED_NAMES`, `STANDING_REFUSED_NAMES`, `SEPARATOR`, `CARRIER_CALL`, `SQL_STATE`, `check(sql)`), its refusal type `DuckDbAuthorSqlRefusal`, and the decorator factory `Connection.guardedForAuthorSql()`. Here because two modules arm it — `datasources` (every `DUCKDB`/`LAKE` lease) and DuckDB `staging` — and `typesystem` is the one module both already depend on; plain `java.sql`, no new dependency.

**Tests:** unit tests for every mapper; round-trip tests for every type; the guard's text rules and every decorator entry point (over H2 — the engine-driven sweep and catalog tests live in `datasources`, where the DuckDB driver is).

### 5.2 `pipeline-contract`

**Dependencies (internal):** `typesystem`.

**Dependencies (external):**
- `com.fasterxml.jackson.module:jackson-module-kotlin` — Pipeline JSON ser/deser ([Pipeline Contract §17.1](pipeline-contract.md#171-where-this-lives-in-the-codebase) specifies Jackson).
- `org.springframework.boot:spring-boot-starter-jdbc` (brings `org.springframework:spring-jdbc`) — for `PipelineRepository`.

**Public API:**
- `Pipeline` data class (top-level entity)
- `Node`, `NodeType`, `NodeSource` data classes
- `NodeOutput` — flat sealed interface (`Tempdb`, `Caller`, `Datasource`)
- `PipelineSettings` (with nested `TempdbSettings`)
- `Parameter` data class
- `TemplateRef` data class (`{id, version}`)
- `PipelineValidator` — runs all [§12](pipeline-contract.md#12-validation-rules) validations from the spec
- `PipelineSerializer` / `PipelineDeserializer` (Jackson; an omitted `output` on a DQL node deserializes to `NodeOutput.Caller`)
- `CallerNodeResolver` — resolves the caller node per [Pipeline Contract §9](pipeline-contract.md#9-the-caller-node-result-node). **Replaces topology-based terminal-node detection, which no longer exists in any form** (D1).
- `ExecutionContext` — runtime mutable map
- `PipelineRepository` — `NamedParameterJdbcTemplate` access to `pipelines` / `pipeline_versions` (§8.1)

**Tests:** unit tests for validator (every check + every code path); serialization round-trip tests; `PipelineRepository` integration tests against a Postgres Testcontainer.

### 5.3 `templates`

**Dependencies (internal):** `typesystem`, `pipeline-contract` (for `Parameter` shape), `scripting` (script bodies parse and evaluate through its seam, never through Freemarker — transform-nodes design §2.1, D-T9).

**Dependencies (external):**
- `org.freemarker:freemarker` (pinned).
- `org.springframework.boot:spring-boot-starter-jdbc` — for `TemplateRepository`.

**Public API:**
- `Template`, `TemplateVersion` data classes
- `TemplateImport` data class (`{id, version, alias}`) — D12
- `TemplateRegistry` interface — lookup by `id@version`, caching
- `RegistryTemplateLoader` — the Freemarker `TemplateLoader`; resolves only `"{id}@{version}"` keys against the registry
- `TemplateEngine` — wraps Freemarker; owns the render guards ([Templates §4.3](templates.md))
- `TemplateValidator`
- `LibraryResolver` — transitive import resolution (depth cap, cycle detection, alias uniqueness)
- `TemplateRepository` — `NamedParameterJdbcTemplate` access to `templates` / `template_versions` (§8.1)

**The module's public API carries no parameter-schema types.** The template entity's parameter-schema field was removed entirely (D3) — pipeline `parameters` is the single declaration point, so there is no `ParamsSchema`, `ParamSpec`, or equivalent type here. Matches [Templates §12.1](templates.md#121-where-this-lives).

**Tests:** unit tests for validator; round-trip tests for sample templates; security tests for forbidden-construct rejection; `TemplateRepository` integration tests against a Postgres Testcontainer.

### 5.4 `datasources`

**Dependencies (internal):** `typesystem` (for `IngressTypeMapper` per dialect).

**Dependencies (external):**
- `com.zaxxer:HikariCP` — connection pooling.
- `org.postgresql:postgresql` — bundled PG driver.
- `com.microsoft.sqlserver:mssql-jdbc` — bundled MSSQL driver.
- `com.h2database:h2` — bundled H2 driver (also for staging).
- `org.duckdb:duckdb_jdbc` — bundled DuckDB driver.
- `org.xerial:sqlite-jdbc` — bundled SQLite driver.
- `org.springframework.boot:spring-boot-starter-jdbc` — for `DatasourceRegistry`'s `DatasourceRepository`.

> **BouncyCastle removed (2026-08-07, security review MEDIUM-6).** The AES-256-GCM the credential store needs ([Datasources §7](datasources.md#7-credential-storage)) is fully served by the JDK's SunJCE (`AES/GCM/NoPadding`); no spec names a primitive requiring an external provider, and carrying an 8 MB provider with a steady advisory cadence for an unnamed capability fails the dependency rules. If a future implementation genuinely needs one, it comes back through the spec-deviation flow with the primitive named.
- Optional: `com.oracle.database.jdbc:ojdbc11` (via `-Poracle` Gradle property).
- Optional: `com.mysql:mysql-connector-j` (via `-Pmysql` Gradle property).

**Public API:**
- `Datasource` data class
- `Dialect` enum — **declared in `typesystem`** (2026-08-08: the single authoring authority is [Type System §5](type-system.md#5-source-to-canonical-mapping-tables) per enums.md §5, and `TypeMappers.forDialect(dialect: Dialect)` lives in typesystem, which depends on nothing internal — so the type cannot be declared here). This module consumes and re-exposes it through its typesystem dependency.
- `DatasourceRegistry` interface
- `DialectAdapter` interface + per-dialect implementations
- `JdbcDrivers` — driver class lookup / availability check
- `CredentialEncryptor` — AES-256-GCM
- `ConnectionPoolManager` — HikariCP wrapper for **user** datasources (distinct from the metadata-DB pool, §3.1 rule 4)
- `ConnectionPool.discard` and `ReadOnlyStatementLease` / `LeasedStatement` (#194 lane C) — a connection that must never return to its pool (HikariCP's `evictConnection`), and the lease the parameter engine's selector runner reads through: the §7D gate before any lease, the clamped statement timeout, and an `abandon()` (cancel, then discard) callable from another thread ([Datasources §5.3](datasources.md#53-lease-lifecycle))
- `DatasourceRepository` — `NamedParameterJdbcTemplate` access to `datasources` (§8.1)

#### 5.4.1 Optional driver profiles — implementation sketch

Both optional drivers are `runtimeOnly` (nothing compiles against them; `JdbcDrivers` resolves them reflectively by class name — [Datasources §10.3](datasources.md#103-driver-class-lookup)). They are gated on Gradle **project properties**, not Gradle *profiles* (Gradle has no profiles):

```kotlin
// modules/datasources/build.gradle.kts
dependencies {
    implementation(project(":modules:typesystem"))
    implementation(libs.hikaricp)
    implementation(libs.spring.boot.starter.jdbc)

    runtimeOnly(libs.postgresql)
    runtimeOnly(libs.mssql.jdbc)
    runtimeOnly(libs.h2)
    runtimeOnly(libs.duckdb.jdbc)
    runtimeOnly(libs.sqlite.jdbc)

    // ./gradlew -Poracle build   → OTN-licensed driver bundled (operator accepts the licence)
    if (project.hasProperty("oracle")) {
        runtimeOnly(libs.ojdbc11)
    }
    // ./gradlew -Pmysql build    → GPL+FOSS-exception driver bundled
    if (project.hasProperty("mysql")) {
        runtimeOnly(libs.mysql.connector.j)
    }
}
```

Two consequences worth stating, because both are easy to get wrong:

- **The flag must be passed to every task that builds the artifact.** `-Poracle` on `build` and not on `bootJar` produces a JAR without the driver. CI publishes the optional variants as separate jobs (`./gradlew -Poracle bootJar`), never as a post-hoc patch of the default JAR.
- **Property presence, not value, is the switch.** `-Poracle=false` still enables it (`hasProperty` is true). Documented here so nobody "disables" it that way.

**`lib/` drop-in (no rebuild).** The licence-clean alternative is deploy-time: the operator drops `ojdbc11.jar` into a `lib/` directory beside the application JAR. This is **not** automatic — the default `JarLauncher` only reads `BOOT-INF/lib/`. Extra classpath entries require `PropertiesLauncher`, selected by the JAR manifest:

```kotlin
// modules/app/build.gradle.kts
tasks.named<BootJar>("bootJar") {
    // PropertiesLauncher is the only launcher that honours loader.path.
    manifest {
        attributes("Main-Class" to "org.springframework.boot.loader.launch.PropertiesLauncher")
    }
}

tasks.named<BootRun>("bootRun") {
    classpath += files("lib")   // dev parity: same drop-in directory, no packaging
}
```

At runtime the operator points the launcher at the directory with `loader.path` — a comma-separated list of directories, archives, or directories within archives, resolved relative to `loader.home` (default: the process working directory). It can be supplied as a system property, the `LOADER_PATH` environment variable, or a `loader.properties` file:

```
java -Dloader.path=lib -jar datapipelines-app.jar
# or, in the container image (absolute: the image sets no WORKDIR, so a relative entry would resolve against /;
# the second entry is the JavaScript isolate's directory, §5.15):
ENV LOADER_PATH=/app/lib,/opt/graaljs
```

The deployment image therefore ships an empty, read-only `/app/lib` (`root:root`, mode `0555`, created before the image drops to its app user) and sets `LOADER_PATH=/app/lib,/opt/graaljs` — the drop-in directory, then the directory holding the image's JavaScript isolate jar (§5.15) — so a drop-in works with no rebuild and no re-configuration ([Deployment §6](deployment.md) owns the image contents; the operator mounts the driver jar read-only there, [Deployment §3.5](deployment.md#35-jdbc-driver-matrix-what-ships-in-the-image)). The path is absolute because `loader.home` defaults to the working directory and the image sets no `WORKDIR`: `LOADER_PATH=lib` would put `/lib`, the OS library directory, on the classpath. The two directories are one list in one `ENV`, never a `-Dloader.path` beside it: `PropertiesLauncher` reads the system property before the environment, so a `-Dloader.path` naming only the isolate would silently drop the driver drop-in (measured in #8 lane 8a). `ImageLoaderPathSpecDriftTest` pins the Dockerfile and this section to the same value.

The wiring lives in `app` (it owns the runnable artifact) even though the drivers are a `datasources` concern. A driver that is neither bundled nor dropped in fails datasource save with `datasource.driver_not_loaded` — see [Datasources §10](datasources.md#10-jdbc-driver-packaging) for the licensing rationale and the full driver matrix.

**Tests:** unit tests for adapter URL validation; integration tests via Testcontainers (real DB containers); a build-level check that `-Poracle bootJar` contains `ojdbc11` and the default `bootJar` does not.

### 5.5 `staging`

**Dependencies (internal):** `typesystem`.

**Dependencies (external):**
- `com.h2database:h2`
- `org.duckdb:duckdb_jdbc` (`libs.duckdb.jdbc`, the version the catalog pins for every module) — the DuckDB staging engine ([Staging §8.5](staging.md#85-the-duckdb-engine))
- `org.jetbrains.kotlinx:kotlinx-coroutines-core` — pool admission is a coroutine `Semaphore` and every staging operation is `suspend` ([Staging §9.2](staging.md#92-one-owner-per-connection-and-session-state-is-per-lease)).

**Public API:**
- `Staging` interface
- `StagingFactory` interface — `create(executionId, engine: StagingEngine = H2)`
- `H2Staging`, `H2StagingFactory` implementations
- `DuckDbStaging`, `DuckDbStagingFactory` (with `DuckDbStagingProperties` and the per-factory `ScratchBudget`) and `EngineDispatchingStagingFactory`, which routes `create` by engine
- `StageResult` (`columns: List<ColumnSchema>`), `StagingStats` data classes

No repository: tempdb lives and dies with one execution and is never persisted (§3.1). A DuckDB staging database is a file, deleted when the execution's staging closes.

**Tests:** unit tests for type mapping; integration tests for staging round-trip; streaming tests for memory-bounded behavior.

### 5.6 `dag`

**Dependencies (internal):** `pipeline-contract`, `templates`, `datasources`, `staging`, `typesystem`, `scripting`, `graph`, `persistence` (#321 — `FailureShape` for the two scheduled jobs' failure lines; #326 — `ScheduledJob`, their failed-tick counter's name and closed tag set; nothing else; §4.2 note); `calculators` allowed and not declared.

**Dependencies (external):**
- `org.jetbrains.kotlinx:kotlinx-coroutines-core`
- `org.springframework.boot:spring-boot-starter-data-redis` (Lettuce, the starter's default client) — result store, idempotency keys, cancellation flags
- `org.springframework.boot:spring-boot-starter-jdbc` — for the execution repositories
- `io.micrometer:micrometer-core` — executor metrics ([DAG Executor §15.3](dag-executor.md#153-monitoring))

**Public API:**
- `PipelineExecutor` — built on `Dag<T>`, which lives in `graph` since #194 (§5.17; same package, `co.datapipelines.dag`)
- `ExecutableNode`, `NodeSource`, `NodeType`
- `NodeResult` — the executor's **internal** in-flight per-node value ([§7.1](dag-executor.md#71-noderesult--the-executors-in-flight-per-node-value)); carries `callerResultRef`, a Redis key, never a live `ResultSet`
- `NodeStats`, `NodeStatus` — the wire-facing projection of `NodeResult`
- `CancellationRegistry`, `CancellationHandle` — per-node `Statement` registration and cancel ([§8.3.1](dag-executor.md#831-the-registry))
- `ExecutionAbortedException`, `AbortReason` (`CLIENT_DISCONNECT`, `CANCELLED`, `SHUTDOWN`) — `ExecutionAbortedException` extends `CancellationException`, maps to no error code
- `ResultStore` — Redis-backed caller-result materialization + paging cursor (D9)
- `ExecutionSlots` — per-user + global concurrency permits
- `ExecutorDispatcher` — the module's own bounded IO dispatcher (executor code never touches `Dispatchers.IO`)
- `EventEmitter` interface
- `ExecutionEvent` sealed class
- `ExecutionRepository` — `pipeline_executions`; `ExecutionEventRepository` — `execution_events` (durable 7-day record; the 1h Redis event log is `web`'s, §5.9)
- `StaleExecutionSweeper` — the crash sweep's idempotent `UPDATE` (safe for every replica to run; no leader election by design). Its scheduling lives in `web` (§5.9): `web`'s `SweepSchedulingConfiguration` is the project's one `@EnableScheduling`/`@Scheduled` surface, introduced 2026-09-01 (036), and — since #316 — declares the scheduled jobs' own scheduler, `taskScheduler`: ONE daemon thread, `dp-scheduled`, that every `@Scheduled` job but the pool reaper ticks on and nothing else uses. The pool reaper alone names its own scheduler (`@Scheduled(scheduler = …)`): `web`'s `PoolReaperSchedulingConfiguration` declares `readerLeaseTaskScheduler` runs the metadata heartbeat on its own daemon `dp-reader-lease` thread (`PoolReaderLeaseConfiguration`); it does not delay the statement-free reaper. `poolReaperTaskScheduler`, one daemon thread `dp-reaper`, deliberately not named `taskScheduler` so the other jobs keep resolving to `dp-scheduled` (#818d, [Datasources §8C.10](datasources.md#8c10-the-managed-lake-datasource)). (Until #316 there was none, and Spring ran every job on the context's unique `ScheduledExecutorService` — the SSE log streamer's `dp-sse-log` thread, which serves replays.) Before 036, "no `@Scheduled`/Quartz/cron anywhere" was a verified property of the codebase — any NEW scheduled job is a lifecycle-surface change and belongs on this record.
- `BoundedJdbc` — (#326) the one construction of a JDBC template whose every statement carries a `queryTimeout` (#311's lifecycle writes, the stale sweep's UPDATE, the retention's statements; `web` hands the auth jobs a template it built here, because `persistence` holds no JDBC, §5.19)
- `ExecutionEventRetention` — the `execution_events` retention job (050/T60): one idempotent `DELETE` past the retention window, safe for every replica, never touching `pipeline_executions`. Scheduled by `web`'s `RetentionSchedulingConfiguration` (`@Scheduled`, fixed-delay 1h, on the jobs' single-thread scheduler, `dp-scheduled` — still exactly ONE `@EnableScheduling`).

**Tests:** unit tests for executor (mocked dependencies) — the `Dag<T>` algorithm tests moved to `graph` with the class; cancellation tests covering all three `AbortReason` paths incl. the cross-instance Redis flag; integration tests with real H2 + Testcontainers sources + a Redis container.

### 5.7 `auth`

**Dependencies (internal):** `typesystem` (shared exception base only), `pipeline-contract` (#504b — the shared `SearchNeedle` rule, §4.2; boundary-tested to that one use), `persistence` (#266 — the audit log's batching writer, §5.19).

**Dependencies (external):**
- `de.mkammerer:argon2-jvm`
- `com.nimbusds:nimbus-jose-jwt` — the internal session JWT (HS256 issue/validate)
- `org.springframework.boot:spring-boot-starter-security-oauth2-client` (Spring Security web/config + OAuth2 client + Jose, per [Auth §12.2](auth.md#122-dependencies) — which correctly lists no BouncyCastle; see the §5.4 removal note)
- `org.springframework.security:spring-security-oauth2-authorization-server` (#1239, version from the Security BOM) — the endpoint filters, request converters and client-assertion decoder of the OAuth issuer. Boot's authorization-server starter is not used: it would auto-configure in-memory clients, a generated key and a default endpoint set
- `org.springframework.boot:spring-boot-starter-jdbc` — for the user / key / audit repositories
- `org.springframework.boot:spring-boot-starter-mail` plus `org.eclipse.angus:jakarta.mail` (BOM-managed) — the outbound notices ([Auth §5A.8](auth.md)); Boot 4's starter keeps the Angus implementation runtime-only, and `MailSender` classifies the relay's SMTP replies by its exception types

**Public API:**
- `User`, `ApiKey`, `AuthenticatedPrincipal`, `Workspace`, `WorkspaceMembership`, `WorkspaceMemberRow`, `WorkspaceContext` data classes; `WorkspaceRole`, `WorkspaceProvisioningMode` enums; `WorkspacesProperties` (configuration §3.17)
- `Scope` enum
- `JwtService`, `ApiKeyService`, `UserService`, `WorkspaceService`
- `OidcSuccessHandler`, `JwtAuthenticationFilter`, `ApiKeyFilter`, `SecurityConfig`
- `@RequiredScope` annotation + `ScopeInterceptor`
- `AuditLogger` — writes `audit_log`, through its batching writer outside a transaction and directly inside one ([Auth §10](auth.md)); `PersistenceProperties` — `datapipelines.persistence.*` ([Configuration §3.32](configuration.md)), read by every writer the application builds
- `AuditLogRetention` — deletes `audit_log` rows past `datapipelines.audit.retention-days` (#310, metadata-db §8.2): one database-clock cutoff per tick, bounded batches; scheduled as the retention sweep's last step by `web`'s `RetentionSchedulingConfiguration` (no new `@Scheduled`). `AuditProperties` binds the key (configuration §3.12; 30–3650, refused at bind)
- `ProviderMetadataRenewal` — (#1411) bounded hourly renewal of due active non-reserved OIDC providers' `metadata_expires_at` (with `PinnedOidcEndpoints` and `oidcEndpointsMatch`), scheduled as the retention sweep's first step by `web`'s `RetentionSchedulingConfiguration` (no new `@Scheduled`)
- `UserRepository` — `users`; `ApiKeyRepository` — `api_keys` (§8.1)

The per-request `is_active` / revocation re-check (D13) reads through the same 60s cache as the key-hash lookup; the cache is owned by this module and is **in-process per instance, not Redis** — it is a read-through cache of Postgres truth, not shared state ([Auth §11.4](auth.md#114-api-key-validation-cache)).

**Tests:** unit tests for each component; integration tests for full auth flow; repository integration tests against a Postgres Testcontainer.

### 5.8 `mcp-server`

**Dependencies (internal):** `typesystem`, `pipeline-contract`, `templates`, `datasources`, `dag`, `auth`.

`dag` is a real dependency, not an accident of layering: `pipelines_execute` and the `executions_*` tools drive `PipelineExecutor` and `ResultStore` directly. `mcp-server` is a thin adapter over the same **service layer** the REST controllers use — it never loops back through HTTP, and it must not (that would make `web` a dependency and create a cycle).

**Dependencies (external):**
- `io.modelcontextprotocol.sdk:mcp-core` **2.0.0** and `io.modelcontextprotocol.sdk:mcp-json-jackson2` **2.0.0**.

> **Gate G1 — RESOLVED 2026-08-07** (verified by downloading and inspecting the published jars, not docs). The earlier draft's `io.modelcontextprotocol:mcp-core` group id was indeed wrong — the real group is `io.modelcontextprotocol.sdk`. Facts that bind the `mcp-server` implementation:
> - `mcp-core-2.0.0` ships plain Jakarta-servlet Streamable HTTP transports (`HttpServletStreamableServerTransportProvider`, `HttpServletStatelessServerTransport`) — drop onto Spring MVC directly. The stateless variant matches [MCP Server §3.3](mcp-server.md#33-session-lifecycle).
> - **Use `mcp-json-jackson2`, never the `mcp` aggregator** — the aggregator pulls `mcp-json-jackson3` (Jackson 3.x) onto a Jackson 2.x classpath.
> - `mcp-spring-webmvc` stopped at 0.18.3 (two majors stale) — do not use it. The Ktor-based `io.modelcontextprotocol:kotlin-sdk` was rejected (second HTTP stack).
> - Protocol versions compiled into 2.0.0: `2024-11-05`, `2025-03-26`, `2025-06-18`, `2025-11-25`. Which to advertise remains the [MCP Server §3.1](mcp-server.md) gate.

**Public API:**
- `McpServer` — Spring Boot autoconfiguration
- `McpTool`, `McpResource`, `McpPrompt` annotation markers
- Tool/resource/prompt implementations (one per top-level entity operation)
- `McpAuthFilter` — translates API key into MCP session

**Tests:** unit tests for tool dispatch; integration tests using an in-process MCP client.

### 5.9 `web`

**Dependencies (internal):** `typesystem`, `pipeline-contract`, `templates`, `datasources`, `staging`, `dag`, `auth`, `mcp-server` — the aggregation layer, declared explicitly per §4.2.

**Dependencies (external):**
- `org.springframework.boot:spring-boot-starter-webmvc`
- `org.springframework.boot:spring-boot-jackson2` — keeps Boot's Jackson 2 `ObjectMapper` (the REST surface, the admin CLI and the MCP transport) while Boot 4 defaults to Jackson 3
- `org.springframework.boot:spring-boot-starter-thymeleaf`
- `org.springframework.boot:spring-boot-starter-validation`
- `org.springframework.boot:spring-boot-starter-data-redis` — post-completion SSE event log (1h), per-user rate-limit counters, and the `dp:datasource-invalidated` pub/sub channel (050 §5.7). The durable 7-day event record is `dag`'s `ExecutionEventRepository`; these are two different stores for two different retention windows (D9).
- `io.micrometer:micrometer-core`
- `com.fasterxml.jackson.module:jackson-module-kotlin`

**Vendored front-end libraries:** htmx 2.0.10, Alpine 3.14.1, Cytoscape 3.34.0 (+ `dagre`
and `node-html-label`), dagre 0.8.5 — all static files under `static/vendor/`, none of them
a build dependency. htmx was `org.webjars.npm:htmx.org` until 096 §B; a webjar puts a
`/webjars/` glob on the public allowlist over a namespace the dependency graph fills, so it
was vendored like the rest (`VendoredHtmxAuditTest` pins the bytes and the licence).

**Styling foundation:** `@acme/design-tokens` (v0.2.0+) — vendored CSS-only design system. NOT an npm dependency; vendored as static files under `static/vendor/design-system/`. Provides semantic tokens (`--surface-*`, `--text-*`, `--accent-*`), 9 swappable themes (default: `saas`), and ~80 `.ds-*` primitive component classes. All UI colors, spacing, typography, shadows, and radii reference design system tokens. No hardcoded hex values anywhere. See [Pipeline Editor spec §3.4](pipeline-editor.md#34-design-system-acmedesign-tokens) for integration details.

**Public API:**
- `RestController`s — REST endpoints (see [REST API spec](rest-api.md))
- `Controller`s — Thymeleaf UI controllers
- SSE endpoints (via Spring WebFlux's `Flux` or `SseEmitter`)
- Global exception handler (`@RestControllerAdvice`)
- CORS filter
- Design system CSS vendoring + theme configuration (`DATAPIPELINES_UI_THEME` env var, default: `saas`)

**Tests:** controller unit tests (`@WebMvcTest`); SSE flow tests; full integration tests in `tests/integration-tests`.

### 5.10 `app`

**Dependencies (internal).** `web` assembles the application, `datasources` supplies the identity scope used by the log filter, and `typesystem` supplies the shared locale registry used by startup validation.

**Dependencies (external):**
- `org.springframework.boot:spring-boot-starter`
- `org.springframework.boot:spring-boot-starter-webmvc` — serves the root-level `/health` and `/ready` probes (rest-api.md §11), which lived here from P0 (added 2026-08-07; if the probe controller moves to `web`, this dependency reverts with it — the §4.2 internal table is unaffected either way).
- `org.springframework.boot:spring-boot-starter-actuator`
- `io.micrometer:micrometer-registry-prometheus` (`runtimeOnly`, BOM-managed; #708) — the Prometheus registry behind `/actuator/prometheus` on the management port ([Observability §4.2](observability.md#42-exposure)). It lives in `app` because which registry exports the meters is a deployment concern: the library modules register meters against `micrometer-core`'s `MeterRegistry` only and never name a backend.
- `org.springframework.boot:spring-boot-starter-flyway` + `org.flywaydb:flyway-core` + `org.flywaydb:flyway-database-postgresql` — schema migration (Boot 4 keeps Flyway's auto-configuration in its own starter). **This module is the only one that depends on Flyway** (§3.1 rule 2). `flyway-core` is on its compile classpath (#1236): `MetadataLoginGuard` is the strategy Boot runs the migrations through. The Postgres module is a separate artifact since Flyway 10 and is required for a Postgres target.
- `org.postgresql:postgresql` — the metadata-DB driver at runtime (also bundled by `datasources` for user datasources; the version catalog pins it once).

**Public API:**
- `DatapipelinesApplication.kt` — `@SpringBootApplication main()`
- `application.yml` — top-level config
- `logback-spring.xml` — logging config
- `src/main/resources/db/migration/V*.sql` — the Flyway migrations, generated from [Metadata DB §4](metadata-db.md#4-table-definitions) per [§7.1](metadata-db.md#71-file-structure)
- `bootJar` manifest wiring for the `lib/` driver drop-in (§5.4.1)

**Tests:** smoke tests via `@SpringBootTest` (full context load); a migration test that runs Flyway against a clean Postgres Testcontainer and asserts the resulting schema matches [Metadata DB §4](metadata-db.md#4-table-definitions).

### 5.11 `tests/integration-tests`

**Dependencies (internal):** `app` (full app context for end-to-end tests), `log-capture` (log assertions),
`authorization` (the frozen System inventory), `application` (the write-admission and promotion-adapter contracts),
`promotion-test-family` (the rank-7 extension fixture, §5.27), and `web` with the `auth`, `pipeline-contract` and
`dependency-contract` types its constructors name (#1290: the extension proof composes the booted application's own promotion planner and receiver). Every edge
is a `testImplementation`. A suite that drives the application uses its HTTP and MCP surfaces, not these types.

**Dependencies (external):**
- `org.springframework.boot:spring-boot-starter-test`
- `org.testcontainers:testcontainers-postgresql`, `testcontainers-mysql`, `testcontainers-mssqlserver`, `testcontainers-oracle-xe` — one container module per **supported dialect** that needs a real server. DuckDB, SQLite, H2 and LAKE are embedded (no container; LAKE's suite uses a MinIO object-storage container instead). There is **no DB2 container — DB2 is not a supported dialect** ([Type System §5](type-system.md#5-source-to-canonical-mapping-tables) / [Datasources §4.1](datasources.md#41-dialect-catalog) list the eight).
- A Redis container (`org.testcontainers:testcontainers` generic container, or the Redis module) — required for result delivery, idempotency, and cancellation tests (D9/D7).
- `io.rest-assured:rest-assured` or `spring-boot-starter-webflux` (for reactive test client)

**Purpose:** end-to-end tests that spin up real database containers, register datasources, create templates, build pipelines, execute them, verify results. The "cold executable" check — if the integration tests pass, the app works.

### 5.12 `tests/browser-tests`

**Dependencies (internal):** `:modules:app` (full app context, same allowance as §5.11) and `:modules:web` (`testImplementation`, #721: `SiteShotsRailOrderTest` reads `AppNav.ITEMS`; `app` carries `web` as `implementation`, so the edge is declared, not leaked), `:modules:js-rendered` (`testImplementation`, #987: the page's chart-engine files are compared with `JsRenderedEngineFiles`' bytes, and the module's `jsRenderedTestData` configuration supplies Node's emitted inputs and results that the page's own draw must equal; test scope only), and `:modules:promotion-test-family` (`testImplementation`, #1291 Gate 2: test-only rank-7 promotion extension fixture discovered on test classpaths via `ServiceLoader`). Since #991 the test configuration `lookReference` takes the module's `jsRenderedReference` directory (§5.24, the look reference page), which `LookReferencePageBrowserTest` serves to its own browser by request interception; the edge is the same declared one.

**Dependencies (external):**
- `com.microsoft.playwright:playwright` — pinned in the catalog; the pin covers the
  driver AND the bundled browser build (a Playwright release pins its browser set).
- `org.springframework.boot:spring-boot-starter-test`, Testcontainers
  (PostgreSQL + Redis) — same as §5.11.
- `de.mkammerer:argon2-jvm` — same declared-exception rationale as §5.11's seeding
  note: the seeded admin's stored hash must be a real Argon2id of the known password.

**Purpose:** the mechanical, LLM-free browser suite of the release-critical UI golden
paths (TEST-GAP-2026-09.md): login → forced password change → dashboard, datasource
CRUD, template/pipeline editors, execute+SSE, history, API keys, workspace switching.
Codifies the ad-hoc `.playwright-mcp` dev loop as a re-runnable gate.

**Design rules (ratified 2026-09-03):**
- **Self-contained boot:** `@SpringBootTest(RANDOM_PORT)` + Testcontainers Postgres +
  Redis + local auth with a seeded admin — one command, zero manual setup, no
  dependency on an operator's running stack.
- **Runs in `build`/`check` (#308):** a local `build` and `check` run `:tests:browser-tests:test`
  like every module's `test`. CI's `browser` job runs it, sharded (#669; DEVELOPMENT.md §9.0);
  CI's gate job and `scripts/gate.sh` exclude it and still compile its classes. The root
  `browserTest` lifecycle task is the name for running that suite ALONE. The only browser
  surface outside `build`/`check` is `siteShots` — it needs a running demo deployment
  (070 §C), not a browser binary.
- **Fails loud, never skips:** a deliberate invocation without browser binaries FAILS
  with the install instructions — a silent skip is not a verdict. (The banner-skip
  precedent of `editorJsTest` is for INVOLUNTARY toolchain absence; it does not apply.)
- **Chromium only, headless, auto-wait:** no timing sleeps; selectors by stable
  `id` first (the templates carry them), role/text otherwise. Traces + screenshots
  saved under `tests/browser-tests/build/reports/` on failure.
- **Out of scope for v1:** multi-browser matrix, visual regression pixel-diffing,
  accessibility scans.

### 5.13 `application`

**Added by round 056 (ARCH-AUDIT-2026-08 S1–S5, ruling R6).** The number is append-order, not
layer-order: `web` is §5.9 and `app` is §5.10, and renumbering them would break every inbound
anchor in the spec set and the code. Layer position is §4.1's job; this heading is an address.

**Dependencies (internal):** `typesystem`, `pipeline-contract`, `templates`, `datasources`, `dag`,
`auth`. Declared in the build file only as they are actually used at compile time (§4.2) — slice A
uses `typesystem`, `pipeline-contract`, `dag` and `auth`.

**Dependencies (external):** `jackson-module-kotlin`, `slf4j-api`.

**Purpose:** the use cases that need MORE THAN ONE aggregate, so they belong to no single domain
module — and, before this module existed, ended up in `web` because nowhere else could hold them.
That was S4's finding: `mcp-server` cannot depend on `web` (the arrow runs the other way), so any
use case parked in `web` is invisible to the MCP surface and gets reimplemented there. Eight of
them had been (S2's D1–D8), and one of the copies had a real behavioural difference.

**The placement rule, in one sentence:**

> **Cross-aggregate use cases live in `application`; single-aggregate ones live with the aggregate
> that owns them.**

So `PipelineService` lives in `pipeline-contract` (it needs only the pipeline aggregate) and
`ExecutionLauncher` lives here (it needs the pipeline aggregate AND `dag`'s reservation store).

**Public API (slice A):**
- `ExecutionLauncher` — parameter binding + the idempotency reservation, shared by
  `POST /pipelines/{id}/execute` and the `pipelines_execute` MCP tool. Sharing it is what gave MCP
  execute idempotency support, which it had never had (S2's D6).
- `ExecutionLaunch`, `LaunchDecision`, `IdempotencyMetrics` — its request, its answer, and the
  counter port `web` adapts onto `WebMetrics`.

**Write recovery and access transitions (#1286, F02b).** `application/transition` holds the trusted
`TransitionService` implementation (close, wait, complete over #1285's joining close), the final
`TransitionRevalidator`, the bounded `WriteRecoverySweep` and their JDBC stores over V73's tables. It
implements `authorization`'s pure ports and reuses `application/admission`'s store, repository and
digests; it adds no module edge. Admission and closure take their fence targets from one definition,
`authorization`'s `WriteFenceTargets`. Restore holds are rows on the metadata primary
(`WriteRestoreHolds` over `write_restore_holds`), not a fact of one process. `web` sees only the façade `WriteRecoveryRuntime` (application and
JDK types) through `WriteRecoverySchedulingConfiguration`, and without a verified runtime adapter the
façade is inactive: no route, token or request handler is registered here (#1294 and #1239 own them).

**Business metadata (#1292).** `application/business` implements `authorization`'s four Business ports (`BusinessDirectory`,
`BusinessGrantStore`, `BusinessDefinitions`, `BusinessAdministration`) over `auth`'s repositories. One façade,
`BusinessMetadataRuntime`, holds them behind accessors; its implementations are `internal`. `web` declares it as one explicit
bean by application and auth types only (`BusinessWebConfiguration`, present only while `datapipelines.business.enabled=true`)
and later lanes take the ports from it inside `application`. Production builds it with refusing defaults for what later lanes
own: domain occupancy, the controlled authority (`BusinessControlledAuthority`), the assignment a write selected, and the
transition service, so a command that ends one authority answers `IMPAIRED`, `transition_runtime_unavailable`. A runtime with
a transition service is assembled from `BusinessMetadataSpec`, whose `transitions` function receives the Business adapters
(live authority, target resolver, eligibility, applier) and returns #1286's `TransitionService` over the same data source and
transaction manager. `BusinessOperatorFacade` is what `dp-admin` uses.

**One transition façade (#1293 round 2).** `application/authority`'s `AuthorityTransitionRuntime` is the single bean every registry service and the Business runtime take the transition service and the fence gate from. Its inactive form (`AuthorityTransitionRuntime.inactive`, declared by `AuthorityTransitionAutoConfiguration` when no other bean is present) refuses every closure and every reopening with `transition_runtime_unavailable` and changes no row; creates and edits that end nothing keep working. Production declares the inactive form today: until a later lane registers a verified runtime through the same bean, a super administrator cannot disable or revoke a provider in a production build. A lane registers the active form by declaring its own `AuthorityTransitionRuntime` bean, which replaces the inactive one; there is no nullable coordinator and no second path.

**Constraints:**
- **No web or MCP types, ever.** No `HttpStatus`, no `ResponseEntity`, no `ApiResponse`, no MCP
  wire type. The mapping to a status code stays in `ApiErrorCatalog`; the mapping to an MCP error
  stays in the tool. `ArchitectureGuardTest` fails the build on an offending import, so the rule
  cannot decay into a convention.
- **`DatapipelinesException` with catalogued codes is the error contract**, as everywhere else.
- **Every workspace-scoped operation takes `workspaceId` explicitly** — `TemplateRepository`'s
  "no default anywhere: a missed caller is a compile error" rule applies to services too.
- It ships **no Spring configuration of its own**: `web` is the aggregation layer (§5.9) and
  declares the beans, exactly as it already does for `pipeline-contract`'s repository.

**Tests:** unit tests over the use cases with the domain modules' own fixtures. The surfaces' own
tests shrink to "the controller/tool calls it and maps the result".

**Coming in slices B and C:** the import services, 055's promotion orchestrator, and the
`ExecutionService`/`TemplateService`/`DatasourceService` split of the remaining D3–D8 rows.

---

---


### 5.14 `calculators`

**Dependencies (internal):** `typesystem` — and nothing else, ever (see the §4.2 note).

**Dependencies (external):** none.

**Public API:**
- `CalculatorKind` interface — one pure `inputs → output` function, with its declared input types, output type and worked example
- `CalculatorInput` / `CalculatorExample` — the declaration shape the catalog doc, the validator and `calculators_list` all read
- `CalculatorRegistry` — every shipped kind, by `kind`; additive forever (D4)
- `CalculatorEvaluationException` — a refusal naming the offending input; the executor maps it to `pipeline.node.calculator_failed`

**Why it is its own module.** The kinds are the one part of the system that must be provably free of I/O: the executor evaluates one at an arbitrary DAG position, the validator type-checks its inputs at save time, and a future editor preview would evaluate one with no execution at all. Purity as a build rule (this row) plus a source rule (`CalculatorPurityTest`) is what makes those three uses safe. It deliberately does **not** depend on `pipeline-contract`: JSON literals, `$` references, `context_key` collisions and error codes are contract concerns, and a catalog that knew about them would be a catalog nobody could reuse.

**Tests:** unit tests per kind (boundary values; the fiscal kinds against both a calendar and a non-calendar fiscal start; `add_business_days` across a weekend and a holiday; `tz_shift` across a DST boundary; `date_parse` with a bad pattern), a registry-invariant test, `CalculatorPurityTest`, and `CalculatorRegistrySpecDriftTest` against `docs/calculators.md`.

### 5.15 `scripting`

**Dependencies (internal):** `typesystem` — and nothing else, ever (§4.2 row; the root
build's `allowedInternalDependencies` map carries the same closed set).

**Dependencies (external):**
- `com.dashjoin:jsonata` (pinned, 0.9.10 at introduction) — the round-one script engine; Apache-2.0. Bus-factor note for the dependency review: a small upstream project (99 stars, 17 open issues, last push 2026-07-08 at dispatch) — recorded on purpose; not a blocker while the seam keeps it replaceable.
- `com.fasterxml.jackson.core:jackson-databind` (BOM-managed) — the one `ObjectMapper` behind `CanonicalJson`, private to the module.
- `org.slf4j:slf4j-api` (BOM-managed) — the evaluation pool's abandonment log; the registry lives in `app`.
- `org.graalvm.polyglot:polyglot`, `org.graalvm.sdk:nativebridge`, `org.graalvm.truffle:truffle-api` (pinned, 25.4.4.1.1 at introduction; UPL 1.0) — the JavaScript engine's polyglot API and the isolate's two declared bridge dependencies (#8 lane 8a). They bring `org.graalvm.sdk:collections`, `nativeimage`, `word` and `jniutils` (UPL 1.0); all seven ride in the boot jar.
- `org.graalvm.polyglot:js-isolate-community` (same pin; MIT + UPL 1.0) — the GraalJS isolate, **test runtime only**: the aggregator pulls the four platform binaries into the Gradle cache. No isolate binary enters the jar; the image fetches its platform's into `/opt/graaljs`, SHA-256-pinned, and puts it on the loader path (§5.4.1). A process without it reports JavaScript unavailable.

**Public API:**
- `ScriptEngine` — compile once, evaluate many; JSON-shaped values in and out; `JsonataEngine` and `JavaScriptEngine` are the two implementations, wired through one availability-aware map (#8 lane 8b)
- `ScriptLanguage`, `EvaluationLimits`, `EngineCapabilities` — the seam's vocabulary; capabilities state which limits an engine can actually enforce, measured by the breach suite, never intended
- `JavaScriptRuntime`, `JavaScriptRuntimeOptions`, `Availability`, `EngineScope` — the one factory of every polyglot Engine and Context (`SandboxPolicy.UNTRUSTED`, `spawnIsolate(true)`, no host, IO, polyglot, native, process or environment access), one Engine per JVM with a fresh Context per evaluation, and the isolate's sizing
- `ConsoleSink`, `ConsoleLine`, `ConsoleLevel` — where a JavaScript body's console lines go
- `JavaScriptResourcesMain` — the image build's pre-install of the isolate's native resources
- `JavaScriptProgram` and `JavaScriptEngine.call` — the one entry for TRUSTED product code (#986, the js-rendered charts record §5.3): a named Source built once, cached and NOT internal (its statements are counted), whose text evaluates to one function of JSON text; each call goes through the evaluator's own path — a fresh Context from the one builder, the input and result byte bounds, the watchdog, the cancellation — and adds no sandbox option. Its one caller is `application`'s chart engine
- `CompiledScript` — opaque engine-produced handle
- `ScriptEvaluationPool` — the bounded pool every production evaluate call runs on; `ScriptClock` is its injected time source
- `TypeGate` (+ `GateRefusal`/`GateResult`) — the §5.3/R1 output contract of the script design; DECIMAL rounds half-even, BIGDECIMAL is exact
- `CanonicalJson` — the §5.5 canonical form: keys sorted, shortest doubles, plain decimals
- `ScriptingException` and its five typed refusals (`ScriptSyntaxException`, `ScriptEvaluationException`, `ScriptTimeoutException`, `ScriptResourceLimitException`, `ScriptPoolExhaustedException`) — the codes they carry are the script design's §7 mapping

**Why it is its own module.** The engine evaluates UNTRUSTED script bodies as pure functions of their JSON input (script design D-T4). That is safe because the module cannot reach anything else: one internal edge, an I/O-refusing source guard (`ScriptingPurityTest`), and resource bounds that are measured, not believed (`JsonataBreachTest` and `JavaScriptBreachTest` write `build/reports/jsonata-breach.md` and `javascript-breach.md`, and dag-executor.md's honest-bounds table is pasted from them). The JavaScript engine adds a second wall: its bodies run in a separate GraalJS isolate whose Engines and Contexts only `JavaScriptRuntime` builds (`JavaScriptSandboxGuardTest`). It deliberately does **not** depend on `pipeline-contract`: modes, contracts, error codes and the Context are callers' concerns (7b/7c), and an engine that knew them would be an engine nobody could sandbox.

**Tests:** the conformance suite parameterised over every engine (`ScriptEngineConformanceTest`), the breach suites with their three-way outcome records (`JsonataBreachTest`, `JavaScriptBreachTest`) and the JavaScript engine's measurements (`JavaScriptMeasurementsTest`), the 32-thread determinism proof, the pool contract, the §5.3 type-gate table, the JavaScript engine's own suites (`JavaScript*Test`, `DockerfileGraalJsPinTest`), `CanonicalJsonTest`, and `ScriptingPurityTest`.

### 5.16 `scheduler`

**Dependencies (internal):** `typesystem`, `pipeline-contract` (the name grammar only — §4.2 note).

**Dependencies (external):**
- `com.github.kagkarlsson:db-scheduler-spring-boot-starter` (pinned, 16.12.0 at introduction; brings `db-scheduler` core and `db-scheduler-spring-common` at the same version) — the durable queue, cluster-wide picking and dead-task detection; Apache-2.0. Its Java-serialization default is replaced by the JSON serializer (scheduler design revision §2.2, A8), and its health indicator is disabled (the record §7.2).
- `spring-boot-starter-jdbc`, `io.micrometer:micrometer-core`, Jackson (all BOM-managed).
- `org.thymeleaf:thymeleaf-spring6` (BOM-managed, #442b) — the notice templates under `scheduler-mail-templates/`, rendered by an engine of the module's own exactly as `auth` renders its notices (no MVC, no view layer; the catalog note says why not bare Thymeleaf).

**Public API:**
- `ScheduleService` — the management use cases REST calls (create, edit, pause/resume/unblock, delete, Run now, reads, preview). The only scheduler type a transport may name.
- `JobExecutor` (+ `JobExecutors`) — the executor port: validate, prepare, start, inspect, lens; standardized outcomes, no error-code parsing
- `CapacityGate` / `CapacityLease` — the acquire-before-claim port (R4); `web` implements it over `dag`'s `ExecutionSlots`
- `OccurrenceFunction` — the ONE occurrence computation (the record §3.2) the dispatcher and the preview share
- `SchedulerProperties` — `datapipelines.scheduler.*` ([Configuration §3.29](configuration.md#329-scheduler-9))
- the jobs `ScheduleDispatcher`, `ScheduledRunWorker`, `RunReconciler`, `ScheduleNotifier` (#442b) — declared as db-scheduler tasks by the module's own `SchedulerAutoConfiguration`; no transport may name them (`ArchitectureGuardTest`, B5)
- `NotificationMailer` (#442b) — the mail port: one rendered notice to one recipient, answered with whether the relay could have accepted it; `web` implements it over `auth`'s one shared SMTP transport (the scheduler cannot see `auth`)

**Why it is its own module.** The scheduler must stay pipeline-agnostic (the owner's boundary, record §5): timing, occurrence identity, admission and the run trail are generic, and a report executor is expected to plug into the same port. A module with no `dag`/`application`/`auth` edge makes that a build fact; the fake executor in its own suite proves it at runtime.

**Tests:** the occurrence function (DST gap/fold against the measured A9 case, month/year boundaries, the min-interval guard); the repositories and the dispatcher/worker/reconciler against a real Postgres with a controlled clock (`ManualScheduler`, `SettableClock`) — two instances, one occurrence, one launch; the crash windows; capacity retries; the two spike proofs; `SchedulerBoundaryTest`.

### 5.17 `graph`

**Dependencies (internal):** none. **Dependencies (external):** none — Kotlin stdlib only ([DAG Executor §2](dag-executor.md#2-design-principles) principle 1: no graph library for ~150 lines of code).

**Public API:**
- `Dag<T>` — the immutable, well-formed-by-construction DAG ([DAG Executor §3](dag-executor.md#3-dag-data-structure)): node ids, `dependenciesOf`/`dependentsOf`, `topologicalOrder()`, `independentBatches()`, `detectCycle()`
- `DagBuilder<T>` — rejects duplicate ids, dangling dependencies and cycles at `build()`

**Why it is its own module.** Parameter-engine record P16/P17 (#194): the parameter engine builds its dependency graph with the house `Dag<T>`, and `dag` — the executor — carries `pipeline-contract`, `templates`, `datasources`, `staging`, Redis and JDBC, so nothing below `application` could depend on it without inheriting that set. The primitive moved **byte-identical** (`git diff -M` shows two 100% renames) and **in the same package**, `co.datapipelines.dag`, so the executor's two importers did not change — the owner's ruling was that the mature executor is not touched. `DagPackageTest` pins the package; renaming it is an executor change, not a tidy-up.

**Tests:** `DagTest` (moved unchanged: topological order, batches, cycle detection and its path, builder refusals, the deep-chain iterative search); `DagPackageTest`.

### 5.18 `parameters`

**Dependencies (internal):** `typesystem`, `graph`, `pipeline-contract`, `templates`, `datasources` — all declared (the last two since lane C's selector runtime, §4.2 note). **Dependencies (external):** `spring-boot-starter-jdbc` (the repository, §8.1), Jackson (BOM-managed), `kotlinx-coroutines-core` (the evaluator, BOM-managed). No Redis (§3.1 rule 3).

**Public API (frozen by #194 lane B — the model, the codes, the probe port and the repository's API; lanes C and D build on them):**
- `ParameterSetBody` / `ParameterDefinition` / `SelectorSource` / `ConstantOption` / `Presentation` — the definition model (the record's §3), bound by `ParameterSetReader` (unknown keys and wrong JSON types refused at every level as `parameter.validation.body_invalid`) and `ParameterSetJson`'s strict mapper. The value-level declaration inside a definition IS `typesystem`'s `ParameterDeclaration` — never a copy.
- `ParameterErrorCodes` — the `parameter.*` family ([Pipeline Contract §13.20](pipeline-contract.md)); `PipelineErrorCodes.Parameters` mirrors it, pinned equal by reflection.
- `SelectorProbe` — the port the save-time validator's steps 5–6 call (the record's §4): render a pinned selector template, run it with `maxRows = 2`. REQUIRED by `ParameterSetValidator` since lane C, which retired the `selector_probe_unavailable` stand-in.
- `SelectorRunner` (lane C) — the selector runtime and the production `SelectorProbe` (the record's §6.3): renders a pin through the workspace's `TemplateEngine`, resolves the datasource by the workspace-visible live read (P31), translates `:name` binds with `MULTI` list expansion (the empty list as `IN (NULL)`, P29's `__<k>` slices, every expanded placeholder counted), runs through `datasources`' `ReadOnlyStatementLease` (the §7D gate before any lease, the clamped timeout, `maxRows`) and reads canonical rows with the schema from metadata. Its evaluate-time face is `SelectorTasks` / `SelectorTask` / `SelectorRequest` / `SelectorRun` / `DatasourceResolver` — the unit the bulkhead runs and abandons.
- `SelectorPool` (lane C) — the selector bulkhead (the record's P31, §5.2 step 3), the `ScriptEvaluationPool` shape copied: `size` RUNNING statements + `waiting` more admitted, `Saturated` at once when full, a suspending cancellable wait for a slot (the evaluate's deadline bounds it), one slot-owning thread per statement (abandoned ones keep their slot), the abandonment — `cancel()` then `ConnectionPool.discard` — off the caller's thread, the `abandoned` `LongAdder` for the `datapipelines.parameters.selectors.abandoned` gauge (the web wiring's bean). One per process.
- `ParameterEvaluator` (lane C) — the runtime (the record's §5): `evaluate(workspaceId, set: ParameterSetVersion, selections)` / `evaluateBlocking` → `EvaluateResponse` (`EvaluatedParameter`, `ParameterState`, `EvaluatedOption`, `ParameterError`, `ValueOrigin`, `OrgEcho`) and `EvaluateResponseJson`, the one writer the byte cap measures. Step 1 through the shared validator, the set's `Dag`, one coroutine per parameter awaiting its parents on the bulkhead under `withTimeout(evaluate-timeout-seconds)`, the P26 selection priority, the three whole-request refusals as `DatapipelinesException`s (`unknown_parameter`, `timeout`, `response_too_large`). The route, the tool, the permission and the version resolution are lane D's.
- `ParametersProperties` / `ParametersConfig` — `datapipelines.parameters.*` ([Configuration §3.30](configuration.md#330-parameter-engine-194)). The runner applies the statement-level keys from its own config and the evaluator the evaluate-level ones: the wiring builds both, and the one pool, from the same config (the record's §17, C27).
- `ParameterSetTemplatePins` (#194 lane D) — the parameters side of the templates reverse arrow (the record's §8.4): the working-version, any-version, live-exact-pin and per-version-count scans over the set's pinned templates. ADDITIVE to the frozen repository (a separate class over the same tables). The COMPOSITION with the pipeline scan is `application`'s `TemplateUsage`; every consumer — `templates_used_by`, `templates_purge_draft`, the web delete guards, the template screen's counts — reads the composition.
- `ParameterSetValidator` — the record's §4 in order (structure, the graph on `graph`'s `Dag<T>`, the expression AST's static rules, the template pins by namespace, the dry run through `SelectorProbe`); `revalidateSources` re-runs steps 4–6 at release and import. `Expr` / `ExpressionParser` / `ExpressionPrinter` / `ExpressionEvaluator` — the §7 AST (lane C evaluates `hidden`/`disabled` with it). `ParameterSetGraph` — the set's DAG (lane C's evaluation order).
- `ParameterSetRepository` (jdbc; `parameter_sets`, `parameter_set_versions` — V39) and `ParameterSetService` — the versioning §3.5 verb table (draft create/write with the hash precondition, release with the 142 cascade, purge, discard, restore, switch, import), the working-version read rule and the promoter lens. Every method takes the workspace; every statement filters by it.

**Why it is its own module.** The owner's intent (the record's P1): an engine for parameters "independent of anything", a decoupled offering. A single-aggregate module — the definition, its validation and its lifecycle — whose only cross-aggregate facts arrive through `pipeline-contract`'s ports; the templates reverse arrow and promotion are `application`'s (the record's §8.4/§8.5).

**Tests:** the model's strict binding and round trip; the reflection pin between the two code objects; the expression AST (every operator, both cardinalities, the null/empty rules, every cap one past); the validator (every §13.20 validation code reached by a fixture, the probe proven CALLED by a recording fake); the repository and every lifecycle verb against the module's own Postgres container (`ParametersTestDb`, the shipped migrations through plain JDBC) — workspace scoping both ways, the one-draft index, and both races FORCED with a second connection; `ParametersConfigKeysSpecDriftTest`. Lane C: `SelectorBindsTest` (the pinned spring-jdbc's list expansion, the empty list, the slices, the placeholder count); `SelectorRunnerIntegrationTest` and `ParameterEvaluatorIntegrationTest` — the REAL runner over the same container as the CUSTOMER database (`CustomerDb`, a real-pool `CustomerRegistry` with revocable grants and counted reads) — save end to end, the gate, canonical types, a revoked grant, the row invariants, a statement abandoned at the deadline, the query count per evaluate; `SelectorPoolTest` over a stub driver that ignores `cancel()`; `ParameterEvaluatorTest`, `SelectorRowsTest` and `EvaluatorConcurrencyTest` over a scripted, recording selector runtime (every P26 branch, the owner's three scenarios, the caps one off, concurrency on latches).

### 5.19 `persistence`

**Dependencies (internal):** none in main sources; tests use `log-capture` (#756, §5.23). **Dependencies (external):** `kotlinx-coroutines-core` (the bounded suspending record the event emitter awaits from the executor's coroutines) and `slf4j-api` (the WARNs a failed batch, a saturated queue and an incomplete drain owe the operator), both BOM-managed; tests only, `logback-classic` (the BOM's — the suite records the writer's WARN lines, #266b). No Spring, no Micrometer, no JDBC — `java.sql.SQLException` is read for its SQLState alone (`FailureShape`).

**Public API:**
- `BatchingWriter<T>` — `record` (blocking: returns once the item is durable or definitively not), `recordSuspending` (bounded: at most twice `record-max-wait-ms`, then `Indeterminate`), `submit` (non-awaited, refuses when full — no production caller yet, D27's dashboard event), `queueDepth`/`queuedBytes`, `stop` (bounded drain → `DrainReport`)
- `BatchSink<T>` — the store's side: `write(items)` (one unit, throws on failure), `writeOne` (the direct path), `partitionKey`, `sizeOf`, `describe` (ids for log lines, never payloads), `classify` (the failure-kind tag), `propagates` (a failure that belongs to the CALLER — rethrown on its thread by `record`/`recordSuspending`; default none, #266b)
- `FailureShape` — a failure as a log line may carry it: `cause` (the simple class name) and `sqlState` (the first SQLState in the chain) — never the message (#266b)
- `ScheduledJob` — (#326, #1411) the metadata `@Scheduled` jobs' closed `job` tag set (including `provider_metadata_renewal`) and the name of their failed-tick counter, as plain strings: each job (`dag`, `auth`, `web`) registers the counter with its own registry, so this module still carries no Micrometer
- `BatchingConfig` (the `datapipelines.persistence.*` values), `Outcome`, `FallbackReason`, `FailureKinds`, `BatchingHooks` (what the web layer binds to Micrometer), `DrainReport`

**Why it is its own module.** #266: the audit log (`auth`) and the execution-event record and replay log (`web`) need the SAME group commit, and the only module below both is one that knows neither. A copy in each would be two implementations of the ordering and durability guarantees, and those are exactly the guarantees that must not drift. It holds no store and no Spring type; each module that owns a store supplies its `BatchSink` and its wiring.

**Tests:** `BatchingWriterTest` — one suite over a recording sink, because the primitive is generic: per-key order under 8 writers × 1,000 items, the idle fast path (a sequential producer never lingers), group commit, the batch bounds, linger under load, saturation by count and by bytes (`record` falls back, `submit` refuses and counts), the singles retry with the poison row skipped, a hung sink (the bounded wait claims the item back; an in-flight item is never written twice), the bounded suspending record (indeterminate, never unbounded; an abandoned direct write that had not started never runs), the drain (nothing unflushed; a hung sink gives up at `shutdown-drain-ms` and reports what it lost). `BatchingWriterFailureTest` (#266b): a failure is logged by class and SQLState and never by its message (a recording appender over a sink whose message carries a marker), and a failure the sink claims is rethrown on the caller's thread, blocking and suspending, from a batch and from the direct write.

### 5.20 `visualization`

**Dependencies (internal):** `typesystem`, `pipeline-contract`, `parameters` — declared; `templates` allowed and not declared (§4.2 note). **Dependencies (external):** `spring-boot-starter-jdbc` (the two repositories, §8.1), Jackson (BOM-managed). No Redis (§3.1 rule 3), no coroutines (nothing here waits on anything).

**Public API (#10 L1a — the documents, the codes, the ports and the repositories' API; L1b–L5 build on them):**
- `VisualizationBody` / `DashboardBody` and their parts — the two documents ([dashboards.md §2](dashboards.md), the implementation spec §3), bound by `VisualizationReader` / `DashboardReader` (an explicit key table per level; unknown keys, wrong JSON types and missing keys refused as `*.validation.body_invalid` naming the path; the collection bounds checked before their members are walked) and `ArtifactJson`'s strict mapper.
- `VisualizationErrorCodes` / `DashboardErrorCodes` — the `visualization.*` / `dashboard.*` families ([Pipeline Contract §13.22/§13.23](pipeline-contract.md)); `PipelineErrorCodes.Visualization` / `.Dashboard` mirror them, pinned equal by reflection.
- `VisualizationValidator` / `DashboardValidator` — the save-time rules (the spec's §3.1/§3.2), exhaustive, one code per rule. The ports they judge through, declared here and implemented by the surfaces: `TemplateContractFacts` (a pinned template version's type and script contract — `TemplateContractFacts.over(TemplateDryRenderer, TemplateVersionStatuses)` is the production adapter), `RendererConfigValidator` (this module's `table`/`kpi` schemas; a `chart` document is judged WHOLE by `ChartDocumentRules` instead — #860, below), `PipelineReleaseFacts` (a pinned pipeline release: status, read-only, parameters, caller output columns — `application` implements it over `ReadOnlyPipelineRule`, L1b), `ParameterSetFacts` (a pinned set version's parameters and their dependents — `ParameterSetFacts.over(ParameterSetRepository)` is the production adapter).
- The `chart` kind v1 (#860, design record 2026-11-06-neutral-chart-grammar §4): `ChartSchemas` / `ChartSchemaValidator` (the two v1 JSON Schema files on the classpath — the bytes the web module serves at `/schemas/chart/1/` — validated offline, every `$ref` from the classpath), `ChartSaveRules` (the `chart.*` save rules), and `ChartDocumentRules`, the two layers in that order (#986: the server library's support table and its save warnings are gone, js-rendered record O-13) — `VisualizationValidator` stops at the first that refuses, so a document fails at exactly one; `ChartColumns` resolves the encoded fields' logical types from the same contract the save rules read, for every surface that hands a chart occurrence to the runtime.
- `VisualizationRepository` / `DashboardRepository` (jdbc; V42) over ONE generic core, `ArtifactRepository` — the `ParameterSetRepository` API for each family: every statement takes the workspace, the hash is the database's (`HASH_EXPR` over the bound body), the one-draft index and the draft race mapped to `*.version.conflict`.
- `VisualizationService` / `DashboardService` — the versioning §3.5 verb table over one generic core (`ArtifactLifecycle`): create, the draft write, release, purge, discard, restore, switch, import, and the lensed reads (every read takes a `ReadLens`, no default). A visualization's release cascades its DRAFT transform pins with consent (`TemplateReleaser`) and passes the `ReleaseEvidence` gate — whose default REFUSES (`visualization.release.tests_missing`) until L4 installs the evidence tables' gate. A dashboard's release checks its sources, set and visualizations and cascades DRAFT visualization pins with consent through `VisualizationService.release`, inside ONE transaction. Since L1b the lifecycle core's `repository`, `transactions` and `flipDraft`, and both services' `repository`, are module-INTERNAL (the L1a security pass's O3): a surface reads only through the lensed reads — which gained `findVersionByName` (a pin's address) and `DashboardService.pinnedBy` (D30's `used_by`, lensed) for the MCP tools.
- `ArtifactTransferService` — the export envelopes (rest-api §21.4's shape: `templates` at a visualization envelope's root, `visualizations` at a dashboard's) and the import (the lifecycle keys stripped by name, the strict bind, templates → visualizations → the artifact) behind the `TemplateBundle` port; the routes are L1c's.
- `VisualizationProperties` / `VisualizationConfig` — `datapipelines.visualization.*` ([Configuration §3.33](configuration.md)).
- The chart engine's port (#986, js-rendered record §5.3, O-11, O-12): `ChartEngine` — `render(ChartInput, ChartFrame) → ChartOutput` and `picture(ChartInput, ChartFrame, ChartTheme) → ChartPicture`, the standalone SVG for a frame clamped to 16–4,096 px per side and a theme NAME from a closed list (`ChartTheme`); `ChartEngineFailure` names the limit that ended a call. Implemented in `application` (`JsRenderedChartEngine`); no route, tool or permission reaches it, and a save never calls it.
- The test check's chart judge (#986, record §4.12): `VisualizationMechanicalCheck` judges a chart case's `rendered`, `mark_count`, `no_data` and `text_visible` from the case's canonical render (640 × 400, the server's width table, nothing hidden), taken through the `RenderedStateCheck` seam — `EngineRenderedStateCheck` over the port where the JavaScript runtime is available, `RenderedStateCheck.NOT_AVAILABLE` (the four `unjudged`, state `not_available`) where it is not; `web`'s configuration chooses by the runtime's own answer.
- Type-driven chart code (#986, record §4.2, O-12): `ChartType` (the closed list of chart types, each with its channel descriptor) and `ChartPositions`, the one walk over a descriptor that lists every shape object and every field-bearing position with its JSON Pointer; `ChartSaveRules`, `ChartColumns`, the derived bindings and `ChartSchemas.FILES` read it, so a new type adds a descriptor, not a rule.
- The closed vocabularies `RendererKind`, `AssertionKind`, `TestRunStatus`, `DashboardObjectType`, `ActionScope`, `StateSetting`, `LayoutPosition` ([Enumerations §31–§37](enums.md)); `ReleaseEvidence` (the D56 gate, `NOT_INSTALLED` by default — refusing) and `TemplateBundle` (the transfer's template half) are ports L4 and L1c implement.

**Why it is its own module.** The design record's D29: a separate module whose responsibilities and edges are specified before implementation. Dashboards and visualizations are two aggregates that share one lifecycle shape; the runtime that executes a dashboard (`DashboardRuntime`, L2) is cross-aggregate and lives in `application`.

**Tests:** the readers' key tables pinned against the models' properties by reflection, every reason and bound; the validators — one case per code, the count of codes covered asserted equal to the family's catalogued validation set, the spec's two worked documents accepted unchanged; the two repositories and every lifecycle verb against the module's own Postgres container (`VisualizationTestDb`, the shipped migrations through plain JDBC), one suite over both families — workspace scoping, the DB-projection hash, the one-draft index and the draft race FORCED; the release cascades rolled back by a stale hash; the transfer strip and order; the spec-drift suites (§13.22/§13.23 both directions, configuration §3.33, enums §31–§37).

### 5.21 `lake`

**Dependencies (internal):** `typesystem`, `persistence`, `pipeline-contract`, `auth` (#798, `AuditEventSink`), `scheduler` (#957, the system-job seam) — declared; `datasources`, `staging` allowed and not declared (§4.2 note). **Dependencies (external):** Iceberg 1.12.0 (`iceberg-api`, `iceberg-core` — `JdbcCatalog` ships in it — `iceberg-aws`, `iceberg-parquet`), the AWS SDK v2 `s3` with `url-connection-client` as its only HTTP client (`kms` and `sts` runtime-only, TEMPORARY: apache/iceberg#18744), Hadoop 3.5.0 `hadoop-client-api` + `hadoop-client-runtime` (runtime-only: every Parquet write builds a Hadoop `Configuration`), `parquet-column` compile-only, the PostgreSQL driver, `spring-boot-starter-jdbc`, and Jackson held at the product's pin by `enforcedPlatform` in THIS module only (Iceberg's POMs import a newer Jackson BOM). `iceberg-data` is deliberately not declared. Tests: Testcontainers Postgres and MinIO.

**Public API (#785, P2 — the catalog core; P3–P7 build on it):**
- `LakeLeases` — the record's §8a lease protocol over `lake_leases`: `acquire` (one `INSERT … SELECT … ON CONFLICT … RETURNING token` → `LeaseOutcome.Acquired` / `Busy` / `DeadlinePassed`), `heartbeat`, `release` (by operation id), `catalogNowPlus`; every comparison is the database's `now()`, and a call inside a Spring transaction is refused. `LeaseHandle` / `LeaseKind`.
- `LakeCatalogs` — `open(lease)` → `LakeCatalogSession`: an Iceberg `JdbcCatalog` per lease whose connections come from a `FencedJdbcClientPool` (session-level `dp.lease_token` / `dp.operation_id` / `lock_timeout` / `statement_timeout`, closed at release — owner ruling 2026-11-02), `jdbc.init-catalog-tables=false` (no DDL), `S3FileIO` wrapped in `DeferringFileIO` (deletes deferred to the orphan sweep). The session's `createNamespace`, `createTable` (at `<root>/<ns>/<table-id>`, the closed `LakeTableProperties` list), `loadTable` and `write`, which classifies a failure by SQLSTATE into `LakeCatalogException.Fenced` (`DP001`), `Restoring` (`DP002`) or `OutcomeUnknown` (a commit whose outcome the connection lost — never retried blind). `LakeNames`, `CatalogDatabase`.
- `LakeBootCheck` — the after-Flyway check `web`'s `LakeCatalogStartupCheck` runs when the lake is enabled: catalog shape, the four V53 triggers enabled and pointing at their functions, the one control row, a HEAD on the bucket and prefix, and a conditional PUT probe; each failure refuses boot with a catalogued `lake.boot.*` id ([Configuration §7](configuration.md)).
- `LakeProperties` (the `datapipelines.lake.*` keys, [Configuration §3.36](configuration.md#336-managed-lake-dp-lake-785); credentials redacted from every `toString`), `LakeS3Clients`, `LakeAutoConfiguration` (every bean `@ConditionalOnProperty(enabled=true)`; with `false` no lake bean exists).

**Public API (#798, P3 — table definitions, package `co.datapipelines.lake.definitions`; no route, tool or screen yet, P8 adds them):**
- `LakeDefinitionService` — the lifecycle of [Lake §2](lake.md#2-lifecycle): `createDraft`, `writeDraft` (overwrite or copy-on-write at a body hash), `release` (then applies), `discard`, `purgeDraft`, `findTable(namespace, table)`. Every verb takes `actor: UUID` and `via: WriteSurface`; authorization is the surfaces' (P8). Refuses with `lake.definition.*` ([Pipeline Contract §13.25](pipeline-contract.md#1325-managed-lake)); `lake.definition.authoring_disabled` when authoring is off.
- `LakeDefinitionApplier` — the apply state machine of [Lake §3](lake.md#3-apply-states): `apply(tableId, version, deadline, actor)` and `verifyApplying(tableId, deadline, actor)` → `LakeApplyOutcome`; the namespace and table leases, the conditional stamps, the semantics projection, the `lake_tables` registry row and the three `lake.definition.*` audit events.
- `LakeDefinitionBodies` / `LakeDefinitionRules` (the body of [Lake §1](lake.md#1-the-definition-body)), `LakeChangeClassifier` (the policy of [Lake §4](lake.md#4-the-supported-change-policy), a pure function), `LakeDefinitionRepository` / `LakeApplyRepository` (V54's tables), `LakeTableStatus` / `LakeApplyState` / `LakeChangeClass`, `LakeDefinitionsAutoConfiguration` (inert unless the lake is enabled; the app's one transaction manager and audit sink).

**Public API (#957, P6 — maintenance runs, package `co.datapipelines.lake.maintenance`; no route, tool or screen):**
- `MaintenanceWorker` — the `lake-maintenance` `KeyedSystemJob` (key = the table id) of [Lake §11](lake.md#11-maintenance-runs): permission, mode, slot, declarations, scratch, the one-statement run row (`MaintenanceRunRepository`, V60), settlement, the part loop, the conditional close, one audit event.
- `MaintenancePart` (a name, `declare(table)` from database rows, `dueNow(run)`, `run(run)` → `PartResult`), `MaintenanceGate` (default admits every part), `MaintenanceScratch` (default reserves nothing) — the ports the later P6 lanes implement; `MaintenanceRun` (`commit { }` and `underLease { }`, every lease with the run's deadline).

**Why it is its own module.** The record's §3a: the lake is a storage product with its own catalog, lease protocol and object-store client, and its library stack (Iceberg, Hadoop, Parquet, the AWS SDK) must not leak onto the class path of modules that do not use it.

**Tests:** the lease statements against Postgres with the shipped migrations applied (`LakeLeasesIntegrationTest`, incl. the past-deadline insert-path refusal); the fence (`LakeFenceIntegrationTest` — DP001/DP002, the rename OLD-name check, the takeover waiting on the `FOR SHARE` lock); the fenced pool (`FencedPoolIntegrationTest` — session settings, DP's Hikari pool carries none, no connection outlives the pool, a stock pool's lost-acknowledgement replay red beside the fenced pool's `OutcomeUnknown`); Iceberg's own schema check finding V53's shape and altering nothing (`CatalogShapeIntegrationTest`, A0); namespace, table and a Parquet append end to end on MinIO (`LakeCatalogBootstrapIntegrationTest`); the boot check's refusals (`LakeBootCheckIntegrationTest`, `LakeBootCheckTest`); the configuration keys pinned across the doc, `application.yml` and the binding (`LakeConfigKeysSpecDriftTest`).

### 5.22 `dependency-contract`

**Dependencies (internal):** none — layer 0 beside `graph` and `persistence`. **Dependencies (external):** none in main — Kotlin stdlib and the JDK only (the dependency-graph design record §3.1). Tests only: the networknt JSON Schema validator (the catalog entry #860 added) with Jackson held at the product's pin by `enforcedPlatform`, for the wire schema test.

**What it must never depend on:** Spring, JDBC (`java.sql`), `jakarta`, or any family module — `pipeline-contract`, `templates`, `scheduler`, `auth`, `datasources`, `visualization`. Persistence, transactions and the family adapters live in `application/dependencies`; the Spring composition in `web`. `DependencyContractBoundaryTest` refuses those imports in the main sources (fully-qualified spellings included); the empty §4.2 row refuses the Gradle edge.

**Public API (#868 G1, package `co.datapipelines.dependencies`; G2, #786 and G3 build on it):**
- The record's §5.1 types, immutable: `ObjectAddress` / `LookupScope`, `Selector` (`ExactVersion` / `Current` / `Entity`), `ObjectRequest`, `ResolvedIdentity` / `OwnerScope`, `VersionInfo` (`Artifact` / `Revision` / `Unversioned`), `Node`, `Edge`, `GraphSnapshot`; the §5.2 dimensions as separate types — `Resolution` (no hidden value), `Lifecycle`, the sealed family-specific `Operational`, `Observation`.
- `FamilyKey` — a value type over the wire string; `FamilyKey.PRODUCTION`, the frozen eight §4 keys with their `Capabilities` (`ReleaseCapability` / `PromotionCapability`) pairs. The closed set is a property of production admission (`FamilyRegistry.production`), not of the type, so a test family joins a test-built registry with no walker change.
- The closed §11.1 vocabularies, each with a `wire` token: `Relationship`, `ConstraintKind` / `Constraint`, `DiagnosticKind`, `LimitKind`, `SelectorKind`, `VersionKind`, `OperationalKind`, `ScheduleCondition`.
- `DependencyProvider` (`resolveMany(requests, context)` — one `Outcome` per request, MISSING/UNSUPPORTED as values, infrastructure failures propagate; `outgoing(resolved)` — deterministic `Reference`s over the loaded body), `FamilyDescriptor` (wire key, root selectors, capabilities, extractor schema version, provider, safe-summary projector) and `FamilyRegistry` (a duplicate key throws at construction).
- `ResolveContext` — workspace, `MetadataSnapshot`, `Purpose`, server-built `Authority`, `Deadline` (the cumulative metadata deadline over an injectable clock; `Deadline.none()` is unbounded), and the `ReadIsolation` the walk fences a speculative provider call with (no default; a failed speculative read must leave a shared transaction usable — `application/dependencies`' `SavepointReadIsolation` is a savepoint, `ReadIsolation.NONE` only for sources whose failure leaves no state behind); no client flag. `DeadlineExceeded` — the walk's refusal to start a batch after expiry, never a partial graph.
- `GraphLimits` — the one injected limits object (depth, nodes, edges, diagnostics, wire bytes, lock wait, and the record's §25.4 `resolveBatchSize` / `metadataTimeout` / `statementTimeout` with their defaults as named constants).
- `DependencyWalker` — the record's §7.2 bounded walk (request and identity memos, every edge occurrence, explicit stack, provider batches of at most `resolveBatchSize` clamped by the node budget with the deadline checked before each, longest-path depth, a bounded cycle trail, `LIMIT` diagnostics, `dependencyFirst` only for a complete acyclic graph) and `GraphFingerprint` (the §5.3 internal fingerprint; never on the wire, never `tree_hash`).
- `co.datapipelines.dependencies.conformance.ProviderConformance` — the provider conformance harness every family's test runs (one outcome per request, MISSING as a value, deterministic `outgoing`, every declared reference-bearing field produces a reference). In main, framework-free, because a `testFixtures` source set would be a self-edge `verifyModuleDependencies` refuses.
- Resources: `co/datapipelines/dependencies/wire/dependencies-v1.schema.json` (the §11.1 shapes as JSON Schema 2020-12: the root is the 200 `data` object, `#/$defs/error_details` a request refusal's `details`, `#/$defs/request` the query rules) and `co/datapipelines/dependencies/wire/goldens/` (one synthetic payload per named case: the `data` object, or the `details` object for the `refusal-*` cases) — G4 serves them, G6 renders them. `co.datapipelines.dependencies.wire.DependencyWire` names both paths, the schema `$id` and the wire `schema_version`; `RequestField` and `RefusalReason` are the closed `details.field` / `details.reason` vocabularies.

**Why it is its own module.** The record's §3.1: a datasource, API or schedule identity must not get a permanent home in a pipeline-specific module, and `pipeline-contract` is not JDK-only (its release participant imports Spring's `TransactionStatus`). The diagnostic business graph is not the executor's `Dag<T>` either: `graph` rejects dangling nodes and cycles, while this walk reports them.

**Tests:** the walk's acceptance goldens (A02 identity memo, A03 longest path, A04 every limit at and over, A05 leaves, A28 the synthetic `test_widget` family), the batch call counts and the fake-clock deadline, the fingerprint golden and each excluded input varied, every vocabulary enumerated with its count, the conformance harness over the synthetic family, the wire suite (every golden validates against the schema, schema enums equal the types' tokens both ways, every token/variant/reason covered by a golden), `DependencyContractBoundaryTest`.

### 5.23 `log-capture`

**Dependencies (internal):** none — layer 0. **Dependencies (external):** `logback-classic` as `api` (BOM-managed, no version), because the helper's public signatures expose Logback's `Logger`, `ILoggingEvent` and `ListAppender` to its consumers' test sources.

**TEST-ONLY.** Every consumer declares it with `testImplementation(project(":modules:log-capture"))`; `verifyModuleDependencies` fails on an edge from any configuration whose name does not start with `test` (only Kover's own self-edge in its exact plumbing configurations is exempt, as for every module), so the module never reaches a runtime classpath. Its sources sit in `src/main` only so that other modules can depend on them; nothing here is product code.

**Public API (package `co.datapipelines.logcapture`, #756):**
- `SnapshotListAppender` — a Logback `ListAppender<ILoggingEvent>` that starts itself, appends under its list's own monitor, and reads only detached snapshots: `events()` (the original events with their metadata, in capture order) and `messages()` (their formatted messages). The #362 `ConcurrentModificationException` and the #391 torn reads came from iterating the live list while another thread logged.
- `capturingLogEvents(logger, appender = SnapshotListAppender(), block): List<ILoggingEvent>` — attaches to one logger for the block.
- `capturingLogs(appender = SnapshotListAppender(), block): List<String>` — attaches to the ROOT logger and returns formatted messages; pass a shared appender when a poll must read the same capture the block writes.
- Both (re)start the appender before attaching and detach and stop it in a `finally`, so a throwing block never leaves it attached and a reused appender records again.

**Why it is its own module.** Until #756 every capturing module carried its own copy (nine, byte-identical but for the package line, one of them divergent). The owner ruled for one shared test-only module (2026-11-10, option A) over the earlier "one test-source copy per module" convention. `RawListAppenderGuardTest` (buildSrc) scans this module's main sources beside every test source, exempts the helper file by name, and refuses a module-local copy of the helper or its test anywhere else (`DEVELOPMENT.md` §9.6).

**Tests:** `SnapshotListAppenderTest` — a returned snapshot stays unchanged after another append; snapshots keep event identity, level, arguments and throwable metadata; a throwing capture detaches and stops; a finite producer and reader see ordered independent snapshots; writer threads appending while a reader takes snapshots (no `ConcurrentModificationException`, nothing lost); the root-logger capture formats messages, detaches on a throw and records again when reused.

### 5.24 `js-rendered`

**Dependencies (internal):** none — layer 0. **Dependencies (external):** none (the charts record's R17: the product's own code only — no third-party file in the engine, nothing vendored, nothing fetched). Node ≥ 18 is a BUILD tool of this module, for its own tests: never a runtime dependency.

**What it is (#985, the js-rendered charts record §4.3, §5.1).** The chart engine: the product's own JavaScript that turns a chart document plus its rows into a picture of **primitives** (`rect`, `line`, `path`, `circle`, `text`, `group`), never markup. Classic script files on one namespace, `JsRendered`, under `src/main/resources/co/datapipelines/jsrendered/engine/`, run in the fixed order of `LOAD-ORDER.txt` — no bundler, no module system, no npm at build or run time. The same files run in a browser page and in the server's GraalJS sandbox (`scripting`) and draw the same picture there byte for byte (record I6). The shared files are the namespace, number and date text (§4.7), the server's width table, the measurer, the sRGB table, the theme's tokens and their defaults, the look and cap tables, scales, the primitive constructors (each takes ONE object of named fields and throws on an unknown or missing one), the data layer, the shared layout (level, titles, legend, axes, the x label row with the corner rule), `render`, and the two writers (`writeDom`: `createElementNS`, `setAttribute`, `textContent` only; `writeString`: the one file holding markup strings, escaping every text and attribute value). A chart type is one template file, `types/<wire>.js`, a plain function registered with `JsRendered.type(name, {channels, model, marks, axes})`; this lane ships `bar`.

**Frames (#1049, js-rendered G1; the record's §4.3, §4.6).** A type's `axes` names a **frame**: what lays the picture out around the template's marks. `18-frames.js` holds the registry, `JsRendered.frames = {add(name, def), get(name), names(), legend(h, box, lg, room, out)}`, where `def = {titles, legend, room, lay}`: `titles` and `legend` are booleans by which a frame takes the title block or the legend away; `room(h, lvl, m, place, boxH)` is the height a legend may take (required with a legend); `lay(h, W, H, lvl, top, m, series, visible, lg)` returns `{plot, hand, under, axes, over, after}` — `hand` is what the template's `marks` receives. `add` checks a definition and throws naming the member; `type` accepts any registered frame. Three frames ship: `cartesian` (`12-cartesian.js`: the value and category axes, the end labels), `polar` (the plot, its `centre` and `radius`, and `reach`) and `none` (the plot and `reach`); `polar` and `none` draw no axis, only the plot's own `--chart-plot` background. `legend` is the one placement of a legend at the top, bottom, left or right of a box, reading a legend through its `place`, `layout` and `prims` only. `render` (`20-render.js`) holds no rule of a frame, a legend or an index of its own: it asks the frame, `legendOf` builds the draw's legend object and `indexOf` its index, so a frame added by a later file needs no line of `render`. `17-trig.js` is the engine's own sine and cosine, `JsRendered.trig = {sin, cos, point, arc}` (degrees, 0 at 12 o'clock, clockwise; the four operations, comparisons, `Math.sqrt` and `%` for finite degree reduction), with `arc` writing a clockwise arc as path commands, two pieces from 180°.

**The other axis forms and the bare frame (#1051, js-rendered G3; the record's §9 G3, §4.3, §4.5).** The cartesian layout part (`12-cartesian.js`) takes four OPTIONAL members; a layout part without them takes the code path it took before, byte for byte. `rows: [{text, under}]` — two category axes: the bands along x, the rows down y in a column of names left of the plot (placed, cut and thinned as a horizontal bar's names, the first at the top), no value axis, no grid or zero line, `extent` never called; the template receives `rows: {start, step, n}` and `value: null`. `second: {extent(visible), domain, format, log, title}` — a second value axis at the right on the left axis's ONE grid: one right tick per left tick at its position (`A.secondAxis` in `11-axes.js`: case (a) a ladder step for a linear right axis beside equally spaced left ticks, case (b) whole powers of ten from the record's lower bound beside left ticks spanning the plot, case (c) otherwise the right axis's own range read at the left positions, texts at three significant digits), its column found in two passes, its labels left out where one would meet an x label; the template receives `value2: {lo, hi, ticks, scale, log}`. `x.edges: [numbers]` on a linear `x` — marks over intervals: the axis runs from the first edge to the last and its only ticks are the edges. A combination a form does not allow (`rows` beside `x`, `log`, `second`, `endLabels` or a right room; `second` beside a right room; `x.edges` beside `x.domain` or `x.zero`, or on a non-linear x; either on a horizontal layout) throws an `Error` naming the member, at every level. `07-scales.js` gains `exp10` (10^x by a series, the four operations only). `18a-bare.js` registers the frame `bare` (`titles: false`, `legend: false`): the cartesian layout's scales (`R.cartesian.minimal`) with no title, legend, axis, grid, plot background or frame line at any size, the plot the frame inside `max(edge, kept reach)`; the layout part's own member `last` (null or the last value's text) is written right of the plot at the larger of `directGap` and the kept reach, in the title weight when `JsRendered.bare.fits(W, H, w, inset, gap, line)` holds (`H ≥ line` and `W − 2·inset − gap − w ≥ W/2`), and `after` throws when a template was handed `last` and returned no end. `JsRendered.cartesian` also exports `minimal`, `reach`, `keep` and `hand`, which the bare frame calls. Five test types exercise them: `test_points`, `test_grid`, `test_two_axes`, `test_bins`, `test_bare` (`forms.test.mjs`, `second.test.mjs`, `bare.test.mjs`).

**Room inside the plot for a mark's size (#1066, js-rendered G7; the record's §9 note on G7).** The fourth optional member of the cartesian layout part is `pad(h)`: a function of the helper that returns a finite number of px, 0 or more, the distance a template's marks need free at every edge of the plot. It is read only on a layout part with `x` and `vertical: true` and cannot stand beside `second`; another form, or a value that is not such a number, throws an `Error` naming `pad`, at every level. The distance kept is `min(pad, side / 4)` per side: `x` from the plot's width, `y` from its height. Both axes' ticks are chosen for the plot's full width and height as before; each scale then places its axis's lowest and highest value the kept distance inside the plot's edge, at the `minimal` level too. The template receives `hand.pad = {x, y}`, the kept distances, and sizes its marks from them, so on a small frame its marks are drawn smaller than asked. A layout part without `pad` takes the code path it took before, byte for byte. Its test type is `test_bubbles` (`src/test/js/types/test_bubbles.js`, fixtures `src/test/fixtures/_types/test_bubbles/`), tested by `bubbles.test.mjs`.

**The radial axis (#1055, js-rendered G3b; the record's §9 G3, §4.5's radar row; the look contract's §2.1 and §4.7 radar).** `18b-radial.js` adds the frame `radial`: the polar frame with the shared radial axis. Its `lay` asks the polar frame for its layout (title block, legend, plot, the plot's background), takes the axis names' room from that plot before it fixes the radius, and writes one radial scale from zero. **What a template hands it:** the model's layout part `m.layout = {spokes: [{text}], extent(visible) → [lo, hi], domain: [0, hi] | null, format}` — 3 to 12 spokes, an extent that does not start below 0, a domain that starts at 0; a wrong member throws `radial: layout.<member> …` (a template's mistake, never a document's: a type refuses a negative value itself). **What the template receives:** `{plot, centre: {x, y}, radius, angles, r: {lo: 0, hi, ticks, scale}, reach: {asked, kept}}` plus `visible` and `level`; `angles[i] = i × 360 ÷ n` (the first spoke at 12 o'clock, clockwise), `r.scale(v)` the distance from the centre (0 at 0, `radius` at `hi`), a point `JsRendered.trig.point(centre.x, centre.y, r.scale(v), angles[i])`. The template draws marks only. **What the frame draws:** the value axis's ticks over `[0, hi]` (or the domain) for `radialTickSpan` × the radius; one ring per tick above 0 and one at `hi` where `hi` is no tick, polygons through the spokes (`radialRings`: `polygon`; `circle` is reached by the table's test only), the outermost in `--chart-axis`, the others and one spoke per category in `--chart-grid`; the axis names in muted text outside the outermost corners, cut to a column of the least of the widest name, `bandLabelMaxEm` and `radialNameShare` of the plot's width, none where the radius left would be below `radialRadiusFloor` of the polar frame's; the ring numbers on every ring but the outermost, whole or not at all, at the middle of the ring's first edge on a plate of `--chart-canvas` (the text's box grown by `--chart-gap`), written only where the plate lies inside the plot and meets no name, no other plate and not the centre. At the `minimal` level nothing of the axis is drawn. Its test type is `test_web` (`src/test/js/types/test_web.js`, fixtures `src/test/fixtures/_types/test_web/`), tested by `radial.test.mjs` against geometry the test computes itself.

**The kept reach (#1128; the look contract's §4.5, L10).** A layout part's `reach(h)` is how far a mark reaches past its point (a dot and half its ring). Where the axes are drawn the cartesian layout keeps the whole reach at the plot's top, right and left. Where no axis is drawn (the cartesian `minimal` level, so the `bare` frame at every size, and the `polar`, `none` and `radial` frames at the `minimal` level) the frame keeps `JsRendered.cartesian.keep(asked, W, H)` = `{asked, kept}`, `kept = min(asked, min(W, H) ÷ 4)`: the plot is the frame inside `max(edge, kept)` (the cartesian `minimal` level and the `bare` frame cap that inset per side at a quarter of that side, #1131 below) and the template receives `reach: {asked, kept}` (the cartesian hand at the `minimal` level only; the other three at every level, `kept = asked` above `minimal`). A template that draws a dot draws its radius and its ring times `kept ÷ asked`, to two decimals, where that share is below 1, and the tokens as they are otherwise: the dot is never left out and never leaves the frame. The line family does (`16-lines.js`); scatter keeps its own `pad`. Tested by `kept-reach.test.mjs`.

**The minimal per-side inset (#1131; the owner's ruling of 2026-11-24).** At the cartesian `minimal` level the plot is not inset by one `max(edge, kept)` on all four sides: the inset is computed per side, `JsRendered.cartesian.insets(e, kept, W, H)` = `{x, y}` = `min(max(edge, kept), W ÷ 4)` horizontally and `min(max(edge, kept), H ÷ 4)` vertically, before a separately reserved right-side room for a last value. Each cap is the side it insets, so a frame wider than it is tall keeps more room left and right than top and bottom, and the plot never loses more than half of either dimension — a large text size no longer collapses a valid small frame (80 × 24 at text 32: `x = 16`, `y = 6`, height 12, not 1). The kept reach and the dot's `kept ÷ asked` scaling are #1128's, unchanged; the `bare` frame uses the same horizontal inset for its last value's fit rule. The `polar`, `none` and `radial` frames keep the single `max(edge, kept)` inset. Tested by `kept-reach.test.mjs` (K6).

**The legend's forms (#1054, js-rendered G6; the record's §9 G6, the look contract's §4.2 and C11).** A type's model hands its legend data, never a drawing, and `legendOf` in `20-render.js` decides which legend a draw has: a model with `shade` the scale's legend, else one with `keys` a legend of keys, else the legend of its series. A series may carry `legendKey`, the NAME of a look field whose value is a key form (`legendKeyBar` and `legendKeyArea` `square`, `legendKeyLine` `line`, `legendKeyPoint` `dot`); a series without it takes the model's `legendKey`, and a model without that `legendKeyBar`. A model may instead hand `keys`, a list of `{id, title, key, colour}` (`key` such a field name, `colour` a colour token of the theme's table), with `keysAlone` `true` or `false` (whether ONE entry is a legend): a legend of keys is no switch, reads no hidden list and its series have no entry. `JsRendered.chrome.legendModel(m)` checks what a model hands and throws, naming the member, for a template's defect. Its test types are `test_switch` and `test_keys` (`src/test/js/types/`, fixtures `src/test/fixtures/_types/test_switch/` and `…/test_keys/`).

**Public API.** JavaScript: `JsRendered.render(input) → {version, type, state, level, primitives, index, summary}` (states `too-small`, `refused`, `no-data`, `rendered`), its `summary` names the series (`series: [{id, title, hidden}]`) and, for a model with a legend of keys that is not empty, the entries (`keys: [{id, title}]`, #1054), which `JsRendered.write.describe` names after the series; `JsRendered.type`, `JsRendered.types()` (`[{name, channels}]`), `JsRendered.writeDom`, `JsRendered.writeString`, `JsRendered.version`. A template that finds its marks by their own shape returns `{primitives, lookup, count}`, and the draw's `index` then takes its second form, `{axis: null, plot, series, marks}`: each mark with its series and datum, its shape (a box, a point or a sector), its row, key, near and emphasis, its card, and an anchor, a box and (a sector) an outward direction (#1052, `21-lookup.js`). `JsRendered.lookup.index(plot, series, visible, list, primitives)` checks the template's list and builds those marks, and `JsRendered.lookup.at(index, x, y, reach) → position or -1` finds the mark at a place: inside the plot, the last shape holding it, else the nearest point that asks for it within the reach. Kotlin: `co.datapipelines.jsrendered.JsRenderedEngineFiles` — `ROOT`, `LOAD_ORDER`, `names` (load order), `sources`, `concatenation`; nothing else (no entry point, no evaluation: `application`'s `JsRenderedChartEngine` loads these files in load order, then its entry's function, as one `JavaScriptProgram`, #986).

**Build tasks.** `jsRenderedTest` — the engine's Node suite (`node --test src/test/js/*.test.mjs`), a plain cacheable task with a CLOSED input list (the engine, the tests, the fixtures, the one file of `web`'s interaction layer that the scatter test loads to pin the keys' plan (#1062), the `node --version` string) and one output file (the counts); a recorded green run is not repeated for the same inputs (R15), and a machine without `node` FAILS it (unlike `web`'s `editorJsTest`, which skips). Attached to `check`; the pregate records it as a verdict task. `jsRenderedEmit` — Node's `render` result for every chart fixture (`src/test/fixtures/<wire>/`) at seven frames, written under `build/`. The same task draws every fixture of every **type for tests only** (below) at those frames under `_types/`, listed in its own `types-index.txt` (never in the chart fixtures' `index.txt`), and writes `trig.json` (the engine's sine and cosine at every quarter degree from −720° to 720°) and `sweep.json` (the invariant sweep's widths and heights). `jsRenderedFixtureResources` syncs those results, the invariant checker (`src/test/js/geometry.js`) and the test types' files into the directory artifact of the consumable configuration `jsRenderedTestData`, which `application`'s chart guards put on their test class path. `jsRenderedReference` assembles the look reference page (below) into `build/reference/` and is the artifact of the consumable configuration of the same name. If either Node task is cancelled or times out, it ends and awaits its owned process tree, and after a launcher is killed the next run reaps the recorded processes before opening the log.

**The look reference page (#991, F7; the look contract's LA9).** A static page for people looking at the look, NOT a product surface: in no jar and behind no route (record O-11). Its source is `src/reference/` (`index.html`, `forest.html`, `reference.js`, `reference.css`, one tile file per chart type under `tiles/`, each tile with an `expect` written by hand from the contract and the record, and the look study's chosen pictures under `study/` with `provenance.json`); no file of it is a resource of any source set. `jsRenderedReference` copies the engine's files in `LOAD-ORDER.txt`'s order and GENERATES their script tags from that list, adds `web`'s interaction layer, and copies the six stylesheets of the product's leanest chart page (`templates/visualizations/preview.html`), the `dark` and `forest` theme files and every file they name (the fonts) byte for byte at their own relative addresses; it fails on a hand-written script tag, a style attribute, a chart token or a colour literal in `reference.css`, a markup or code sink in `reference.js`, or a tile without its `expect`. The page draws with `JsRendered.render` and `JsRendered.writeDom` directly, attaches the interaction layer, and re-declares the product's own faces of the engine's font with `display: block` so that it is measured and seen in the real font (the product's faces are `optional`). A later chart-type lane adds its own tile file and changes no other. Its guards: `tests/browser-tests`' `LookReferencePageBrowserTest` (every tile against its `expect`, both themes, two screens, a clean console) and `web`'s `ChartLookContractTokensTest` (the contract's LA1 and LA12: the engine's token defaults and the product stylesheet's chart tokens against the contract's §3).

**Tests.** The Node suite (geometry and cases, the four states and their sentences, numbers and dates, the invariants I1–I5 and I7 over every chart fixture at widths 240–1,600 by 40 at heights 100, 140, 200, 240 and 480, the fit at the compact and full level boundaries and their neighbours at each valid larger text size (`fit.test.mjs`, #985 R1) and tick text that keeps each tick's value (R2), the caps, the text and the writers, the look table and the look contract's rows, the frozen corpus, and the x label row over the `_layout` fixtures: label-row inputs that are not chart documents, never given to `render` and counted apart from the chart fixtures). `JsRenderedEngineFilesTest` (the names are `LOAD-ORDER.txt`'s lines, every listed file exists and every engine file is listed, the concatenation). In `application` (`charts/`): `ChartTypeRegistryTest` (R-REG — six sets of chart types equal, the enum's channel descriptor equal to the template's node for node, five fixtures per type with the empty case), `JsRenderedIdentityTest` (I6 — the PRODUCT's chart entry's answer byte-identical to `jsRenderedEmit`'s for every chart fixture and frame (#986 D10), I1/I2/I4/I5 over that answer, the on-fill helper's choices equal, small-value tick text read back by the test's own decimal reader), `JsRenderedSourceGuardTest` (R-BAN — none of the 23 banned patterns in the engine's code, markup strings in the string writer only; the product's program is exactly these files in load order plus its entry, the entry clean, the Source counted). `ChartTypeRegistryTest` reads the registry through the product's entry too.

**Types for tests only (#1049, D5; the record's O-17).** A test type is one classic script in the template's form under `src/test/js/types/<name>.js` (a name starting `test_`; it may add a frame of its own), with fixtures under `src/test/fixtures/_types/<name>/*.json`, each a chart fixture plus `expect: {marks}` written by hand. The underscore keeps them out of the chart fixtures, the product's identity index and the registry guard; they reach the test class path only (`co/datapipelines/jsrendered/test/types/`), never a jar or a page. In Node, `engine.mjs`'s `engineWith(names, edit)` loads the engine and the named test types in one context and `typeFixtures(name)` reads their fixtures; `frames.test.mjs`, `trig.test.mjs` and `types.test.mjs` test the frames, the arithmetic and the invariants I1–I5 and I7 over every test-type fixture at the sweep's 175 frames. In `application`, `JsRenderedTestTypesTest` evaluates each test type after the product's program in the sandbox under the product's limits: every emitted test-type picture byte for byte as Node's, the same sweep through the shared checker, and `trig.json` recomputed byte for byte; `JsRenderedSourceGuardTest` scans the test types' files with the 23 R-BAN patterns too. The shared checker bounds an arc of a path by its circle's axis points on the arc, not by its end point alone. A later lane adds a file and a fixture directory and edits no harness function.

### 5.25 `locale`

**Dependencies (internal):** `typesystem`, nothing else. **Dependencies (external):** none of its own; the JSON stack comes with `typesystem`, and the number data is the JDK's CLDR.

**What it is (#1247, the DP Locale design record §4).** The message packs for the deployment's one presentation locale, and the code that loads, checks and prints them. A pack is the shipped messages of one supported tag; `SupportedPresentationLocales` (`typesystem`) is the list of tags. The text it returns is plain: a consumer escapes a whole message once, for the place it prints it.

**Resources.** `/co/datapipelines/locale/messages/` holds exactly three files: `en-US.json`, `ar-AE.json` and `manifest.json`. A pack maps a key to a string, or for a plural message to an object of strings by plural category. The manifest is a JSON array; each entry declares a message with four members: `key`, `kind` (`plain` or `plural`), `arguments` (the names of its placeholders) and `family` (the consumer that owns it). A consumer's lane adds its entries to the manifest and its texts to both packs; a key ships with the consumer that prints it.

**Public API (package `co.datapipelines.locale`):**
- `MessageCatalogs.forLocale(locale)` — the catalog of a supported locale. Its tag must be exactly a supported one; there is no fallback language, and no way to name a path, a raw tag or a class loader.
- `MessageCatalog` — `locale`, `direction`, `key(name)` (the only source of a `MessageKey`) and `message(key, arguments, count)`.
- `TextDirection` — `LTR` or `RTL`; `value` is the HTML `dir` value. It is set in code for each tag, never in a pack.
- `SitePresentations.create(settings)` (#1248) — the deployment's `SitePresentation`, from `PresentationSettings(locale, zone, domestic)`. A consuming Spring module makes one from its validated startup configuration; nothing here knows Spring.
- `SitePresentation` (#1248) — `settings`, `direction`, `validateField(field, shape)`, `format(field, value, rowCurrency)` and `message(key, arguments, count)`. It is immutable and safe to share between threads. A consumer validates each field it projects before it reads a row, so that an empty result is checked too, and then formats each value. `format` returns `DisplayText(text, datetime)`: plain text, and for a date, time or instant the canonical value for an element's machine form.
- `DisplayField`, `DisplayPreset` and `MoneyDescriptor` (#1248) — how one field is displayed; [Type System §13](type-system.md#13-presentation) says what each admits and looks like. `nullable` is the shape's own yes or no: nothing turns a `ColumnSchema`, whose `nullable` may be absent, into a field.
- `CanonicalValue.ofWire(encoded)` (#1248) — a value as `JsonEncoder.encode` returned it.
- `InvalidPresentationField`, `LocalCurrencyUnconfigured`, `PresentationValueMismatch` and `PresentationLimitExceeded` (#1248) — a descriptor the library does not admit; a local amount where no currency is configured; a row's value that is not one of its field; a number of more than `MAX_NUMERIC_DIGITS` (1,024) digits. None has an error code or names the field: the surface that called adds both. None quotes a row's value.
- `PresentationCallError` — every invalid call: a locale without a pack, a value that is not a wire value, an unknown key, the wrong arguments, a count that is missing, negative, passed as an argument, or given to a plain message. It is a programming error without an error code; a surface answers it with its generic 500. Its message names keys and arguments, never an argument's value.

**Substitution.** A placeholder is an ASCII name in single braces: `{name}`. Any other brace in a pack is refused. One pass fills every placeholder; an argument's own braces and markup come out as they went in. A plural message takes a nonnegative whole count, which selects the branch and fills `{count}`, grouped for the pack's locale. English uses `one` for exactly 1, otherwise `other`. Arabic uses `zero`, `one` and `two` for exactly 0, 1 and 2, then reads the remainder by 100: `few` for 3 to 10, `many` for 11 to 99, otherwise `other`.

**Formatting (#1248).** Numbers, dates and currency come from the JDK's CLDR data for the pack's locale, so a Java upgrade can change what a visitor reads; the packaged goldens below are where it shows. A mutable formatter is made for each call, and the process's default locale and time zone are neither read nor changed. A direction mark in a formatter's output is part of the text. A digit limit is checked before a number is expanded.

**The check.** `LocalePacks` refuses a missing or unexpected file, invalid UTF-8 or JSON, a duplicate member, a key that a pack lacks or the manifest does not declare, the wrong shape, a missing or unused plural category, a stray brace, an undeclared placeholder and an unused argument, and reports everything it found at once. The `validateLocalePacks` task runs it over `src/main/resources`; `jar` and `check` depend on that task, so a broken pack is never packaged. The running product checks the packs it was shipped with again, when it first loads them.

**Tests:** unit tests over synthetic plural packs (test resources only, because the shipped packs hold only keys a consumer prints), in a JVM whose defaults are `ar-EG` and `Pacific/Kiritimati`; and `packagedCatalogTest`, a consumer of the built JAR with its own source set (`src/test/packaged/kotlin`) and none of the module's own class or resource directories on its classpath. That suite holds what every type displays in both languages (`PresentationGoldens`), as hand-written text compared code point by code point, and runs it again on eight threads.

### 5.26 `authorization`

**Dependencies (internal):** none. The Kotlin and JDK contract types and semantic checks have no production consumer.

**Resources.** The `auth-contracts/v1` directory holds the offline catalog and writer contracts, synthetic fixtures,
and the independent expected inventory for the current System application. Pure Business metadata ports, value types,
and deterministic fixtures (#1292) live beside them (`BusinessContracts.kt`, `BusinessPorts.kt`, `BusinessFixtures.kt`).
No declaration in this module registers a live route, grants authority, or configures an installation.

**Tests.** The unit suite validates fixtures with the catalog-pinned JSON Schema validator and Jackson BOM.
The integration suite compares the running System application and source inventory with the frozen baseline.

### 5.27 `promotion-test-family`

**Dependencies (internal):** `dependency-contract` only. TEST-ONLY (`testOnlyModules` in root `build.gradle.kts`):
consumers (`web`, `tests/integration-tests`, `tests/browser-tests`) declare it exclusively with `testImplementation`, never on a production
configuration. No Flyway migration, Spring bean, JDBC type, or production classpath entry exists for this module.

**Purpose.** Supplies a synthetic rank-7 composite-key `PromotableFamily` fixture exposed via
`META-INF/services/co.datapipelines.dependencies.PromotableExtensionTestSpi` for generic unit and PostgreSQL
extension-harness proofs (#1290 P01a A4).

**Tests.** Unit tests verify composite-key separation, allowlisted bounded codec, digest, exact pins, local
requirements, and conservative impact/activation facts; integration tests verify PostgreSQL `StandardVersionedAdapter`
semantics and absence from `bootJar`.

### 5.28 `styles`

**Dependencies (internal):** none. **Dependencies (external):** none.

**What it is (#1347, DP Pages P1).** The stylesheets every DP Pages document uses: one status sheet and one sheet for
each of the four preset and accent pairs, each declaring exactly the typed tokens of `ThemeTokens`. A page names a
theme by its fixed wire values; nothing reads a colour, a font or a size from a design.

**Public API (package `co.datapipelines.styles`):** `ThemePreset`, `ThemeAccent` and `Theme`; `PagesStylesheets`
(`status`, `theme(theme)`, `all`, `hashSources`); `PackagedSheet` (the exact bytes, their SHA-256 and the CSP
`sha256-` source). The sheets are inlined unchanged in the isolated sample document, whose policy lists exactly
`hashSources`.

**Tests:** exactly five sheets under `/co/datapipelines/styles/pages/v1/`, each declaring its theme's tokens and no
colour outside them, inlinable unchanged, with each hash recomputed independently from the bytes.

### 5.29 `components`

**Dependencies (internal):** `typesystem`, `locale` (`api`). **Dependencies (external):** FreeMarker (the module's
own classpath-only configuration) and jsoup (the passive-HTML parser).

**What it is (#1347, DP Pages P1).** The closed DP Pages component catalog and the renderer behind it. Templates live
under `/co/datapipelines/components/pages/v1/`; only a fixed catalog identifier selects one, so a design can never name
a path, load a remote template or reach the template registry of `templates`. Auto-escaping is HTML, the API built-ins
are off and lookups are neither localized nor cached across catalogs. Every value is formatted through the isolated
`SitePresentation` it is handed, which also sets the document's `lang` and `dir`; the caller's request locale is never
read for either.

**Public API (package `co.datapipelines.components`):** `ComponentTemplate`, `LayoutTemplate` and `PagesTemplates`
(the inventory); the typed views of `Views.kt`; `PassiveHtml` (the passive subset: allowed elements and attributes,
safe links only); `PngImages` and `BundledLogo` (a bounded PNG check and the bundled logo); `BoundedUtf8Writer`;
`PagesTemplateEngine` and its `TemplateLookupObserver`; `PageDocumentRenderer` (`document`, `fragment`, `status`)
returning `RenderOutcome` (`Html`, `Counted`, `Overflow`, `ValueRejected`).

**Tests:** unit tests for the writer, the passive subset and the PNG check; and `packagedComponentsTest`, a consumer of
the built JAR with its own source set (`src/test/packaged/kotlin`) and none of the module's class or resource
directories on its classpath. It checks the archive inventory, that the engine looks up only catalog paths, `lang`
and `dir` under en-US and ar-AE for every layout and variant, landmarks, bidirectional isolation, inert samples,
htmx configuration order, fragment parity and the exact byte ceiling.

### 5.30 `pages`

**Dependencies (internal):** `components`, `styles`, `typesystem`, `locale`, `dependency-contract`,
`pipeline-contract`. **Dependencies (external):** none of its own.

**What it is (#1347, DP Pages P1).** The DP Pages domain without Spring or storage. One compiler serves validate, save,
receive and release for page and shape designs: it decodes a bounded body, refuses unknown members, resolves shape and
pipeline references through the `DesignResolver` port, describes pipelines through the `SourceReader` port without
executing them, checks the production route reservations and reserved selectors, applies the five execution limits
and returns a typed `CompileResult`. The renderers turn a compiled plan and its values into a document, a fragment or
an isolated saved-sample document. The authority ports carry the policy and protected-selection checks; their stock
implementations refuse.

**Public API (package `co.datapipelines.pages`):** `Pages` (`compiler()`, `renderer()`, `sampleRenderer()`);
`DesignCompiler`, `CompileContext`, `CompileResult`, `CompiledDesign`, `RenderPlan` and the issue and pin types;
`PagesPresentation` and `PagesPresentations`; `PagesText`; `SourceReader`, `LiveReadPolicy` and their request and
outcome types; `PolicyPort`, `ProtectedSelectionPort`, `RequiredReaderUnavailable`, `RefusingPolicyPort` and
`RefusingProtectedSelectionPort`; `PageRenderer`, `SavedSampleRenderer`, `HtmxRuntimeProvider` and
`SampleDocumentPolicy`; `PageRouteReservations`; `PagesErrorCodes`. No public signature names a component model, a
style token or a Locale type; the `pagesApiConsumer` source set, compiled against the built JAR alone, fails on one.

**Resources.** `/co/datapipelines/pages/reservations/v1.txt`, the normalized production route reservations: the
eleven segment roots, the two site files, every platform handler template, the public path patterns and the reserved
authorization templates and namespaces, minus only the marketing pages. `PagesReservationParityTest`
(`tests/integration-tests`) rebuilds the set from the tracked sources and fails on any difference.

**Web.** `ui/PagesHtmxRuntime` implements `HtmxRuntimeProvider` over Web's packaged htmx, and
`config/PagesAuthorityConfiguration` registers the two stock refusing ports as beans. P1 adds no handler, tool or
grant.

**Tests:** unit tests through the public API (the behavior record's examples, every limit at exact fit and one below,
the validation cases, the five-case read decision, the authority ports, the renderer); the `pagesApiConsumer` compile;
and in `tests/integration-tests` the reservation parity, the compiler contexts on a Standalone boot and the
production-authority boot.

## 6. Version Catalog

`gradle/libs.versions.toml` — single source of truth for third-party versions.

```toml
[versions]
# SHAPE ONLY (#827): the values are deliberately NOT reproduced here — this excerpt went
# stale while reading as authority. `gradle/libs.versions.toml` is the one place a version
# literal lives; review the catalog (and bump drivers) there.
kotlin = "<stable>"
spring-boot = "<stable>"
jackson = "<BOM or stable>"
flyway = "<BOM or stable>"

[libraries]
kotlin-stdlib = { module = "org.jetbrains.kotlin:kotlin-stdlib", version.ref = "kotlin" }
jackson-module-kotlin = { module = "com.fasterxml.jackson.module:jackson-module-kotlin", version.ref = "jackson" }
# ... (every dependency declared here, used by ref from build.gradle.kts files)

spring-boot-starter-webmvc = { module = "org.springframework.boot:spring-boot-starter-webmvc" }  # BOM-managed

# Flyway — `app` module only (§3.1 rule 2). Since Flyway 10 the Postgres support is a
# separate artifact; flyway-core alone cannot migrate a Postgres target.
flyway-core = { module = "org.flywaydb:flyway-core", version.ref = "flyway" }
flyway-database-postgresql = { module = "org.flywaydb:flyway-database-postgresql", version.ref = "flyway" }
```

**Redis client:** no explicit entry — `spring-boot-starter-data-redis` brings **Lettuce** as its default client, version-managed by the Spring Boot BOM. Adding a second, separately-pinned Lettuce entry would let it drift from the BOM; if Jedis is ever wanted instead, that is an explicit exclusion + dependency, and a spec change here.

> **Gate G2 — RESOLVED 2026-08-07** (lockfile sub-item closed 2026-08-15, §7.6). Every entry was resolved against `repo1.maven.org` `maven-metadata.xml`, pre-releases rejected, and BOM-managed artifacts (verified by parsing `spring-boot-dependencies:3.5.16` + its 43 imported BOMs) declared version-less. **`gradle/libs.versions.toml` is now the ratified source of truth for versions; the excerpt above is shape-only (#827).** Anchor decisions: Spring Boot 3.5.16 (4.x exists but §11.1 freezes 3.x for v1), Kotlin 2.4.10 (with an empirically-verified conflict-resolution win over the BOM's kotlin-bom 1.9.25 — see the toml comment). `gradle.lockfile` (transitive pinning) landed 2026-08-15 per §7.6. The original G2 procedure is retained below for future catalog changes:
> 1. Resolve the current stable release: `curl -s 'https://search.maven.org/solrsearch/select?q=g:"org.flywaydb"+AND+a:"flyway-core"&core=gav&rows=5&wt=json' | jq -r '.response.docs[].v'` (repeat per artifact; or run `./gradlew dependencyUpdates` once the build exists).
> 2. Reject anything that is not a released stable version — **no ranges, no `+`, no `latest.release`, no SNAPSHOT, no RC/M/beta** (§6.1, and the project-wide version-pinning rule).
> 3. Check BOM-managed artifacts are **not** pinned here at all: anything the `spring-boot` BOM manages (Jackson, Micrometer, Lettuce, HikariCP, the Spring modules) takes its version from the BOM. A local pin that disagrees with the BOM is a silent runtime-incompatibility source. The one exception is the qualified JDBC drivers (#834): H2, SQLite, MySQL, SQL Server, Oracle and PostgreSQL are held at their qualified versions with `strictly` constraints in the catalog and the common conventions until they are requalified (#1036, #1085); every other BOM-managed artifact stays version-less.
> 4. Verify JDK 21 compatibility for each pinned artifact, then commit `gradle.lockfile` (§6.1) in the same commit as the catalog.
> 5. Record the date the catalog was verified in the change log below.
>
> The excerpt is shape-only on purpose: `gradle/libs.versions.toml` is the one place a version literal lives, so a catalog review (or a driver bump) cannot be misled by a stale copy of this page.

### 6.1 Versioning rules

- **Pin every dependency to an exact version.** No ranges, no `+`, no SNAPSHOT in production.
- **Upgrade deliberately.** Dependabot or Renovate can open PRs, but no auto-merge.
- **Track security advisories.** GitHub Dependabot alerts + Snyk (or equivalent) on the repo.
- **Lockfile committed.** Gradle generates `gradle.lockfile` for repeatable builds (§7.6).

---

## 7. Build Conventions

### 7.1 `CommonConventionsPlugin`

Applied to every module. Configures:

```kotlin
class CommonConventionsPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.plugins.apply("org.jetbrains.kotlin.jvm")
        project.plugins.apply("io.spring.dependency-management")

        project.extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_21
            targetCompatibility = JavaVersion.VERSION_21
        }

        project.extensions.configure<KotlinJvmProjectExtension> {
            jvmToolchain(21)
            compilerOptions {
                freeCompilerArgs.add("-Xjsr305=strict")
                // NOTE (2026-08-07): -Xcontext-receivers deliberately NOT set — the flag
                // was removed from the Kotlin compiler in 2.2 and is a hard error on 2.4.x.
                // Its successor (-Xcontext-parameters) is unused by v1.
                allWarningsAsErrors = true           // strict
            }
        }

        project.dependencies {
            testImplementation(libs.junit.jupiter)
            testImplementation(libs.mockk)
            // Kotest ASSERTIONS only — deliberately NOT kotest-runner-junit5 (2026-08-08).
            // The runner registers a second JUnit Platform TestEngine in every test JVM;
            // with zero Kotest spec classes it discovers nothing but participates in
            // result reporting, and it has open Gradle 9 incompatibilities that surface
            // as truncated test-result stores (intermittent EOFException in
            // SerializableTestResultStore). §7.4's convention is JUnit 5 as the platform,
            // Kotest as the assertion library. A module that wants Kotest SPECS adds the
            // runner to its own build file and owns that engine's Gradle compatibility.
            testImplementation(libs.kotest.assertions)
        }

        project.tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            testLogging {
                events("passed", "skipped", "failed")
                showExceptions = true
                showCauses = true
            }
        }
    }
}
```

### 7.2 JVM target

- **JDK 21** (current LTS as of 2025). Use virtual threads (`Project Loom`) for blocking-IO work in v1.1+.
- Toolchain configured in Gradle; the build fails if the wrong JDK is used (rather than silently producing Java 17 bytecode).

### 7.3 Linting / formatting

- **ktlint** via plugin, enforced on build. No code merges with ktlint violations.
- **detekt** for static analysis. Configured in `detekt.yml`. Some rules relaxed where they conflict with Kotlin idioms.
- Pre-commit hook runs `./gradlew ktlintCheck detekt` (optional but recommended).

### 7.4 Test conventions

- **JUnit 5** as the platform.
- **MockK** for mocking (idiomatic for Kotlin, vs. Mockito which requires extra setup for final classes).
- **Kotest** for assertion library (more expressive than JUnit's built-in).
- **Testcontainers** for integration tests requiring real databases.
- Test file naming: `*Test.kt` for unit tests, `*IntegrationTest.kt` for integration tests (different Gradle task).
- Test source root convention: unit tests in each module's `src/test/kotlin`. Cross-module integration tests live in `tests/integration-tests/src/test/kotlin` — there is **no per-module `src/integrationTest` source set in v1**; the root `integrationTest` task simply depends on `:tests:integration-tests:test`. A module needing module-local integration tests (e.g. against a Testcontainer) puts them in its own `src/test/kotlin` with a `*IntegrationTest` name; the `verifyTestsExecuted` guard scans `src/test/kotlin` only, so tests placed anywhere else are unguarded — don't.

### 7.5 Build commands

```
./gradlew build                       # everything: compile, test, lint
./gradlew test                        # unit tests only
./gradlew integrationTest             # integration tests
./gradlew :modules:dag:test           # one module's tests
./gradlew bootJar                     # produce executable app JAR
./gradlew -Poracle build              # build with Oracle driver bundled
./gradlew -Pmysql build               # build with MySQL driver bundled
./gradlew clean build                 # full rebuild
```

### 7.6 Dependency locking

Every module — and buildSrc itself — resolves dependencies against a committed
`gradle.lockfile`. Locking covers **all configurations**
(`lockAllConfigurations()`) in **STRICT** mode, applied by
`CommonConventionsPlugin` to every module and declared directly in
`buildSrc/build.gradle.kts` (an included build is not reached by the main
build's locking). A resolution that drifts from the lock — a version bump, a
new or removed dependency, a shifting transitive — **fails the build**. This is
the mechanical twin of §6: the catalog records what we ASK for, the lockfile
records what was actually RESOLVED, and STRICT mode additionally fails on any
locked configuration with no recorded lock state, so a newly added
configuration cannot escape silently.

- Maintenance procedure (the only way locks may change): DEVELOPMENT.md §6.2 —
  `./gradlew resolveAndLockAll --write-locks`, then review and commit the diff
  with the dependency change that caused it.
- `resolveAndLockAll` is the documented "lock all configurations in a single
  build execution" pattern (docs.gradle.org dependency_locking); the built-in
  `dependencies` task resolves only one project's configurations, so each
  project registers its own copy.
- Exactly two artifacts are excluded from lock validation, both declared with
  their reason in `modules/datasources/build.gradle.kts`: the §5.4.1
  flag-gated drivers `ojdbc11` and `mysql-connector-j`. One committed lockfile
  cannot validate both the default build and `-Poracle` / `-Pmysql` builds.
- The root project locks too (STRICT, same `resolveAndLockAll` flow, declared
  directly in the root `build.gradle.kts`): it resolves the `kover` aggregation
  configuration for the cross-module coverage report (§7.7).

### 7.7 Coverage (Kover)

Every module gets the Kover plugin (`org.jetbrains.kotlinx.kover`, pinned in
the catalog) from `CommonConventionsPlugin`. The root project applies it too
and merges the modules into an aggregated report via `kover(project(...))`
dependencies — wired **reactively** through
`pluginManager.withPlugin("org.jetbrains.kotlinx.kover")` (012/F3), so a new
module joins the aggregate automatically and a subproject without the Kover
plugin cannot break root resolution. `tests/integration-tests` is
deliberately excluded from the ROOT aggregate: pulling its Testcontainers
tests into the report's task graph made `koverHtmlReport` need a Docker
daemon, and its integration coverage would break comparability with the
unit-only 2026-08-15 baseline the coverage floors derive from. Its own
module-level report still exists; only the root aggregate excludes it.
`./gradlew koverHtmlReport` produces per-module reports plus the aggregate.

`check` depends on `koverVerify`. Each module carries a minimum **line
coverage** floor in `COVERAGE_FLOORS` (CommonConventionsPlugin): the module's
measured baseline from the first Kover run (2026-08-15) minus 2 points,
rounded down. Floors are a regression tripwire, not a coverage target — raise
one only when coverage genuinely improved; never lower one to force a build
green. A module absent from `COVERAGE_FLOORS` **fails configuration** unless
it is in `NO_COVERAGE_FLOOR_ALLOWLIST` with its reason — currently only
`tests/integration-tests` (no main sources).

Escape hatch: `-Pkover.off` runs tests without the coverage agent attached
(for timing-sensitive diagnosis). The flag also skips the floor rules and the
`check`→`koverVerify` wiring — with instrumentation off there is no coverage
data, so a registered floor would fail on absent data. It is for targeted
diagnosis, not for making a red build green: the floors still enforce on
every normal build.

### 7.8 Architecture-as-tests (Konsist)

House layering rules that previously existed only as prose are encoded as
Konsist tests (pinned in the catalog, TEST dependency only):

- `modules/web` — `RequiredScopeKonsistTest`: every HTTP handler on a
  `@RestController` declares `@RequiredScope`. Deliberately redundant with the
  reflection-based `RequiredScopeCoverageTest`: one proves it on the live
  classpath, the other statically from sources.
- `tests/integration-tests` — `ArchitectureGuardTest`, scanning every module's
  production sources from the cross-module suite:
  - no field injection (`@Autowired` on properties/fields) — constructor
    injection only;
  - no DI stereotypes — no class, interface, or `object` carries `@Service`,
    `@Component`, or `@Repository` (zero allowlist; every bean is an explicit
    `@Bean` method, §8.4);
  - **every `@Transactional` names the metadata transaction manager** (056,
    §8.5) — a bare one fails the build. This replaced the pre-056 outright ban,
    which was correct while there was no transaction manager at all. The check
    is a source text scan rather than an annotation walk, so it can name file
    and line and cannot be satisfied by a constant that reads as bare on the
    page; it asserts non-vacuity first, because a scan that finds nothing would
    otherwise pass forever;
  - **nothing below the surfaces imports a web or MCP type** (056, §5.13):
    `application` and every domain module are refused
    `co.datapipelines.web.*` / `co.datapipelines.mcp.*` imports. Gradle's
    `verifyModuleDependencies` enforces the declared EDGES; this enforces the
    source-level rule, names the offending import, and would still fire on a
    type reached through some future transitive edge;
  - the production scope itself is non-empty, and the layering scan actually
    covers `modules/application` (a guard scanning nothing proves nothing).

Konsist lives in existing test source sets only — no dedicated Gradle module.

ZXing Core is an independent QR decoder used by `modules/auth` unit tests and `tests/browser-tests` browser tests (`testImplementation` in both). The product encodes its own setup image and carries no ZXing dependency.

---

## 8. Spring Boot Conventions

### 8.1 Persistence layer: NamedParameterJdbcTemplate

**Decision: `NamedParameterJdbcTemplate` exclusively. No JPA, no Hibernate, no Exposed.**

Reasons:
- **Predictable SQL.** Every query is explicit SQL — no generated SQL, no N+1 surprises, no lazy-loading traps. What you write is what runs.
- **Named parameters** (`:start_date`, `:pipeline_id`) are far more readable than positional `?` for queries with 5+ parameters.
- **Full control** over type mapping, JSONB handling, array columns. No fighting the ORM.
- **Lighter** — no Hibernate dependency, no second-level cache, no entity manager.
- **Spring-native** — `NamedParameterJdbcTemplate` is part of Spring JDBC, auto-configured by Spring Boot.

**Where repositories live:** in the module that owns the entity, never in `web` and never in a shared persistence module — see the §3.1 persistence-ownership rule for the full mapping and the Flyway/Redis boundaries. Each owning module takes `spring-boot-starter-jdbc`; the `DataSource` bean itself is app-level.

Pattern per module (`pipeline-contract`; declared as a `@Bean` in the consuming
configuration — no `@Repository` stereotype, §8.4):
```kotlin
class PipelineRepository(private val jdbc: NamedParameterJdbcTemplate) {

    fun findById(id: UUID): Pipeline? =
        jdbc.query(
            "SELECT * FROM pipelines WHERE id = :id AND is_deleted = FALSE",
            mapOf("id" to id),
            PipelineRowMapper
        ).singleOrNull()

    fun create(pipeline: Pipeline): Pipeline =
        jdbc.queryForObject(
            """INSERT INTO pipelines (id, name, display_name, description, owner_id)
               VALUES (:id, :name, :displayName, :description, :ownerId)
               RETURNING *""",
            mapOf(
                "id" to pipeline.id,
                "name" to pipeline.name,
                "displayName" to pipeline.displayName,
                "description" to pipeline.description,
                "ownerId" to pipeline.ownerId
            ),
            PipelineRowMapper
        )!!
}
```

See [Metadata DB spec §6](metadata-db.md#6-data-access-pattern-namedparameterjdbctemplate) for the full pattern.

### 8.2 Module auto-configuration

Modules that provide Spring beans expose them via a `@AutoConfiguration` class in `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`. This lets `app` pull in module configuration without explicit `@Import` per module.

Example (`templates` module):

```kotlin
@AutoConfiguration
@ConditionalOnClass(TemplateEngine::class)
@EnableConfigurationProperties(TemplatesProperties::class)
class TemplatesAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    fun templateEngine(registry: TemplateRegistry, props: TemplatesProperties): TemplateEngine =
        TemplateEngine(registry, props)
}
```

### 8.3 Configuration properties per module

Each module exposes typed configuration:

```kotlin
@ConfigurationProperties(prefix = "datapipelines.templates")
data class TemplatesProperties(
    val cacheSize: Int = 1000,
    val renderTimeoutMs: Long = 10_000
)
```

Key names, defaults, and env-var bindings are defined **once** in [configuration.md](configuration.md) (D8); the snippets here are shape illustrations, not a second definition. Composed into `application.yml` in `app`:

```yaml
datapipelines:
  templates:
    cache-size: 2000
    render-timeout-ms: 5000
  staging:
    h2:
      max-memory-mb: 2048
  executor:
    max-parallel-nodes: 8
  auth:
    jwt:
      ttl-hours: 12
```

### 8.4 Beans and DI

- **Constructor injection only.** No `@Autowired` on fields (per the user's global rules).
- **Zero DI stereotypes.** No production class carries `@Service`, `@Component`,
  or `@Repository` — every bean is declared explicitly as a `@Bean` method in the
  module's `@Configuration` class (auth: `AuthConfiguration`; engine/domain
  repositories: `EngineConfiguration` / `DomainConfiguration` where their
  consumers are already wired; templates: `TemplatesConfiguration`). Component
  scanning stays on, but the only annotated production classes are
  configurations (`@Configuration` / `@AutoConfiguration`),
  `@ConfigurationProperties`, and the web edge (`@Controller`, `@RestController`,
  `@ControllerAdvice`). Enforced by `ArchitectureGuardTest` (§7.8).
- **Transactions:** see §8.5 — `@Transactional` is allowed since 056 and must
  always NAME its manager.
- **Open classes**: Spring's `kotlin-spring` plugin opens `@Configuration`
  classes and `@Transactional` ones that need CGLIB proxying. No manual `open`
  keyword required — and §8.5 explains why that is not a detail.

### 8.5 Transactions (056, ARCH-AUDIT S3 / ruling R6)

**One transaction, one database.** There is exactly ONE Spring transaction
manager, `metadataTransactionManager` (declared in `app`'s
`TransactionConfiguration`, over the metadata `DataSource`), and N Hikari pools
for CUSTOMER databases which are not Spring transaction resources and must
never become one. No XA, no JTA, no two-phase commit. The full consistency
model, including what a partially-failed pipeline leaves behind, is
[dag-executor §16](dag-executor.md#16-consistency-model).

Four rules, each mechanical:

1. **The manager is always named:**
   `@Transactional("metadataTransactionManager")`, never bare. A bare one binds
   to whichever manager Spring finds — correct by accident with one manager, a
   trap with two, and silent about which database it means either way.
   `ArchitectureGuardTest` (§7.8) fails the build on a bare one.
2. **Transactions live on the service layer**, never on a repository or a
   controller. First-choice atomicity is still a single data-modifying CTE (the
   `PipelineRepository` stance, unchanged); the annotation is for a unit of
   work that genuinely spans statements. Two writes that are ALTERNATIVES
   selected by a caught constraint violation are not such a unit — see
   `PipelineService.discard` and `PipelineService.update`, both deliberately
   un-annotated with the reasoning on their KDoc.
3. **No customer-datasource I/O inside a metadata transaction.**
   `ConnectionLease` refuses to lease while a transaction is active on the
   thread, with the catalogued `datasource.lease_in_transaction`.
4. **Rollback is proven, not assumed.** `@Transactional` needs a CGLIB proxy; a
   Kotlin class is final unless `kotlin("plugin.spring")` opens it, and an
   advice that cannot be applied produces **no error and no transaction**.
   `TransactionRollbackE2eTest` asserts two writes plus a throw persist nothing,
   with a commit control beside it so the assertion cannot pass vacuously.

`PromotionReceiveService`'s explicit `TransactionTemplate` (055) remains valid:
it is the same manager, demarcated in code rather than by annotation.

---

## 9. Test Categories

### 9.1 Unit tests

- Live in `src/test/kotlin` of each module.
- Run on every `./gradlew build`.
- Fast (target: full unit test suite < 60 seconds).
- No Spring context (use plain Kotlin test setup, manual DI).
- Mock external dependencies.

### 9.2 Integration tests

- Live in `tests/integration-tests/src/test/kotlin` (cross-module), or in the owning module's `src/test/kotlin` named `*IntegrationTest` (module-local, e.g. against a Testcontainer) — see §7.4; no per-module `src/integrationTest` source set exists in v1.
- Cross-module suite runs on `./gradlew integrationTest` (delegates to `:tests:integration-tests:test`); module-local ones run with the module's normal `test` task.
- Slower; use real databases (Testcontainers), real H2, real HTTP layer.
- Cover: end-to-end pipeline execution, MCP tool calls, REST endpoints, SSE streams.
- **One container per module per test JVM, not one per suite** (round 060): each module's suites share a `SharedPostgres`/`SharedRedis` singleton started and reset on first touch; `app` and the E2E module migrate through the first context's Flyway, the domain modules apply the shipped migrations once over JDBC (§3.1 rule 2 keeps the Flyway dependency in `app`). Sharing is safe by rule, and the rule is load-bearing: **each spec cleans the tables it touches** (`TRUNCATE ... CASCADE` + re-seed), seeds carry suite-unique identities, suites with global or exact-set assertions reset via the module's clean helper before seeding, and partial-migration suites take a scratch *database* on the shared container. Suites that legitimately need isolated deployments keep their own containers (the promotion E2E pair). Verified by shuffled-method-order runs (two seeds, `DEVELOPMENT.md` §9.3); adding a suite that relies on a fresh container instead of cleaning will fail those runs.

### 9.3 Smoke tests

- Live in `app` module.
- Run on every `./gradlew build` (full Spring context loads, smoke-tests critical endpoints).
- Run before deployment.

### 9.4 Performance / load tests

- Live in `tests/performance/` (separate directory).
- Run on demand, not in CI fast path.
- Use JMeter or k6 scripts.

---

## 10. Documentation Conventions

### 10.1 Specs

- Live in `docs/` (this directory).
- One spec per file.
- Versioned (status: v1 frozen, additive-only).
- Cross-referenced via Markdown links.

### 10.2 KDoc

- Every public class, function, and property has KDoc.
- KDoc explains **what** the API does and **why**, not **how** (the code is the how).
- Examples for non-trivial APIs.

### 10.3 README per module

Each `modules/{name}/README.md` is one page:
- What the module does.
- Its public API.
- Its dependencies.
- How to test it locally.

---

## 11. Stability Promise

### 11.1 Frozen in v1

- The module list (the 10 modules + integration tests).
- The dependency direction — specifically the **allowed-dependency table in §4.2**, which is the normative form. Adding an edge is a spec change, not a build-file change.
- Persistence ownership (§3.1): repositories in their owning module, Flyway only in `app`, Redis only in `dag` and `web`.
- The version catalog as the single source of dependency versions.
- Kotlin + JDK 21 as the language/runtime baseline.
- Spring Boot 4.x as the application framework.

### 11.2 Not frozen

- Specific third-party versions (updated deliberately per §6.1).
- Internal class names (only public API is the contract).
- Test framework choice (could evolve — Kotest + MockK is v1 default).
- Build commands (could evolve with Gradle versions).

---

## 12. Open Questions / Future Additions

Out of scope for v1:

- **Module extraction**: publishing `typesystem` to Maven Central for clients to consume (typed client SDKs).
- **Gradle version catalogs merging**: when the project grows, split catalogs per concern (database drivers, web libs, etc.).
- **Build performance**: Gradle configuration-cache, build-cache sharing across CI runs.
- **Multi-platform (KMP)**: extract `typesystem` to a KMP module so the same types can be consumed by JS / .NET (via tooling) for client SDKs. Probably never needed.
- **Polyglot modules**: if we add Python SDK or CLI, separate `python/` directory at root, not in `modules/`.

---

## 13. Verification Checklist

### 13.1 Implementation gates (must be closed before the first build lands)

These are the two items this spec deliberately does **not** resolve on paper. Each has an exact check; neither may be closed by recall.

- [x] **G1 — MCP SDK coordinates** (§5.8): **resolved 2026-08-07** — `io.modelcontextprotocol.sdk:mcp-core:2.0.0` + `mcp-json-jackson2:2.0.0`, Streamable HTTP transports confirmed by jar inspection; see the resolved gate note in §5.8.
- [x] **G2 — version catalog vs Maven Central** (§6): **resolved 2026-08-07** — all entries verified, BOM-managed artifacts version-less, `gradle/libs.versions.toml` is the ratified source. Lockfile sub-item **closed 2026-08-15** (§7.6): committed `gradle.lockfile` per module + buildSrc, STRICT mode.

### 13.2 Build checklist

Before considering the module structure "ready":

- [ ] `./gradlew build` succeeds from clean state.
- [ ] The §4.2 allowed-dependency verification task passes (no module declares an edge outside its row).
- [ ] `./gradlew -Poracle bootJar` produces a JAR containing `ojdbc11`; the default `bootJar` does not.
- [ ] A driver mounted read-only into `/app/lib/` is picked up at runtime with the image's `LOADER_PATH=/app/lib,/opt/graaljs` (§5.4.1).
- [ ] Flyway migrations live only in `app`; no other module declares a Flyway dependency.
- [ ] Only `dag` and `web` declare a Redis dependency.
- [ ] All unit tests pass.
- [ ] All integration tests pass.
- [ ] ktlint and detekt clean.
- [ ] `./gradlew bootJar` produces an executable JAR.
- [ ] `java -jar app/build/libs/datapipelines-app-*.jar` starts the app and serves `/health`.
- [ ] Every module has a README.
- [ ] Every module's public API has KDoc.
- [ ] Version catalog has exact versions for every dependency (no `+`, no SNAPSHOT).
- [x] Gradle lockfile committed (§7.6 — per-module `gradle.lockfile`, STRICT mode, 2026-08-15).
- [ ] No internal module depends on `app` (one-way dependency).
- [ ] `tests/integration-tests` runs end-to-end pipeline against a real PG container.

---

## Appendix A: Change Log

| Date | Version | Author | Change |
|---|---|---|---|
| 2026-12-26 | v1.NEXT | #1348 | §§4.1–4.2 add the application dependency on pages. |
| 2026-12-26 | v1.NEXT | #1239 | **§5.7 `auth`:** gains `spring-security-oauth2-authorization-server`, versionless under the Security BOM, for the OAuth issuer's endpoint filters and converters. Boot's authorization-server starter stays absent. No module edge. |
| 2026-12-24 | v1.NEXT | #834 | **§§5.7, 5.9, 5.10, 5.11, 6 and 11.1.** Spring Boot 4.1 dependency names. §5.7 `auth`: internal session JWTs now use `com.nimbusds:nimbus-jose-jwt` (HS256); the OAuth2 client starter is `spring-boot-starter-security-oauth2-client`; `spring-boot-starter-mail` with the BOM-managed `org.eclipse.angus:jakarta.mail` for the outbound notices. §5.9 `web`: `spring-boot-starter-webmvc`, plus `spring-boot-jackson2` to keep Boot's Jackson 2 `ObjectMapper`. §5.10 `app`: `spring-boot-starter-webmvc`, and `spring-boot-starter-flyway` beside the Flyway artifacts. §5.11 `tests/integration-tests`: the Testcontainers 2 module names. §6: the `spring-boot-starter-webmvc` catalog entry is BOM-managed, and the BOM-pin rule names its one exception, the qualified JDBC drivers held with `strictly`. §11.1: the frozen decision moves from Spring Boot 3.x to Spring Boot 4.x as the application framework. No module edge. |
| 2026-12-16 | v1.NEXT | #1290 | **§§3, 3.1, 4.1, 4.2 and 5.27.** Add the test-only `promotion-test-family` module (`dependency-contract` only, `testOnlyModules`) consumed by `testImplementation` in `web` and `tests/integration-tests` for the rank-7 promotion extension proof. §§4.1, 4.2 and 5.11: `tests/integration-tests` also declares `web`, `auth`, `pipeline-contract` and `dependency-contract`, test-only. |
| 2026-12-15 | v1.NEXT | #1286 | **§5.13:** `application/transition` — the transition service, final revalidation and bounded write recovery worker; `web` wires only the `WriteRecoveryRuntime` façade. No module edge. |
| 2026-12-15 | v1.NEXT | #1284 | **§§3, 3.1, 4.1, 4.2, 5.11 and 5.26.** Add the layer-zero `authorization` module with offline contracts and a test-only System inventory consumer. |
| 2026-12-12 | v1.37 | 1237 (#1237, management member MFA, round 6) | **§7.8:** document the ZXing Core test-only dependency for independent MFA QR decoding. |
| 2026-12-11 | v1.36 | 1236 (#1236) — renumbered at sync after #1248's v1.35 | **§3.1 rule 2, §5.10:** the application's database login cannot alter the schema; `app` compiles against `flyway-core`. |
| 2026-12-11 | v1.35 | 1248 (#1248, DP Locale typed presentation) | **§5.25:** `locale` gains the typed display — `SitePresentations`, its field descriptors, values and errors. `typesystem` becomes an `api` dependency, because a descriptor names a `LogicalType`. No new module or edge. |
| 2026-12-11 | v1.34 | 1247 (#1247, DP Locale message packs) | New layer-1 module `locale`, the shipped message packs of the presentation locale (§3 list and matrix row, §4.1 box, §4.2 row `typesystem` and note, new §5.25). No consumer declares it yet. |
| 2026-12-11 | v1.33 | 1229 (#1229) | **§5.1:** the shared DuckDB JDBC guard includes standing refusals for reviewed engine capabilities. |
| 2026-12-09 | v1.32 | 1142 (#1142, js-rendered build verification) | **§5.24.** The Node tasks await their process trees on cancellation, timeout or a wait failure. A later run reaps the recorded processes before writing its log. |
| 2026-11-26 | v1.31 | 1131 (#1131, js-rendered, the owner's 2026-11-24 ruling) | **§5.24:** the minimal per-side inset — `cartesian.insets` caps the cartesian `minimal` level's inset at a quarter of each side (`min(max(edge, kept), W/4)` horizontally, `min(max(edge, kept), H/4)` vertically), the `bare` frame's fit rule uses the same horizontal inset, and the `polar`/`none`/`radial` frames keep the single `max(edge, kept)`; the kept reach and dot scaling (#1128) are unchanged. No new module, edge or dependency. |
| 2026-11-26 | v1.30 | 1128 (#1128, js-rendered L10) | **§5.24:** the kept reach: `cartesian.keep`, the frames' `reach: {asked, kept}`, smaller dots and rings where needed, the bare frame's value clear of its dot, and reach kept at the left with axes; tested by `kept-reach.test.mjs`. Next free version after #1097's v1.29; its `pad` documentation is retained. No new module, edge or dependency. |
| 2026-11-24 | v1.29 | 1097 (#1097, documentation of #1066, js-rendered G7) | **§5.24:** the cartesian layout part's fourth optional member `pad` (`12-cartesian.js`): the form it is allowed on, the quarter rule, `hand.pad`, the test type `test_bubbles`. No code, module, edge or dependency changes. |
| 2026-11-22 | v1.28 | 1064 (#1064, js-rendered T13) | **§4.2, the note under it (`js-rendered`):** `web` serves the datapipelines-dashboard client, `/js/datapipelines.js` and `/css/datapipelines.css`, joined by `ui/ClientLibraryConfig` from the engine's files in `JsRenderedEngineFiles`' order, the runtime's five files and the six stylesheets. No new module, edge or external dependency. |
| 2026-11-21 | v1.27 | 1051 (#1051, js-rendered G3) — renumbered at the spec merge after #1052's v1.26 | **§5.24:** the other axis forms — the cartesian layout part's optional `rows`, `second` and `x.edges` members (`12-cartesian.js`), the second axis's ticks (`A.secondAxis`, `11-axes.js`) and `exp10` (`07-scales.js`); the frame `bare` (`18a-bare.js`) and its fit rule `JsRendered.bare.fits`; five test types and their tests. No new module, edge in the map or external dependency. |
| 2026-11-21 | v1.26 | 1052 (#1052, js-rendered G4) | **§5.24:** the index's second form and `JsRendered.lookup` (`21-lookup.js`): a mark found by its own shape; the test type `test_marks`. No new module, edge in the map or external dependency. |
| 2026-11-21 | v1.25 | 1049 (#1049, js-rendered G1) | **§5.24:** frames — the registry and the shared legend placement (`18-frames.js`), the `polar` and `none` frames, `render` cut into the frame, `legendOf` and `indexOf`; the engine's own sine, cosine and arc (`17-trig.js`); types for tests only (`src/test/js/types/`, `src/test/fixtures/_types/`), emitted under `_types/` with `types-index.txt`, `trig.json` and `sweep.json`, and their guard `JsRenderedTestTypesTest`. No new module, edge in the map or external dependency. |
| 2026-11-16 | v1.24 | 991 (#991, js-rendered F7) | **§5.24:** the look reference page (`src/reference/`, in no jar and behind no route), its task `jsRenderedReference` and the consumable configuration of that name; its two guards. **§5.12:** `tests/browser-tests`' `lookReference` test configuration takes that directory over the existing `js-rendered` edge. No new module, edge in the map or external dependency. |
| 2026-11-15 | v1.23 | 987 (#987, js-rendered F3) | `web` declares `js-rendered` from main sources (§4.1 box and diagram, §4.2 row and the note under it): `ui/JsRenderedAssetConfig` serves the chart engine's files to the page, the same files the server draws with. `tests/browser-tests` declares `js-rendered` from its tests only (§4.1 diagram, §4.2 row, §5.12): the page's engine files against the module's bytes, and Node's emitted results against the page's draw (`jsRenderedTestData`). No new module or external dependency. |
| 2026-11-15 | v1.22 | 986 (#986, js-rendered F2) | `application` declares `js-rendered` from main sources (§4.1 box and diagram, the note under §4.2): `JsRenderedChartEngine`, the `ChartEngine` port's implementation. **§5.15:** `JavaScriptProgram` and `JavaScriptEngine.call`, the entry for trusted product code. **§5.20:** the save has two layers (the library support table and its warnings are gone, O-13); the `ChartEngine` port, the chart judge behind the `RenderedStateCheck` seam, and `ChartType` / `ChartPositions` driving the save rules, the columns, the bindings and the schema files. **§5.24:** the engine files are loaded by the chart entry; F1's guards read the product's entry. No new module, edge in the map or external dependency. |
| 2026-11-15 | v1.21 | 985 (#985, js-rendered F1) | New layer-0 module `js-rendered`, the chart engine (§3 list and matrix row, §4.1 box, §4.2 row *(none)* and note, new §5.24); `application`'s row and diagram gain `js-rendered`, declared from its tests only so far (the three chart guards, through the module and its `jsRenderedTestData` configuration). |
| 2026-11-14 | v1.20 | 957 (#957, dp-lake P6) | `lake` declares `scheduler` (§4.1 diagram edge, §4.2 note, §5.21; the §4.2 row already allowed it) for the system-job seam; db-scheduler stays the scheduler's `implementation` dependency. §5.21 gains the maintenance runs' public API. No new module, no new external dependency. |
| 2026-11-14 | v1.19 | 669 (#669) | §5.12's design rule: a local `build`/`check` still runs `:tests:browser-tests:test`; CI's gate job (like `scripts/gate.sh`) excludes it and compiles its classes, and CI's `browser` job runs it in three shards (`BrowserShards`, buildSrc). The old "CI's build step lists it; every gate log shows it" stopped being true at the 2026-10-09 gate ruling and at #669. |
| 2026-11-12 | v1.18 | 756 (#756) | New TEST-ONLY layer-0 module `log-capture` (§3, §3.1, §4.1, §4.2 row and note, §4.3, §5.23): the one shared Logback snapshot capture replaces nine module-local `SnapshotListAppender` copies; the nine capturing modules declare it with `testImplementation` alone, and `verifyModuleDependencies` refuses any non-test edge into it. No production dependency change. |
| 2026-11-08 | v1.17 | 860 (#860) | §5.20: the `chart` kind v1's schema, save-rule, support-table and column classes; the `RendererConfigValidator` row no longer names a Plotly shape check (the kind is retired). |
| 2026-11-06 | v1.16 | 818e (#818) | §5.6: the dedicated reader-lease scheduler and its datasource port, without a module dependency change. |
| 2026-11-05 | v1.15 | 818d (#818) | §5.6: the pool reaper ticks on its own scheduler, `poolReaperTaskScheduler` (one daemon thread, `dp-reaper`), declared in `web`'s `PoolReaperSchedulingConfiguration`; every other `@Scheduled` job stays on `dp-scheduled`. Still exactly one `@EnableScheduling`. No module or dependency change. |
| 2026-11-06 | v1.14 | #708 | §5.10 `app` gains `micrometer-registry-prometheus` (`runtimeOnly`) — the registry is a deployment concern, so library modules keep `micrometer-core` only; §5.18's selector-pool line names the renamed gauge `datapipelines.parameters.selectors.abandoned` (the un-prefixed name broke observability §4.1's prefix rule). |
| 2026-11-04 | v1.13 | 827 (#826) | §6's catalog excerpt is SHAPE ONLY — the literal versions are gone (they had staled while reading as authority: the excerpt carried kotlin 1.9.24 / spring-boot 3.3.2 / a then-current duckdb-jdbc line, against the toml's ratified values). `gradle/libs.versions.toml` is the one place a version literal lives; the G2 note and §6.1 say so. No dependency, module or code change. |
| 2026-11-04 | v1.12 | 798 (#798, dp-lake P3) | `lake` declares `auth` (§4.1 diagram edge, §4.2 note, §5.21; the §4.2 row already allowed it) for `AuditEventSink`; §5.21 gains the table definitions' public API ([Lake](lake.md)). No new module, no new external dependency. |
| 2026-11-04 | v1.11 | 795 (#795, dp-lake P1) | §5.5 `staging`: external dependency `org.duckdb:duckdb_jdbc` and the DuckDB staging engine's public classes ([Staging §8.5](staging.md#85-the-duckdb-engine)). No new internal edge: `StagingEngine` moved into `typesystem`, which `staging` already depends on. Renumbered at merge after #816’s v1.10. |
| 2026-11-03 | v1.10 | 816 (#816) | §5.1: `typesystem` gains the package `co.datapipelines.typesystem.jdbc` — the TEMPORARY raw-text author-SQL guard and its JDBC decorator ([Datasources §5.8](datasources.md#58-the-author-sql-guard-on-duckdb-and-lake-leases)), shared by `datasources` and DuckDB `staging`. No dependency edge changes. Additive. |
| 2026-11-02 | v1.9 | 785 (#785, dp-lake P2) | New module **`lake`** (§3, §3.1, §4.1 layer 4, §4.2 row, new **§5.21**): the managed lake's catalog core. Its §4.2 row is the dp-lake design record's edge set (`typesystem`, `persistence`, `datasources`, `staging`, `pipeline-contract`, `scheduler`, `auth`); P2 declares three. `web` gains the edge `lake` for the after-Flyway boot check. The root `allowedInternalDependencies` map moves with the table (`verifyModuleDependencies`). |
| 2026-10-26 | v1.8 | 721 (#721) | §4.1/§4.2/§5.12: `tests/browser-tests` gains the internal edge `web` (`testImplementation`, a direct edge per the §4.2 rule — not `api` leakage through `app`) so `SiteShotsRailOrderTest` can pin the screenshot driver's rail table against `AppNav.ITEMS`. The root `allowedInternalDependencies` map and the §4.2 row move together (`verifyModuleDependencies`). Test-scope only: no production edge, public API or runtime change. |
| 2026-10-24 | v1.7 | 442b (#442) | §5.16: `scheduler` gains `thymeleaf-spring6` (BOM-managed, already on `auth`'s and `web`'s class paths — the scheduler's lock gains its four lines) for the notice templates; its public API gains the `NotificationMailer` port and the `ScheduleNotifier` job (B5). `web` implements the port over `auth`'s `MailSender`. No internal dependency edge changes. |
| 2026-10-22 | JavaScript product wiring | 8b (#8) | One availability-aware engine map supplies templates, the pool runner and node support; §3.1/§5.15 name the two engines and their responsibilities. |
| 2026-10-21 | #8 the JavaScript engine | 8a (#8) | §5.15: the module gains the round-two engine — `JavaScriptEngine` on the same seam, `JavaScriptRuntime` (the one Engine/Context factory: UNTRUSTED policy, spawned isolate, one Engine per JVM), its options, `Availability`, `EngineScope`, the console sink types and `JavaScriptResourcesMain`. External dependencies gain GraalVM polyglot, nativebridge and truffle-api 25.4.4.1.1 (UPL 1.0; with collections, nativeimage, word and jniutils) and the test-runtime-only `js-isolate-community` (MIT + UPL 1.0); no isolate binary in the jar. The internal edge set is unchanged (`scripting` → `typesystem` only). No product surface: a javascript template is still refused until 8b. |
| 2026-10-21 | #8 lane 8a the image's loader path (owner ruling 2026-10-21) | 8a (#8) | §5.4.1: the image's value is now `LOADER_PATH=/app/lib,/opt/graaljs` in the fence, the prose and the readiness checklist — the drop-in directory, then the JavaScript isolate's (§5.15). One list in one `ENV`, never a `-Dloader.path` beside it: `PropertiesLauncher` reads the system property before the environment, so a `-Dloader.path` for the isolate would silently drop the drop-in (measured in lane 8a). `ImageLoaderPathSpecDriftTest` pins the new value and refuses a `-Dloader.path` in the Dockerfile. |
| 2026-10-21 | #657 the image's driver drop-in | 657 | §5.4.1: the container value is `LOADER_PATH=/app/lib` (was `lib`), absolute because `loader.home` defaults to the working directory and the image sets no `WORKDIR` — `lib` would have meant `/lib`. The image now ships the empty, read-only `/app/lib` the section promised (the Dockerfile created none and set no `LOADER_PATH`); the readiness checklist names the same path. `ImageLoaderPathSpecDriftTest` pins the Dockerfile and this section together. No module, dependency edge or public API changes. |
| 2026-10-21 | #640 the script-node rename | script-node-rename (#640, V50, owner ruling 2026-10-20) | The script engine seam, script bodies and the SCRIPT node in the module notes and their design references (was transform); no module, dependency edge or public API changes. A rename only: no behaviour, route, permission or key change beyond the names, and no alias (the ruling). The visualization block's `transform` key, `transform.template` / `transform.inputs` and the CSS/SVG sense keep their word. |
| 2026-10-20 | #326 the scheduled jobs' statement bounds | 326 | Additive: §5.6's public API gains `BoundedJdbc` (#311's bounded-template construction, lifted and shared) and its `persistence` note names `ScheduledJob`; §5.19's public API gains `ScheduledJob` (strings only — no Micrometer, no JDBC). No dependency edge changes. |
| 2026-09-29 | #321 the scheduled jobs' failure lines | 321 | §4.2's allowed map gains `dag → persistence` (the root map and `modules/dag/build.gradle.kts` follow it; owner's ruling on the lane's question, 2026-09-29): `StaleExecutionSweeper` and `ExecutionEventRetention` log a store failure by `FailureShape`'s class and SQLState, never by its message (observability §3.4G). The edge is for `FailureShape` only — `dag` still does not sit on the batching writer (§4.2 note). §4.1's layer-4 row and §5.6's dependency line follow; §5.6's line also names the declared `scripting` and `graph` edges it had missed. |
| 2026-09-29 | #10 L1b — the visualization surfaces | L1b | §4.2's `visualization` note: the edges of `application` (`PipelineReleaseFactsReader`), `mcp-server` (the eleven tools) and `web` (the routes and `VisualizationConfiguration`) are DECLARED — they were allowed ahead. §5.20: the lifecycle core's and the services' repository, transactions and `flipDraft` are module-internal (O3); the lensed reads gain `findVersionByName` and `pinnedBy`. No module, layer or allowed edge added. |
| 2026-09-29 | #316 the scheduled jobs' own scheduler | 316 | §5.6: `SweepSchedulingConfiguration` declares `taskScheduler`, one daemon thread `dp-scheduled`, for every `@Scheduled` job (the stale sweep, the pool reaper, the retention sweep) — they had been running on the SSE log streamer's `dp-sse-log` thread, Spring's fallback while no `TaskScheduler` bean existed; `ExecutionEventRetention`'s line names the thread. No module or dependency change. |
| 2026-09-29 | #10 L1a — the visualization module | L1a | New **§5.20 `visualization`** — layer 5, above `parameters` and below `application` (§4.1 renumbers the layers above it): the visualization and dashboard documents, readers, validators, repositories, lifecycle and transfer. §3/§3.1 rows, §4.1 layer, §4.2's table gains the row (`typesystem`, `pipeline-contract`, `templates`, `parameters`) and `application`, `mcp-server` and `web` gain `visualization` (allowed ahead, undeclared — L1b/L1c/L2 declare it). The root build's allowed-dependency map, `COVERAGE_FLOORS` (90 until measured) and `ArchitectureGuardTest`'s below-the-surfaces list carry the module; its `gradle.lockfile` ships in the same commit. |
| 2026-09-29 | #308 the browser suite's invocation truth | 307 | The `tests/browser-tests` tree comment (§3), the §3.1 matrix row and §5.12's design rule said the suite was "NOT part of/wired into `build`/`check`" — false since #292/#297: `build`/`check` run `:tests:browser-tests:test` like every module's `test`; `./gradlew browserTest` is the name for running the suite ALONE, and only `siteShots` (a running demo deployment needed) is outside. TEST-GAP-2026-09.md's decision 4 carries the correction beside its original proposal. |
| 2026-09-29 | #266 persistence batching, with its correction round 266b | 266 | New **§5.19 `persistence`** — layer 0 beside `typesystem` and `graph`, no internal dependency: `BatchingWriter<T>` and its `BatchSink` seam, the one group commit the audit log (`auth`) and the execution-event record and replay log (`web`) share. §3/§3.1 rows, §4.1 layer, §4.2's allowed map gains `auth → persistence` and `web → persistence` (`dag` needs none: `appendAll` is a plain repository method); §5.7 names the edge. 266b: `BatchSink.propagates` (a failure that belongs to the caller) and `FailureShape` (a failure's class and SQLState for a log line, never its message) join the public API; `logback-classic` as a test-only dependency. (Round 1 changed §3–§5 without this row.) |
| 2026-09-28 | #194 lane D — the surfaces | 194d | `web`, `mcp-server` and `application` DECLARE their `parameters` edges (§4.2/§5.18): the REST routes and the wiring in `web` (ParametersConfiguration builds the runner, the evaluator and the ONE pool from one config, plus the `parameters.selectors.abandoned` gauge), the six `parameter_sets_*` tools in `mcp-server` (a `parameters` DocArea with its guide), and the reverse-arrow composition `TemplateUsage` + `ParameterSetTemplatePins` in `application`. `AuthoringStartupCheck` covers parameter-set drafts (versioning §5.5, C14). |
| 2026-09-27 | #194 lane C — the selector runtime | 194c | §4.2's note: `parameters` DECLARES `templates` and `datasources` (the selector runtime renders and runs through them; the table's row is unchanged — it always allowed both). §5.18 gains the runtime's public API — `SelectorRunner` (the production `SelectorProbe`, now REQUIRED; `selector_probe_unavailable` retired) with its evaluate-time face, `SelectorPool`, `ParameterEvaluator` with the §5.3 model and writer — and `kotlinx-coroutines-core` (BOM-managed). `datasources` (§5.4's module, datasources.md §5.3) gains `ConnectionPool.discard` and `ReadOnlyStatementLease`. |
| 2026-09-25 | #9 scheduler lane 1 | scheduler-1 | New module `scheduler` (§5.16): the pipeline-agnostic scheduler core over db-scheduler 16.12.0 (the catalog's one new version, two library aliases). §3, §3.1, §4.1 and §4.2 gain the row (`scheduler` → `typesystem`, `pipeline-contract` for the name grammar alone); `web` gains `scheduler`. The root build's allowed-dependency map and `COVERAGE_FLOORS` carry the module; its `gradle.lockfile` and the db-scheduler verification entries ship in the same commit. The scheduler's beans come from the module's own `@AutoConfiguration` (§8.2 — the second module to use it, after `mcp-server`), so no db-scheduler type leaves the module. |
| 2026-09-23 | 7b (#7) | lane 7b — the template model | §4.2: `templates` and `application` gain `scripting` (transform bodies parse and evaluate through its seam — never through Freemarker), and `web` gains it for the EngineConfiguration pool bean (the fence's "templates and application, nothing else" was written before the bean's home was known; the diagram and the map moved with the table, and the #214 check proves they cannot drift). §5.3's dependency line and the §4.1 `←` lists updated in the same commits. |
| 2026-09-23 | #214 | lane 7b (#7) | **§4.1 redrawn from §4.2** — the old diagram predated `calculators` and `scripting` entirely, omitted the two test modules, and its `mcp-server` annotation dropped the `calculators`, `dag` and `auth` edges; the redraw renders every module and every edge as a per-layer `←` list. **The drift is now mechanical:** `verifyModuleDependencies` also parses the §4.2 table and fails when it and the root build's `allowedInternalDependencies` disagree in either direction, and when a table module is absent from the §4.1 diagram; a sibling `verifyVerificationMetadataDocs` check keeps hand-written comments out of `gradle/verification-metadata.xml` (their home is DEVELOPMENT.md §6.3's hand-verified table, which the same check cross-references). Both are wired into `check`. |
| 2026-09-23 | 7a (#7) | #7 lane 7a — the script engine | New layer-0 module `scripting` (§5.15): the `ScriptEngine` seam with the JSONata engine (`com.dashjoin:jsonata` 0.9.10 — the catalog's one new version + library), the evaluation pool, the type gate, and canonical JSON; the transform design's §4.1/§4.5/§5.3/§5.5 as a library with no product surface. §3, §3.1 and §4.2 gain the row (`scripting` → `typesystem`, the calculators shape); the root build's allowed-dependency map and `COVERAGE_FLOORS` (measured 91.4 − 2) carry the module. Its `gradle.lockfile` and the jsonata verification entries ship in the same commit. |
| 2026-08-05 | v1.0 | initial draft | Initial module structure spec: 10 modules + integration tests, dependency graph, version catalog, build conventions, Spring Boot conventions |
| 2026-08-05 | v1.1 | design system integration | Added `@acme/design-tokens` as the styling foundation for the `web` module. Documented vendoring approach (CSS files, not npm). Referenced Pipeline Editor spec for integration details. |
| 2026-08-07 | v1.2 | consistency campaign | **Persistence ownership** (§3.1): repositories live in their owning domain module (`PipelineRepository`, `TemplateRepository`, `DatasourceRepository`, `UserRepository`/`ApiKeyRepository`, `ExecutionRepository`/`ExecutionEventRepository`), each taking `spring-boot-starter-jdbc`; Flyway dep + migrations confined to `app`; Redis (`spring-boot-starter-data-redis`, Lettuce) confined to `dag` and `web`; catalog gains flyway-core + flyway-database-postgresql. **§4.1** graph regenerated to match the §5.x lists; **§4.2** ambiguous layering rules replaced by one machine-checkable allowed-dependency table (+ Gradle verification task). **§5.1** `H2TypeMapper` → `H2IngressMapper` / `H2EgressMapper` (staging §5.3). **§5.2** `TerminalDetector` → `CallerNodeResolver` [D1], `PipelineRepository` added, Jackson named as the ser/deser stack. **§5.3** params-schema types dropped [D3]. **§5.4.1** new: `-Poracle`/`-Pmysql` conditional `runtimeOnly` sketch + `lib/` drop-in via `PropertiesLauncher`/`loader.path`. **§5.6** dag API gains `NodeResult`, `CancellationRegistry`, `CancellationHandle`, `ResultStore`, `ExecutionSlots`, `ExecutionAbortedException`, `AbortReason`, `ExecutorDispatcher`. **§5.11** `db2` Testcontainer removed (not a supported dialect); Redis container added. Both "Verification needed" markers converted to implementation gates G1/G2 with exact commands (§13.1). Duplicate `### 8.2` renumbered (→ 8.3/8.4). See [SPEC-REVIEW-2026-08](SPEC-REVIEW-2026-08.md) |
| 2026-08-15 | v1.3 | dependency locking | **§7.6** new: STRICT `lockAllConfigurations()` dependency locking applied by `CommonConventionsPlugin` to every module and declared in `buildSrc/build.gradle.kts`; committed `gradle.lockfile` per module + buildSrc + settings; `resolveAndLockAll --write-locks` is the documented regeneration path (DEVELOPMENT.md §6.2). §5.4.1's flag-gated drivers (`ojdbc11`, `mysql-connector-j`) are the only lock-validation exclusions, declared in `modules/datasources/build.gradle.kts`. Closes the §13.1 G2 sub-item (lockfile was deferred to P9) and the §13.2 "Gradle lockfile committed" checklist row. Zero dependency version changes — the locks record current resolution. |
| 2026-08-17 | v1.4 | explicit bean wiring | **§7.8** rewritten to the three-guard reality: `ArchitectureGuardTest` now bans field injection, DI stereotypes (`@Service`/`@Component`/`@Repository`, zero allowlist), and declarative transactions (`@Transactional` anywhere) across every module's production sources, plus the scope-non-emptiness guard; the stale `@Transactional`-on-`@Service` rule is gone. **§8.4** rewritten: zero DI stereotypes — every bean is an explicit `@Bean` method in a `@Configuration` class; the only annotated production classes are configurations, `@ConfigurationProperties`, and the web edge; transaction policy codified (`TransactionTemplate` sanctioned, `@Transactional` banned); the "open classes" bullet now names configurations as the CGLIB target. **§8.1** pattern snippet drops the `@Repository` annotation to match. |
| 2026-09-01 | v1.5 | multi-instance readiness (036) | **§5.6** gains `StaleExecutionSweeper` and records the project's FIRST scheduled surface: `web`'s `SweepSchedulingConfiguration` is the only `@EnableScheduling`, running the crash sweep (`@Scheduled`, fixed-delay 60s, default single-thread scheduler — decisions in its KDoc). "No `@Scheduled`/Quartz/cron anywhere" stops being a codebase property with this change; new scheduled jobs must be recorded here. (Header version catch-up: the header had been left at v1.3 when v1.4 landed.) |
| 2026-09-02 | v1.6 | multi-instance round 2 (050) | **§5.6** gains `ExecutionEventRetention` — the SECOND scheduled job (retention, fixed-delay 1h), riding the same single `@EnableScheduling`; the sweep record above now reads as the pattern, not the exception. §5.9's `web` list gains `DatasourceInvalidationConfiguration` (the §5.7 pool-invalidation channel — the codebase's first Redis pub/sub message, `dp:datasource-invalidated`). dag's `ExecutionSlots`/`ExecutorConfig` rename `maxConcurrentExecutionsGlobal` → `maxConcurrentExecutionsPerInstance` (050/R2: the limit was always per JVM). |
| 2026-08-28 | §3.1 amendment (promised at 019's merge) | The workspace domain's placement recorded in the responsibility matrix and the `auth` module spec: `WorkspaceRepository` → `workspaces`/`workspace_members`, `WorkspaceService`/types in the public API. No module moves; this documents what 019 built where it built it. |
| 2026-09-08 | 089 dialect-count fix | The integration-tests dependency note said the dialect catalogs "list the seven" — they have listed eight since 087's LAKE (§4.1). One word, plus the fact that LAKE is embedded too (its suite's container is MinIO, object storage, not a database server). |
| 2026-09-26 | #194 lane A — `graph` | New layer-0 module `graph` (§3 tree, §3.1 matrix, §4.1 diagram, §4.2 table, new §5.17): the generic `Dag<T>`/`DagBuilder<T>` moved out of `dag` byte-identical and in the same package (`co.datapipelines.dag`), so the parameter engine can build a graph without depending on the executor (parameter-engine record P16/P17). `dag`'s row gains `graph`; §5.6's API and test lists follow. The root build's allowed-dependency map moved with the table. |
| 2026-09-26 | #194 lane B — `parameters` | 194b | New module `parameters` (§3 tree, §3.1 matrix, §4.1 layer 4 beside `dag`, §4.2 row, new §5.18): the parameter engine's frozen model, codes, probe port and config. Its §4.2 row is the record's §2.4 (`typesystem`, `graph`, `pipeline-contract`, `templates`, `datasources`); it DECLARES `typesystem`, `pipeline-contract` and — from the graph piece — `graph`, and `pipeline-contract` is compiled against (the record's §14 item 3, answered: `TemplateRef`, the name grammars and the template/datasource ports live there). `application`, `mcp-server` and `web` gain the allowed-ahead `parameters` edge (lanes C–D; undeclared). The root map, `COVERAGE_FLOORS` (measured 91.18 − 2 on the first run) and the module's `gradle.lockfile` (no new artifact) ship in the same commit. The record's "layer 2 beside `templates`" predates the #214 redraw: `parameters` depends on `templates`, which is layer 3 — so layer 4. |
| 2026-09-29 | #310 audit-log retention | 310 | §5.7 `auth` gains `AuditLogRetention` (the audit-log retention job, a step of the existing hourly sweep — no new `@Scheduled` surface) and `AuditProperties` (configuration §3.12) |
