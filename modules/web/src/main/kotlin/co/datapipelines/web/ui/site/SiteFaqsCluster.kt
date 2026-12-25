package co.datapipelines.web.ui.site

/**
 * The eight 073 intent-cluster pages' FAQ content (111 §B): each page gets its FAQ block
 * from its OWN claims — no new facts. Split from [SiteFaqs] so no single FAQ object carries
 * the whole site (detekt LargeClass); [SiteFaqs] stays the /faq page's and the v2 hub pages'
 * lists.
 */
object SiteFaqsCluster {
    /** The site's derived numbers — the engine count and names below come from the catalogs, not from prose (124 §A). */
    private val facts: SiteFacts = SiteFacts.current()

    /** The pillar's five, from its own cards: reach, the credential, the write, the revoke, the audit. */
    val PILLAR: List<FaqEntry> =
        listOf(
            FaqEntry(
                "Which databases can one MCP server reach?",
                "${facts.engines}, behind one MCP endpoint over all ${facts.engineCountWord}, each with " +
                    "its own dialect adapter, and any of them marked read-only where writes must never happen. The " +
                    "dialect catalog with drivers and licenses is docs/datasources.md §4.",
                "docs/datasources.md §4",
            ),
            FaqEntry(
                "Does the agent ever see a database password?",
                "No. Datasource credentials are encrypted at rest in the metadata database and never returned, not " +
                    "through a tool, not through the UI and not in a pipeline's JSON. The agent holds a key to the " +
                    "server; the server holds the credentials. Credential storage is docs/datasources.md §7.",
                "docs/datasources.md §7",
            ),
            FaqEntry(
                "What stops a write against a read-only source?",
                "The datasource's read-only flag refuses the write-shaped uses, a DML node's source, a DDL node's " +
                    "source and a node's output written back, at save time and again at execution against the live " +
                    "row, and the documented pattern pairs it with a SELECT-only database user. The flag's " +
                    "semantics are docs/datasources.md §5.7.",
                "docs/datasources.md §5.7",
            ),
            FaqEntry(
                "How do I revoke one agent?",
                "Revoke its key on the Keys page, and the agent stops working within about a minute, " +
                    "the validation cache's TTL. No shared password to rotate, and nobody else's key is " +
                    "touched. Revocation and the validation cache are docs/auth.md §11.4.",
                "docs/auth.md §11.4",
            ),
            FaqEntry(
                "Is every tool call audited?",
                "Yes: the dispatcher writes mcp.tool.called for every call and mcp.tool.write for every mutating " +
                    "one, into the same audit log that carries logins and key issuance, with the key and the " +
                    "tool, never the SQL text or the row data. The audit log is docs/auth.md §10.",
                "docs/auth.md §10",
            ),
        )

    /** The client-setup page's four: the client, the key's role, the drivers, the troubleshooting. */
    val ADD_TO_CLIENT: List<FaqEntry> =
        listOf(
            FaqEntry(
                "Which MCP client should I use?",
                "Any client that speaks MCP over Streamable HTTP: Claude Code, Cursor, GitHub Copilot and " +
                    "JSON-configured clients like Claude Desktop all take the same two facts: the POST /mcp " +
                    "endpoint and an API key header. The transport and authentication are docs/mcp-server.md §3.2.",
                "docs/mcp-server.md §3.2",
            ),
            FaqEntry(
                "What role does the agent's key carry?",
                "The one you chose at creation: the Keys page dialog offers exactly the roles whose permissions " +
                    "are a subset of yours, and viewer is never one of them. An author-role key browses, runs and " +
                    "drafts, a promoter-role key reads released content, and a workspace-admin-role key also " +
                    "administers the workspace. The rule is docs/auth.md §7.5.",
                "docs/auth.md §7.5",
            ),
            FaqEntry(
                "Which database drivers ship in the image?",
                "Postgres, SQL Server, SQLite, DuckDB, H2 and dp-lake are bundled; the MySQL and Oracle drivers are " +
                    "user-supplied for license reasons, and registering a datasource whose driver is absent fails " +
                    "at save time. The driver matrix is docs/deployment.md §3.5.",
                "docs/deployment.md §3.5",
            ),
            FaqEntry(
                "The tools did not come back: what now?",
                "Read the refusal: auth.api_key.missing means the header did not arrive; invalid or expired means " +
                    "wrong, revoked or expired; auth.principal_deactivated means the key's identity or MCP-key " +
                    "creator is deactivated; auth.role_required means the key's own role does not reach that tool. " +
                    "A silently ignored browser session is expected, because /mcp takes API keys only. " +
                    "The refusal codes are docs/pipeline-contract.md §13.7; the transport is docs/mcp-server.md §4.2.",
                "docs/pipeline-contract.md §13.7",
            ),
        )

    /** The AI-data-pipeline page's four: grounding, binding, the release, the audit. */
    val AI_DATA_PIPELINE: List<FaqEntry> =
        listOf(
            FaqEntry(
                "What does the agent read before it writes SQL?",
                "Your real schema: datasources_get_schemas, datasources_get_tables, datasources_get_columns and " +
                    "datasources_preview_rows return the columns that exist and the values they actually hold, so " +
                    "the query is grounded rather than inferred from table names. The tool list is " +
                    "docs/mcp-server.md §6.2.",
                "docs/mcp-server.md §6.2",
            ),
            FaqEntry(
                "How do parameter values reach the SQL?",
                "As bound parameters: a declared name is translated to a positional parameter on a prepared " +
                    "statement before the driver sees it, so a STRING value is never parsed as SQL and an injected " +
                    "payload matches no row. The binding contract is docs/templates.md §8.4.",
                "docs/templates.md §8.4",
            ),
            FaqEntry(
                "Can an agent change a released pipeline?",
                "No. The first write to a released pipeline copies it into a draft, and the released version keeps " +
                    "running until a person releases the new one. One draft at a time, releases immutable. The " +
                    "lifecycle is docs/versioning.md §3.1.",
                "docs/versioning.md §3.1",
            ),
            FaqEntry(
                "What does the audit log record for agent runs?",
                "Every MCP call is written with the key and the tool, mcp.tool.called and mcp.tool.write for the " +
                    "mutating ones, beside the login and key-issuance events, and never the SQL text, the rows " +
                    "or the parameter values. The audit log is docs/auth.md §10.1.",
                "docs/auth.md §10.1",
            ),
        )

    /** The text-to-SQL page's four: the honest no, the artifact, the failure, the cross-engine join. */
    val TEXT_TO_SQL: List<FaqEntry> =
        listOf(
            FaqEntry(
                "Does datapipelines generate the SQL?",
                "No. Your agent does that, and the page says so in its first sentence. What the server adds is " +
                    "everything on either side: the real schema going in, and a versioned, reviewable artifact " +
                    "coming out. The grounding tools are docs/mcp-server.md §6.2.",
                "docs/mcp-server.md §6.2",
            ),
            FaqEntry(
                "What happens to the query after it answers once?",
                "It becomes an artifact: the SQL is saved as a template referenced by a pipeline in declarative " +
                    "JSON, named, parameterised and diffable, so anyone can rerun it without asking the agent " +
                    "again. The pipeline shape is docs/pipeline-contract.md §3.1.",
                "docs/pipeline-contract.md §3.1",
            ),
            FaqEntry(
                "What does the agent get when a query fails?",
                "A catalogued {domain}.{entity}.{failure} code with details such as a missing parameter, an unreachable " +
                    "datasource or a refused write, instead of a driver message to parse, so the agent can branch " +
                    "on the code. The error-code catalog is docs/pipeline-contract.md §13.",
                "docs/pipeline-contract.md §13",
            ),
            FaqEntry(
                "Can it join two databases in one question?",
                "Yes. The pipeline reads each source in place and joins the results in a temporary staging database " +
                    "for that run. The worked example uses real NYC data. Engine selection is in docs/staging.md §3.1.",
                "docs/staging.md §3.1",
            ),
        )

    /** The Airflow comparison's four: the scheduler honestly, composing, the agent, reproducibility. */
    val COMPARE_AIRFLOW: List<FaqEntry> =
        listOf(
            FaqEntry(
                "Does this replace Airflow's scheduler?",
                "Not as an orchestrator. A schedule here runs one SQL pipeline at a cron pattern's times in an IANA " +
                    "time zone (docs/scheduler.md §1), records every run and blocks when an outcome is unknown " +
                    "(docs/scheduler.md §5.2). It has no dependencies between schedules, no range backfills, no sensors " +
                    "and no task fan-out across other systems. If orchestrating many systems is the problem, Airflow is " +
                    "the answer.",
                "docs/scheduler.md §1, docs/scheduler.md §5.2",
            ),
            FaqEntry(
                "Can Airflow trigger these pipelines?",
                "Yes, and that is the composition the page recommends: an operator POSTs to the execution " +
                    "endpoint and follows the per-milestone SSE stream, so Airflow keeps the platform view while " +
                    "the cross-database SQL stays here. The execution API is docs/rest-api.md §6.",
                "docs/rest-api.md §6",
            ),
            FaqEntry(
                "Can an agent author the work?",
                "The full lifecycle is on the MCP tools: introspect schemas, create a template, create a " +
                    "pipeline, execute it and read the rows back. That is the shape an Airflow DAG repository " +
                    "does not offer a tool-calling agent. The tool list is docs/mcp-server.md §6.2.",
                "docs/mcp-server.md §6.2",
            ),
            FaqEntry(
                "Are reruns reproducible?",
                "A released pipeline is immutable, and editing one copies it into a draft, so what ran last quarter " +
                    "is still exactly what ran, without a git archaeology exercise. The lifecycle is " +
                    "docs/versioning.md §3.1.",
                "docs/versioning.md §3.1",
            ),
        )

    /** The dbt comparison's four: the warehouse, the sources, the agent, the credential story. */
    val COMPARE_DBT: List<FaqEntry> =
        listOf(
            FaqEntry(
                "Do I need a warehouse for this?",
                "No. The join across Postgres, MySQL and SQLite happens in a temporary staging database for " +
                    "that execution. See how the staging engine is selected in docs/staging.md §3.1.",
                "docs/staging.md §3.1",
            ),
            FaqEntry(
                "Which sources can it read?",
                "The operational databases applications write to. The dialect catalog covers eight dialects, " +
                    "the seven remote JDBC engines plus the lake's Parquet and Iceberg, each with its own " +
                    "adapter and type mapping, read where they live. The catalog is docs/datasources.md §4.1.",
                "docs/datasources.md §4.1",
            ),
            FaqEntry(
                "Is an agent the author here?",
                "That is the intended shape: introspect, create a template, create a pipeline, execute, read rows " +
                    "so the whole loop runs over MCP tools, with a person releasing what the agent drafts. dbt's " +
                    "authoring surface is a repository and a CLI, a different shape of collaboration. The tools " +
                    "are docs/mcp-server.md §6.2.",
                "docs/mcp-server.md §6.2",
            ),
            FaqEntry(
                "What is the credential story?",
                "Read-only datasources whose write-shaped uses are refused at save time and again at execution, " +
                    "revocable agent keys that are identities of their own, each holding the role its creator chose and " +
                    "never more than the creator's own (docs/auth.md §7.5), and an audit log entry for every tool call. " +
                    "Those are the checks an agent-facing warehouse pipeline needs. The read-only flag is " +
                    "docs/datasources.md §5.7.",
                "docs/auth.md §7.5, docs/datasources.md §5.7",
            ),
        )

    /**
     * 173 §B — the Dagster vs Airflow page's four. The page is editorial about three products
     * that are not ours, so its questions are the ones a reader has about US in that context:
     * whether an orchestrator is required, whether any of the three can trigger a run, whether
     * this is an alternative to either, and where the facts about them come from.
     */
    val COMPARE_DAGSTER_AIRFLOW: List<FaqEntry> =
        listOf(
            FaqEntry(
                "Do I need Dagster or Airflow to run pipelines here?",
                "No. Pipelines execute on demand, by an agent over MCP, by a REST call or by a person, and a " +
                    "built-in schedule can run one pipeline on a cron pattern. There are no dependencies between " +
                    "schedules, no range backfills and no sensors (docs/scheduler.md §1). If the work needs those, that " +
                    "is the orchestrator's job, and the page says which one fits which team. The execution lifecycle is " +
                    "docs/dag-executor.md §5.",
                "docs/scheduler.md §1, docs/dag-executor.md §5",
            ),
            FaqEntry(
                "Can Dagster, Airflow or Prefect trigger a pipeline here?",
                "Yes, and that is the composition the page recommends: a task in any of the three POSTs to the " +
                    "execution endpoint and follows the per-milestone SSE stream until the run reaches a terminal " +
                    "state, so the orchestrator keeps the platform view while the SQL that spans your operational " +
                    "databases stays here, versioned and governed. The endpoint is docs/rest-api.md §6.",
                "docs/rest-api.md §6",
            ),
            FaqEntry(
                "Is datapipelines a Dagster alternative or an Airflow alternative?",
                "Not in the sense a searcher means. Those two orchestrate whole platforms of Python work; this " +
                    "server runs SQL pipelines across several operational databases, authored by an agent and " +
                    "executed under governed, read-only-by-default credentials. It is a narrower thing that composes " +
                    "with either rather than replacing it. What it does run is docs/dag-executor.md §5; what an " +
                    "agent can author is docs/mcp-server.md §6.2.",
                "docs/dag-executor.md §5, docs/mcp-server.md §6.2",
            ),
            FaqEntry(
                "Where do the facts about Dagster, Airflow and Prefect on this page come from?",
                "From each project's own current documentation, cited by URL in the page source next to every " +
                    "claim. Nothing about them here is written from memory, and the version each site showed on " +
                    "the day it was read is named in the citation. The claims about this server rest on its own " +
                    "specs the same way: the execution model is docs/dag-executor.md §5.",
                "docs/dag-executor.md §5",
            ),
        )

    /** The federated-query page's four: where the join runs, the copies, the demo, DuckDB cleanup. */
    val FEDERATED_QUERY: List<FaqEntry> =
        listOf(
            FaqEntry(
                "Where does the cross-engine join actually run?",
                "In a temporary staging database for that run. The pipeline selects in-memory H2 or file-backed DuckDB. " +
                    "The join uses the selected engine's SQL to read the staged results. Engine selection is in " +
                    "docs/staging.md §3.1 and DuckDB storage is in docs/staging.md §10.1.",
                "docs/staging.md §3.1, docs/staging.md §10.1",
            ),
            FaqEntry(
                "Is anything copied between the engines?",
                "The pipeline copies results into its own staging database for the run. H2 drops it when the last " +
                    "connection closes. DuckDB deletes its staging files on normal close. See docs/staging.md §3.1 " +
                    "for H2 and docs/staging.md §8.5 for DuckDB cleanup.",
                "docs/staging.md §3.1, docs/staging.md §8.5",
            ),
            FaqEntry(
                "Can I try it without my own data?",
                "Yes. The NYC demo seeds the Postgres trips, the SQLite zone lookup and the pipeline that joins " +
                    "them, nyc/mobility/revenue_by_borough. It stages in memory with H2, and its SQL is printed " +
                    "verbatim on this page. See docs/deployment.md Appendix B for the demo quickstart and " +
                    "docs/staging.md §3.1 for H2 staging.",
                "docs/deployment.md Appendix B, docs/staging.md §3.1",
            ),
            FaqEntry(
                "What happens to DuckDB staging files?",
                "Normal close removes the database, write-ahead log and any spill directory. After a crash, " +
                    "the next factory checks ownership before admitting work. Leftovers it cannot vouch for count " +
                    "against scratch-bytes. The cleanup and recovery rules are in docs/staging.md §8.5.",
                "docs/staging.md §8.5",
            ),
        )

    /** The engine pages' four — one list over the engine routes: the driver, the auth, the credential, the registration. */
    val ENGINES: List<FaqEntry> =
        listOf(
            FaqEntry(
                "Does the JDBC driver ship in the published image?",
                "That is the page's driver-matrix table above: some engines' drivers are bundled, and the ones " +
                    "whose licenses we do not redistribute are user-supplied. Registering a datasource whose " +
                    "driver is absent fails at save time with datasource.driver_not_loaded. The matrix is " +
                    "docs/deployment.md §3.5.",
                "docs/deployment.md §3.5",
            ),
            FaqEntry(
                "How does the agent authenticate to this engine?",
                "It does not reach the engine at all: the agent talks to the MCP endpoint with an API key in " +
                    "DP-API-Key or Authorization: Bearer dpk_, and the server connects to the database with the " +
                    "credentials it holds. Session cookies are rejected on /mcp. The authentication is " +
                    "docs/mcp-server.md §4.1.",
                "docs/mcp-server.md §4.1",
            ),
            FaqEntry(
                "Is the database credential exposed to the agent?",
                "No. The credential is AES-256-GCM encrypted at rest with the datasource name bound as " +
                    "additional authenticated data, and it is never returned through a tool or the API. The " +
                    "agent references the datasource by name. The encryption is docs/datasources.md §7.1.",
                "docs/datasources.md §7.1",
            ),
            FaqEntry(
                "Can the agent register the datasource itself?",
                "No. No credential travels through an agent, so a person registers the connection and the agent " +
                    "uses it by name. What the agent gets instead is the read side: schemas, tables, columns and " +
                    "preview rows over the introspection tools. The tool list is docs/mcp-server.md §6.2.",
                "docs/mcp-server.md §6.2",
            ),
        )
}
