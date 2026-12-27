# Datasources Specification

**Status:** v2.99 (frozen contract — additive-only changes after this point)
**Owner:** datapipelines.co core
**Depends on:** [Type System spec](type-system.md) · [Enums](enums.md) · [Configuration](configuration.md) · [Metadata DB](metadata-db.md) · [Pipeline Contract](pipeline-contract.md)
**Last updated:** 2026-12-24

---

## 1. Purpose

A **Datasource** is the environment-specific connection to an external database. Pipelines reference datasources by **stable name** (e.g., `pg-prod`); the Datasource Registry resolves that name to actual connection details (JDBC URL, credentials, pool size) per environment.

This separation is what makes **pipelines portable across environments**: the same pipeline JSON runs in dev, staging, and prod, with each environment's Datasource Registry providing different actual connections for the same names.

This spec defines:
- The Datasource entity model.
- Per-dialect JDBC adapter behavior.
- The Datasource Registry API.
- Connection pool configuration and lifecycle.
- Credential storage (encryption at rest).
- Connection testing and health checks.

---

## 2. Design Principles

1. **Name-stable, env-resolved.** Datasource names are the contract between pipelines and connections. Names like `pg-prod` are stable across envs; their underlying JDBC URLs differ.
2. **Credentials never in pipeline JSON.** Pipelines reference names only. Datasource credentials live in the Datasource Registry, encrypted at rest, never returned in GET responses.
3. **One dialect per datasource.** The `dialect` declares the JDBC driver, type mapper, SQL behavior. Pipelines validate at write time that their template's `dialect` matches the referenced datasource's `dialect`. The `Dialect` value set has a single authority: [Type System §5](type-system.md#5-source-to-canonical-mapping-tables) (mirrored, non-normatively, by [Enums §5](enums.md#5-dialect--supported-source-database-dialects)). This spec is a *consumer* of that list — §4.1 below maps each value to its driver, it does not define the set.
4. **Pooled connections, not per-query.** Each datasource has its own HikariCP connection pool. Pipeline node executions lease connections from the pool and return them.
5. **Health-checkable.** Every datasource can be tested via `POST /api/v1/datasources/{name}/test`. Pipeline execution pre-checks that all referenced datasources are reachable.
6. **Fail loudly on missing datasource.** A pipeline referencing a datasource name not in the registry fails validation at write time (`pipeline.validation.unknown_datasource`). A datasource removed at runtime causes execution to fail (`pipeline.node.datasource_not_found`).
7. **Validate on write, universally.** No invalid datasource ever reaches the database. Every create/update runs the full §9 rule set *plus* a **test pool build** (§5.4) before the row is written — the same cross-cutting principle as [Pipeline Contract §2, principle 8](pipeline-contract.md#2-design-principles). Connection *properties* are therefore validated by HikariCP and the driver themselves, not by an allowlist maintained in this doc.
8. **Passthrough over allowlist.** Pool and driver tuning is expressed as two namespaced passthrough maps (`properties.hikari.*`, `properties.jdbc.*`). Every HikariCP property and every driver connection property is reachable without a spec change; correctness is enforced at pool build, not by enumeration.

---

## 3. Datasource Entity

### 3.1 JSON structure (request — `POST /api/v1/datasources`)

```json
{
  "name": "pg-prod",
  "display_name": "Production Postgres",
  "description": "Primary OLTP database.",
  "dialect": "POSTGRES",
  "jdbc_url": "jdbc:postgresql://pg-prod.internal:5432/app_db",
  "credential": {                          // §3.4 — WHAT the credential is
    "kind": "password",                    // password | token | private_key | service_account_json | none
    "username": "datapipelines_app",
    "secret": "..."                        // write-only; never returned in GET
  },
  "query_timeout_seconds": 60,
  "global": false,                         // OPTIONAL (workspaces D8) — true requires super admin
                                           // and creates an INSTANCE datasource (owner_workspace_id
                                           // NULL), visible only where granted; false is accepted
                                           // on create below super admin (either value on update
                                           // requires super admin)
  "workspace": "team-etl",                 // OPTIONAL (workspaces D8) — the OWNING workspace, one the
                                           // caller can access; default = the ACTIVE workspace
  "readonly": true,                        // OPTIONAL (§5.7) — forbids the three write-shaped uses
  "introspection_include_schemas": ["apex_reporting"],   // OPTIONAL — §7A escape hatch for the
                                                          // system-schema exclusion floors
  "properties": {
    "hikari": {
      "maximumPoolSize": 10,
      "minimumIdle": 2,
      "connectionTimeout": 30000,
      "idleTimeout": 600000,
      "maxLifetime": 1800000
    },
    "jdbc": {
      "ssl": "true",
      "sslmode": "verify-full",
      "sslrootcert": "/etc/ssl/certs/pg-prod-ca.pem",
      "ApplicationName": "datapipelines"
    }
  }
}
```

The **legacy credential pair** — top-level `"username"` and `"password"` — is still accepted and means `credential: {kind: "password", username, secret}`. It is frozen in v1 (§12.1): every client, bootstrap file and example written before the `credential` block keeps working. A payload carrying BOTH is refused (`datasource.validation.properties_invalid`) rather than resolved by precedence — the two can disagree and there is no defensible winner.

`properties` has exactly two reserved namespaces — `hikari` (pool properties, applied verbatim to `HikariConfig`) and `jdbc` (driver connection properties). Both are optional, both default to `{}`, and neither is allowlisted by this spec. See §5.

### 3.2 JSON structure (response — `GET /api/v1/datasources/{name}`)

Identical to request, except:
- The credential **secret** is **never** returned — neither as `password` nor as `credential.secret`. The response carries `credential: {kind, username?}` and `password_set: true | false`, which is DERIVED from the kind: V13's `chk_datasource_credential_present` makes `credential_kind = 'none'` and "no stored ciphertext" the same fact, so `password_set` is `false` exactly for `kind: "none"`.
- Top-level `username` is still returned (frozen shape) and is `null` for the kinds that have none.
- `jdbc_url` is included (operators need it for debugging).
- `workspace` (string, additive — workspaces design §9): the OWNING workspace's NAME, `null` = an instance datasource (owned by no workspace). It says who owns the row, not who can see it — visibility is the grant (§3.3).
- `readonly` (boolean, additive): the §5.7 flag, machine-readable.
- `last_test` (object or `null`, additive — §8.1B): the outcome of the LAST connection test —
  `{"tested_at": "2026-08-30T09:15:00Z", "ok": false, "message": "FATAL: password authentication failed …"}`.
  `null` means never tested, which is what every datasource registered before this field existed
  is. Never supplied on write: it is an observation, recorded by the probe.
- `properties.dialect` (additive, 109 §B): the row's dialect configuration, **non-secret keys
  only**, filtered through the SAME §5.6 classification that validates `properties.jdbc` (the
  union + the secret-valued suffix predicate — a secret-named key can never be stored under one
  carrier and shown under another). The filtering is over KEYS; values pass through untouched,
  because a value that is itself a secret belongs under `credential`, which never reaches
  properties at all. The shown/hidden contract, per dialect:

  | Dialect | Key | Shown? | Why |
  |---|---|---|---|
  | LAKE | `catalog.kind` | shown | which object-store catalog backs Iceberg tables — an operator debugging a REST-catalog refusal needs to see it |
  | LAKE | `catalog.ref` | shown | the SSRF allowed-root marker (a `file://` mirror root or a REST catalog URL); never a credential — its grammar admits no secret |
  | LAKE | `region`, `endpoint`, `url_style` | shown | addressing; an operator debugging signature/region mismatches needs all three |
  | LAKE | `unsigned` | shown | whether reads skip the credential chain — the demo bucket's public-read posture |
  | LAKE | `memory_limit`, `threads`, `temp_directory` | shown | the §8C.4 engine limits the row actually runs with |
  | LAKE | `attach` | shown | extra catalogs to attach at connect, as `alias=location` pairs; §4.2A states what a location may be |
  | any | a key the §5.6 classification refuses (`password`-suffixed, `access_key`-shaped, the `SECRET_VALUED_KEYS` set, `CREDENTIALS`, `SERVER_MANAGED`) | **hidden** | defense in depth: no such key is accepted under `dialect` today, and the filter exists so a future key cannot reopen the hole |
  | JDBC dialects | `properties.hikari.*` (the §5 pool tunables) | shown via the existing `pool` object | the pool's EFFECTIVE settings (value + unit + source layer), which is what an operator reads; the raw stored `properties.hikari` map has been on the wire since 094 |

  A declared dialect property whose value is empty, whitespace-only or null is REFUSED at
  register/update with `datasource.validation.property_empty` (§13.8) — an empty string is never
  a configuration. At bootstrap a field whose whole value is one `${VAR}` that resolves
  SET-BUT-EMPTY is OMITTED (the operator's off-switch — the shipped `catalog.ref:` placeholder
  stays empty in production and means "not declared"); a literal `""` in a file fails the boot
  with the key named.

### 3.3 Field reference

| Field | Type | Required | Description |
|---|---|---|---|
| `name` | string | yes | Stable identifier and primary key. `[a-z0-9_-]+`, length 1–63. **Immutable** — see §11.1. |
| `display_name` | string | yes | Human-readable name. |
| `description` | string | **optional** | Long-form description. Absent or empty is legal; nothing in the system requires it. |
| `dialect` | string (enum) | yes | A `Dialect` value — authority is [Type System §5](type-system.md#5-source-to-canonical-mapping-tables) ([Enums §5](enums.md#5-dialect--supported-source-database-dialects)). Determines the JDBC driver, type mapper, and SQL behavior. |
| `jdbc_url` | string | yes | JDBC URL for the dialect. |
| `credential` | object | yes on create (or the legacy pair) | `{kind, username?, secret?}` — see §3.4. |
| `username` | string | legacy / derived | DB username. Required only for `credential.kind: password`; `null` for the kinds that have none. Accepted at top level as the legacy shape, returned at top level always. |
| `password` | string | legacy, never returned | The legacy spelling of `credential.secret`, meaning `kind: password`. |
| `query_timeout_seconds` | integer | optional | `Statement.setQueryTimeout` for every node executing against this datasource. When set, it **overrides** `datapipelines.executor.node-query-timeout-seconds` — see §5.5. |
| `introspection_include_schemas` | array of strings | optional | §7A escape hatch for the dialect's system-schema exclusion: a schema named here is exempt from the exclusion in **all three** introspection operations. Exact names over the **legal-identifier alphabet of the supported dialects** — letters, digits, `_`, `$`, `#` (`_` is an ordinary name character, not SQL-LIKE's wildcard here; an entry outside the alphabet is rejected at save with `datasource.validation.properties_invalid`, because wildcards, quoted identifiers, and qualified `db.schema` names can never match a real schema as exact entries) — and normalized by the ONE rule — trim, lowercase, drop blank-after-trim entries, deduplicate (first-seen order) — at the **registry's save boundary** (the single place every write path crosses) and again on read, so a row whose allowlist landed by restore or a manual JSONB edit cannot sit silently inert AND what a GET projects always survives an unmodified PUT round-trip; absent/empty = the exclusion floors apply unchanged. See §7A. |
| `properties` | object | optional | Three namespaced maps: `properties.hikari.*` and `properties.jdbc.*` are passthrough (§5); `properties.dialect.*` is TYPED and adapter-validated (§4.2A). On reads, `properties.dialect` carries the non-secret keys only (§3.2's shown/hidden table). |
| `global` | boolean | optional (write) | Workspaces D8; the wire spelling kept since V23, whose meaning changed: `true` makes an **instance** datasource — owned by NO workspace (`owner_workspace_id` NULL). It makes the datasource visible to nobody by itself: an instance datasource is granted to no workspace at registration, and a super admin grants it (§3.3). **Super-admin-only**: `true` on create, and the flag in either value on update (an absent flag keeps the stored owner). `true` together with `workspace` is refused. |
| `workspace` | string | optional (write) | Workspaces D8: the OWNING workspace — must be one the caller can access (a member of it, or a super admin); `datasource.validation.workspace_forbidden` otherwise. Default: the caller's ACTIVE workspace. A registration owned by a workspace is granted to that workspace in the same transaction. |
| `readonly` | boolean | optional | The §5.7 flag. Editable by whoever may edit the datasource, except on an INSTANCE datasource, where only a super admin may flip it (every mutation of an instance datasource is a super admin's). On update, absent keeps the stored value. |
| `incarnation_id` | UUID | — (server) | **Internal, never on the wire.** Which incarnation of the name this row is: assigned once when the row is inserted (V59's `DEFAULT gen_random_uuid()`), kept by every update and by a soft delete, new only when a row is recreated under the same name. Never in a DTO, a log line, an evidence file, promotion or release consent. See §11.2. |
| `generation` | integer | — (server) | **Internal, never on the wire.** A local counter of the row's identity-bearing facts, starting at 1 and advanced by exactly one by the writers listed in §11.2 inside their guarded section; a connection test never advances it. Same exclusions as `incarnation_id`. |

**Visibility (RBAC design §4, D-R7, normative):** every listing and by-name read sees exactly the
datasources GRANTED to the ACTIVE workspace — a `datasource_workspaces` row for the datasource and
that workspace ([Metadata DB §4.16](metadata-db.md#416-datasource_workspaces)). Nothing is visible
by default, and owning a datasource is not seeing it: a workspace-owned registration is granted to
its owner in the same transaction, an instance datasource (no owner) is granted to no workspace
until a super admin grants it (the server's own grants — the managed lake's, §8C.10, and the `demo`
workspace's, §8A.1, which at first boot include the managed lake, so `demo` sees it without waiting for the
freshness tick — are the exceptions). The predicate is in the repository's SQL (`GRANTED_PREDICATE`, inside
`findAllVisible`/`findVisibleByName`), never post-filtered, so paging totals are exact. A datasource
not granted to the active workspace behaves as **not-found** on every surface (REST, MCP,
introspection) — for a super admin too: a super admin's listings read the active workspace's grants
like anyone's (a super admin may make any workspace active), and the grants surface — the super
admin's inventory access — reads any live datasource by name, granted here or not
(`/api/v1/datasources/{name}/grants`, the `datasource.grant` row of [Auth §7.6](auth.md#76-operation-matrix--the-permission-catalog-authoritative)). Datasource NAMES remain a flat GLOBAL namespace (§11.1, workspaces design §3):
`name` is the primary key and the GCM AAD anchor, so a create colliding with another workspace's
datasource name is `datasource.validation.duplicate_name` — by design. CUD below super admin is gated by
`datapipelines.workspaces.member-datasources-enabled` (configuration §3.17); refusals are
`datasource.validation.workspace_forbidden` (400).

**In-process engines are a super admin's (#186).** A datasource whose SQL runs inside the
server's own JVM — H2 `mem:`/`file:`/bare path, DuckDB, SQLite (`JdbcUrlForm` classifies the URL
form; H2's `zip:`/`nio:`/`async:`-family prefixes and SQLite's `:resource:` are refused outright)
— is registered or re-pointed (a URL change on update is a registration) by a **super admin
only**, whatever `member-datasources-enabled` says: with an in-process engine, author SQL is one
`FILE_READ` from the server's own environment. A server-reachable H2 (`tcp:`/`ssl:`) is a network
client like any other datasource and follows the ordinary gate. **The four H2 prefixes are
matched case-sensitively, exactly as the driver reads them (#186b)** — H2's
`ConnectionInfo.parseName` treats any sub-name not starting with the lower-case prefix as a
persistent file named literally (`jdbc:h2:TCP://h/x` would open `./TCP:/h/x.mv.db` under the
process's working directory), so a mixed-case prefix is an unknown form and refused, for every
role; SQLite's `:memory:`/`file:` are likewise case-sensitive (the xerial driver opens
`FILE:x` as a literal file), and so is DuckDB's `:memory:` (#941): its driver opens `:MEMORY:`
or `:Memory:` as a literal file of that name, so a mixed-case variant is classified as that file
and follows the file rules below. File-backed forms additionally
need their path under a declared root — [`datapipelines.datasources.file-roots`](configuration.md#326-datasource-pools),
default empty = refused for everyone. And because the registered credential to such an engine is
its admin, the pool never uses it: connections to an in-process H2 datasource run as a freshly
minted non-admin user (§4.2A), the same discipline staging applies to tempdb (staging §9.5).

**Normalize-on-read, second instance (050/R3):** the `introspection_include_schemas` rule above
has a sibling — every §5.6 SERVER_MANAGED key is stripped from `properties.hikari` when a row is
read (`DatasourceRow.toDatasource`, the one boundary behind GET, PUT-revalidation and pool build),
so a row written outside the API cannot fail an unmodified GET→PUT round-trip with 400 nor flip
the real pool flag at build time. Normalize at both boundaries; the same rule, twice.

### 3.4 Credential kinds

**A credential travels ONLY in `credential`** — never in `jdbc_url`, never in `properties.*`. `credential.secret` is encrypted at rest (§7.1); `jdbc_url` and `properties_json` are stored plaintext and returned to `read`-scope principals (§3.2). §5.6 refuses credential-bearing keys in both of those carriers, in both directions. There is no third carrier and no exception.

`credential.kind` says WHAT the stored secret is. It decides which fields may be present, and the **adapter** — not the caller — decides where the driver wants it (§4.2 `applyCredential`). A caller says "this is a token"; it never says "put it in the password slot", because that is a fact about a pinned driver.

| `kind` | `username` | `secret` | What it is |
|---|---|---|---|
| `password` | **required** | required on create | A database login. The pre-087 shape, and still the default when a payload names no kind. |
| `token` | optional | required on create | A bearer or personal access token. Placed in the password slot by every shipped adapter (AWS RDS IAM auth, Azure AD auth, and Snowflake's PAT all read it there); a driver that spells it differently overrides `applyCredential` — Databricks wants the literal `UID=token` with the PAT in `PWD`. |
| `private_key` | must be absent | required on create | A PEM private key (Snowflake key-pair auth). Any passphrase is that dialect's own typed field, never a second credential. |
| `service_account_json` | must be absent | required on create | One service-account JSON document (BigQuery). |
| `none` | must be absent | must be absent | Nothing is stored: an IAM role or instance profile supplies the authority, the OS does, or the datasource is an embedded FILE database with no authentication — which is what the demo's SQLite and DuckDB entries always were, previously wearing a dummy password because the contract had no way to say so (§8A.1). |

Values are catalogued in [Enums §5A](enums.md#5a-credentialkind--what-a-datasources-stored-credential-is).

**Which kinds a dialect accepts is a property of its pinned DRIVER**, declared by the adapter (`DialectAdapter.supportedCredentialKinds`) and enforced at save: a kind outside the set is refused with `datasource.validation.properties_invalid` naming what the dialect does accept. Fail-closed, because the alternative is a stored row whose kind the pool build silently ignores.

| Dialect | Accepted kinds | Why |
|---|---|---|
| `POSTGRES`, `MYSQL`, `MSSQL`, `ORACLE` | `password`, `token` | A login, or a bearer token in the password slot (RDS IAM, Azure AD). |
| `H2`, `SQLITE`, `DUCKDB` | `none`, `password` | Embedded engines: H2 may have a login, SQLite and DuckDB have none. `password` stays accepted because every pre-V13 row carries it. |

`private_key` and `service_account_json` are in **no** shipped dialect's set. They are catalogued for the reference targets — Snowflake key-pair auth, BigQuery service accounts — and are refused by every adapter that exists today. Adding the dialect adds the kind to its set; nothing else about the contract, the column, the wire or the encryption changes, which is the point of the seam.

**On update, a kind CHANGE requires a secret.** An update that omits the secret keeps the stored one (§11) — but only while the kind is the same. Changing the kind without supplying a new secret would relabel the stored one as something it is not, and `none` → any other kind would leave `credential_encrypted` NULL against V13's `chk_datasource_credential_present`, turning a refusal the caller can act on into a constraint violation they cannot. Refused with `datasource.validation.password_missing`. Moving TO `none` is the exception and needs nothing: it clears the column.

**Storage is kind-agnostic** (§7.2): whatever the secret is, it is one blob under the same versioned AES-GCM envelope with the datasource name as AAD. Key rotation (§7.3) does not care what the plaintext means, so a new kind needs no crypto work at all.

---

## 4. Supported Dialects

### 4.1 Dialect catalog

The `Dialect` value set is owned by [Type System §5](type-system.md#5-source-to-canonical-mapping-tables); this table is the driver/licensing view of it. Which drivers actually ship in the published image versus opt-in profile versus `lib/` drop-in is stated once in the [Deployment spec](deployment.md) driver matrix.

| Dialect | JDBC driver (Maven coordinates) | License | Notes |
|---|---|---|---|
| `POSTGRES` | `org.postgresql:postgresql` | BSD-2-Clause | Clean license, ships in core. |
| `ORACLE` | `com.oracle.database.jdbc:ojdbc11` | OTN | **User-supplied via optional Gradle profile** — see §10. |
| `MSSQL` | `com.microsoft.sqlserver:mssql-jdbc` | MIT | Clean license, ships in core. |
| `MYSQL` | `com.mysql:mysql-connector-j` | GPL-2.0 with FOSS exception | **Verify redistribution terms before bundling** — treated as user-supplied (`-Pmysql` profile) until verified. See the [Deployment](deployment.md) driver matrix. |
| `H2` | `com.h2database:h2` | MPL 2.0 / EPL 1.0 | Clean license, ships in core (also used for staging). |
| `DUCKDB` | `org.duckdb:duckdb_jdbc` | MIT | Clean license, ships in core. |
| `SQLITE` | `org.xerial:sqlite-jdbc` | Apache 2.0 (with SQLite public-domain bundled) | Clean license, ships in core. |
| `LAKE` | `org.duckdb:duckdb_jdbc` | MIT | Object storage read in place — Parquet and Iceberg on S3 — with DuckDB as the engine. **The same driver as `DUCKDB`, a different §5.6 posture**: the embedded adapter locks `enable_external_access = false` and a lake cannot read S3 with that lock on, so the two are separate dialects rather than one dialect with a mode — a mode would make the refusal set a function of row data, which §5.6's enum-total lookup exists to prevent. Its typed configuration is `properties.dialect.*` and its connect-time setup is §4.2A; the offering built on it is **dp-lake** — the dp-catalog registry, per-table views, registry introspection, engine limits and bundled extensions are §8C. |

**In-process dialects (#186).** H2, DuckDB and SQLite run their engine INSIDE the server JVM,
and so does `LAKE` — the dp-lake offering is the same embedded DuckDB with external access ON
(it reads object storage in place) and no local-filesystem lock, so registering a lake is a
super-admin act too, whatever its URL form says. For H2
the URL form decides: `mem:`/`file:`/bare path are in-process; `tcp:`/`ssl:` are network clients
of an H2 server and are not. The four prefixes are read **case-sensitively, exactly as the
driver reads them** (#186b) — a mixed-case `MEM:`/`FILE:`/`TCP:`/`SSL:` is not the lower-case
form, it is an unknown form and refused for every role, because the driver would otherwise open
it as a literal file under the process's working directory. In-process and file-backed
registrations are **super-admin-only**
(§3, "who may register what"), file paths must sit under `datapipelines.datasources.file-roots`
(§9), and an in-process H2 datasource's pool connections run as a de-privileged per-build user
(§4.2A). DuckDB and SQLite carry their own connect-time hardening — `enable_external_access =
false` and `limit_attached = 0`, pinned in `EmbeddedDialectBehaviorTest` — which stays on top of
those rules, not instead of them.

### 4.2 Dialect adapter interface

```kotlin
interface DialectAdapter {
    val dialect: Dialect
    val jdbcDriverClassName: String
    val defaultProperties: Map<String, String>          // driver-level defaults; overridable by properties.jdbc.*
    val typeMapper: IngressTypeMapper                   // JDBC types → canonical types
    val refusedPropertyKeys: Set<String>                // dialect additions to the §5.6 refusal set (may add, never shrink)
    val supportedCredentialKinds: Set<CredentialKind>   // §3.4 — what this dialect's pinned driver can authenticate with
    fun applyCredential(config: HikariConfig, datasource: Datasource, secret: String?)  // §3.4 — kind → driver slot
    fun validateJdbcUrl(url: String): ValidationResult  // dialect-specific URL validation (§6.1)
    fun buildHikariConfig(datasource: Datasource): HikariConfig   // entity fields + defaults + properties.* (§5)
}
```

#### Namespace shapes

`namespaceShape` replaces the boolean `schemaArrivesInCatalog`, which could express exactly two shapes — "MySQL" and "everyone else" — and therefore could not describe any of the connectors on the roadmap.

```kotlin
data class NamespaceShape(
    val labels: List<String>,               // the engine's own words, OUTERMOST first; size = depth
    val levels: Int,                        // how many of them a caller can browse and filter on
    val innermostArrivesInCatalog: Boolean, // the former schemaArrivesInCatalog (Connector/J)
)
```

`labels` is not decoration: an agent told to pass `catalog.schema` on Databricks and `project.dataset` on BigQuery writes correct SQL; one told to pass "the schema" guesses. `levels` is often smaller than the depth — Postgres and H2 are `[database, schema]` but a connection can only ever see the database its URL named, so exactly one level is browsable.

| Dialect | `labels` | `levels` | Notes |
|---|---|---|---|
| `POSTGRES`, `H2`, `MSSQL` | `[database, schema]` | 1 | The database is fixed by the JDBC URL. H2's catalog argument IS honoured by the pinned driver (a wrong catalog matches nothing — probed 2026-09-07 against h2 2.3.232); pgjdbc ignores it. Raising MSSQL to 2 needs a probe of mssql-jdbc's cross-database `getTables`, which round 087 did not run. |
| `MYSQL` | `[schema]` | 1 | Arrives in the JDBC **catalog** (Connector/J's default): `innermostArrivesInCatalog = true`. |
| `ORACLE` | `[schema]` | 1 | No catalogs at all — `getCatalogs()` is empty. |
| `SQLITE` | `[]` | 0 | No namespace dimension whatsoever (the former `introspectionSchemaless`, now `NamespaceShape.isFlat`). |
| `DUCKDB` | `[catalog, schema]` | 1 | DuckDB has real catalogs, but this adapter's `enable_external_access = false` lock makes `ATTACH` impossible (verified 2026-09-07 against duckdb_jdbc 1.5.5.1: *"file system operations are disabled by configuration"*), so an embedded datasource has exactly one user catalog. |

**Reference shapes — the contract, not an implementation.** These are the four connectors this seam was designed against; none of them ships today, and each is one `NamespaceShape` away:

| Reference target | `labels` | `levels` | Source (read 2026-09-07) |
|---|---|---|---|
| Snowflake | `[database, schema]` | 2 | `jdbc:snowflake://…/?warehouse=…&db=…&schema=…` — the URL names both. |
| Databricks (Unity Catalog) | `[catalog, schema]` | 2 | docs.databricks.com: assets "follow a three-level namespace (`catalog.schema.object`)"; the JDBC driver's `ConnCatalog`/`ConnSchema` set the connection default for both. |
| BigQuery | `[project, dataset]` | 2 | Google's BigQuery JDBC driver takes `ProjectId` in the URL; datasets are the inner level. |
| A lake over S3 (DuckDB, `ATTACH`ed catalogs) | `[catalog, schema]` | 2 | Verified 2026-09-07 against duckdb_jdbc 1.5.5.1 — see §7A. |

Every one of them is TWO browsable levels, which is what the wire, the filters and the introspector now carry.

`applyCredential` is the ONE place a credential KIND becomes a driver slot. The default covers every shipped dialect: `none` sets neither field (an embedded file database has no login, and Hikari must not be handed a placeholder), and every other supported kind goes into the standard `username`/`password` pair. A dialect whose driver spells a kind differently overrides it, and the caller never learns the difference.

`buildHikariConfig` is the single place the two passthrough maps are applied, so the save-time test pool build (§5.4) and the runtime pool build (§5.2) cannot diverge.

Each dialect has an implementation:
- `PostgresDialectAdapter`
- `OracleDialectAdapter`
- `MssqlDialectAdapter`
- `MysqlDialectAdapter`
- `H2DialectAdapter`
- `DuckdbDialectAdapter`
- `SqliteDialectAdapter`
- `LakeDialectAdapter` — §4.1's `LAKE`: the DuckDB driver without the embedded lock, plus the §4.2A connect-time setup (extensions, the S3 secret, ATTACHes, the §8C.4 limits).

### 4.2A Connect-time setup and typed dialect configuration

Two seams, added in 087 for the same reason: a warehouse or lake connector needs the engine put into a state before any query runs, and that state is CONFIGURATION, not SQL somebody types.

**`connectionInit(datasource): List<String>`** — statements HikariCP runs on every new connection in the pool, via `connectionInitSql`. That property existed and was unreferenced; it is now the seam. The list is joined with `;` into Hikari's single slot, so the sequence stays inside the config the save-time test pool build (§5.4) checks.

Two rules make it safe:

1. **Generated from typed fields, never from operator or author text.** On an embedded engine this SQL runs inside the app's own process; a free-text connect hook would re-open the §5.6 `INIT` / `session_init_sql_file` surface under a friendlier name.
2. **`connectionInitSql` is server-managed** (§5.6, DS-SEC-22). It was reachable through `properties.hikari` before 087 — arbitrary connect-time SQL, in-process on DuckDB and SQLite — and nobody had set it, which is luck rather than containment. It is now refused in both carriers and derived by the adapter.

**`properties.dialect.*`** — a third reserved namespace beside `hikari` and `jdbc` (§12.1's frozen shape, amended additively). Unlike those two it is **typed and adapter-validated**: `DialectAdapter.validateDialectProperties` refuses unknown keys and bad values key by key, and the DEFAULT implementation refuses the whole namespace. A dialect gains `dialect.*` keys by declaring them, never by an adapter forgetting to look — silently ignoring an unrecognized key would let a typo look like a working setting, which is the failure this namespace exists to avoid.

Reference uses, none of them implemented: Snowflake `dialect.warehouse` / `dialect.role`, Databricks `dialect.http_path` / `dialect.catalog`, and the shipped lake adapter's `dialect.catalog.kind` / `catalog.ref` / `region` / `endpoint` / `url_style` / `unsigned` / `attach`.

**The `LAKE` adapter's setup**, in the order it runs:

| Step | Emitted when | What |
|---|---|---|
| `INSTALL`/`LOAD` | `dialect.catalog.kind` is declared | `httpfs` + `aws`, plus `iceberg` for the Iceberg kinds (`glue`, `s3_tables`, `rest`). |
| Set the AWS credential policy | After the AWS extension loads | Disable implicit host credential fallback for the entire engine. |
| Set the extension repository policy | Every lake engine, after the adapter's extension statements | Forbid custom repositories. The view prelude can still load bundled or default-repository extensions. |
| `CREATE OR REPLACE SECRET dp_lake` | `dialect.catalog.kind` is declared | `TYPE s3` with `PROVIDER credential_chain` for `credential.kind: none` (the IAM chain), or `KEY_ID`/`SECRET` from the stored credential for `kind: password`. Plus `REGION` / `ENDPOINT` / `URL_STYLE` when declared. |
| `ATTACH … (READ_ONLY)` | `dialect.attach` names `alias=location` pairs | Read-only is not configurable: a lake datasource is a READ connector. A location is a file path or an `s3://`, `https://` or `file://` URL (below). |

The adapter also renders the temporary `dp_lake_outputs` secret exclusively for the compaction scratch database initializer.

**What an `attach` location may be (#1229).** The engine reads a location that starts with two or more letters, digits or underscores and a colon (`word:rest`, not `word://rest`) as the name of a storage type rather than a path, and would load an add-on for it. DP refuses such a location at save with `datasource.validation.properties_invalid` on `properties.dialect.attach`; the only words accepted are `duckdb:` and `iceberg:`. A row stored before the rule is refused with the same code when its pool is built, so it does not open. A path whose name holds a colon is written with a directory in front of it (`./a:b.db`).

A lake with **no** `catalog.kind` — data on a mounted volume, an NFS export, files a sidecar syncs — emits neither extensions nor a secret. That conditional is not a convenience: `INSTALL httpfs` needs egress to DuckDB's extension repository, and emitting it for a datasource that never touches the network would turn an air-gapped deployment's working configuration into a connect failure.

**What 087 proved, and what it did not.** The local path is proven end to end against a real pool (a LAKE datasource ATTACHing two DuckDB files opens, runs its `connectionInit`, and reports both catalogs — while the same datasource on the `DUCKDB` adapter cannot, because the lock forbids it). The S3 path is asserted at the level of the SQL the adapter generates, not against a bucket: a real S3 needs cloud credentials, and whether `duckdb_jdbc` can `INSTALL`/`LOAD` the three extensions from the app's container — or whether they should be bundled into the image — is spike work the lake connector owns.

**The H2 in-process pool is de-privileged (#186, A3).** Registering an in-process H2 datasource
takes a super admin, and the registered credential is that database's ADMIN — so the pool never
opens a connection with it. At pool build the registered credential runs a two-phase bootstrap
(`H2RestrictedSession`, the staging §9.5 shape shared): it creates or rotates `DP_H2_RESTRICTED`
with a per-build random password (grantless of admin rights; `ALTER ANY SCHEMA` + schema-wide DML,
which the workload needs and which a driver pin in `H2InProcessPoolTest` proves), and the pool's
operational connections authenticate as that user. Author SQL through a node or `sql_probe`
against such a datasource is then refused H2's admin surface (`FILE_READ`, `CREATE ALIAS`, …) with
SQLState `90040` — classified as permission-denied, answered as `datasource.table_forbidden` on
the probe wire, never a 500. Two mechanical details: H2 executes a URL's admin-gated settings
(`DB_CLOSE_DELAY`, `CACHE_SIZE`, `TRACE_LEVEL_FILE` and the rest of `Set.java`'s
`checkAdmin()`-guarded family — H2 2.3.232) as `SET` commands on every session open, so the
bootstrap URL keeps them (they apply once, database-scoped) and operational connections open
against the URL with them stripped (#186b — before it, only `DB_CLOSE_DELAY` was stripped and a
datasource carrying any other admin-gated setting could not open a pooled connection); and a
rotation over a pre-existing file database clears the ADMIN flag a stored `DP_H2_RESTRICTED` may
carry (`ALTER USER … ADMIN FALSE`), not merely re-passwords it.

**H2 never receives a dashboard end user's id (#1135).** H2 writes its own driver trace, to a file or to standard
output, outside the application's logging, and that trace can quote a bound value. So the statement lease refuses
every statement that binds the end user's id on any H2 datasource (by its dialect or a `jdbc:h2:` URL; memory, file,
bare path or network, traced or quiet) before it leases a connection, with SQLState `0A000` and the log line
`datasource.identity_statement_refused` ([Observability §3.4](observability.md)). No URL setting enables it. A
parameter set's picker that reads the id is refused on an H2 datasource long before that point
([Dashboards §2.2](dashboards.md)).

The file-roots rule is a fact of the pool's whole life, not only of registration (#204): every
pool build re-checks the declared roots against the URL's path — the FILE itself resolved, so a
symlink as the final path component whose target leaves every root is refused, as is a file that
moved after its save, or a root later removed from configuration. The refusal carries the
catalogued `datasource.validation.workspace_forbidden` (the in-process gate's code — the
validator's own save-time roots refusal is `jdbc_url_malformed` on `jdbc_url`, §9); nothing is
poisoned, and the next build with the file back under a root succeeds. A restricted password rotated
outside this pool — a second instance building the same file, a restore, a hand edit — repairs by
the same door: the warm connections keep serving, the first post-build connection creation fails
with H2's `28000`, the pool's lease carries that SQLState to the manager, which evicts the pool,
and the next acquisition rebuilds it through the bootstrap above, rotating the password again.
Until that rebuild connections fail; the error surfaces unchanged — no retry loop, no masking.

### 4.3 Type mapper integration

Each dialect's `typeMapper` implements the per-dialect mapping tables in [Type System §5](type-system.md#5-source-to-canonical-mapping-tables). Adding a new dialect = writing a new `DialectAdapter` + `IngressTypeMapper` (~100–200 lines).

---

## 5. Connection Pool Configuration

HikariCP is the connection pool. Tuning is expressed as **two namespaced passthrough maps** under `properties` — there is no allowlist of supported keys in this spec.

**`properties.hikari.*` — pool properties.** Every entry is applied **verbatim** to `HikariConfig` using HikariCP's own property names and units (camelCase names; all durations in **milliseconds**, as HikariCP defines them). Any property HikariCP supports is therefore usable without a spec change. Illustrative — *not* exhaustive, *not* an allowlist:

**The eight tunable keys (094).** These are what the create/edit dialog renders and what the range rules below police. Every one is HikariCP's own property name; the "Default" column is the EFFECTIVE default this server applies, and the "From" column says which layer supplied it — `dialect` (a `DialectAdapter.defaultHikariProperties` declaration), `server` (this product's), or `HikariCP` (the library's own, read from a fresh `HikariConfig` rather than transcribed). **No shipped dialect overrides a pool setting today**, so the `dialect` layer is empty and the table below is the same for every dialect; the layer exists because the resolution is the adapter's to make and a form that hard-coded today's answer would be silently wrong on the first dialect that disagrees.

| `properties.hikari` key | Unit | Default | From | Floor | Description |
|---|---|---|---|---|---|
| `maximumPoolSize` | count | 10 | HikariCP | ≥ 1 | Max connections to the underlying DB. |
| `minimumIdle` | count | 2 | server | 0 | Idle connections kept warm. `0` = keep nothing warm. Never more than `maximumPoolSize`. |
| `connectionTimeout` | ms | 30000 | HikariCP | ≥ 250 | Max wait to acquire a connection from the pool. `0` = wait forever. |
| `idleTimeout` | ms | 600000 | HikariCP | ≥ 10000 | Idle connection max age. `0` = never close an idle connection. Must sit ≥ 1000 ms below `maxLifetime`. |
| `maxLifetime` | ms | 1800000 | HikariCP | ≥ 30000 | Connection max age — forces reconnect. `0` = no maximum. Keep it under the source DB's own timeout. |
| `keepaliveTime` | ms | 120000 | HikariCP | ≥ 30000 | Idle-connection ping, so a firewall or proxy does not drop it. `0` = off. Must be less than `maxLifetime`. |
| `validationTimeout` | ms | 5000 | HikariCP | ≥ 250 | How long the liveness check may take before a connection is considered dead. |
| `leakDetectionThreshold` | ms | 0 (off) | HikariCP | ≥ 2000 | Log a possible leak when a connection is held longer than this. Must not exceed `maxLifetime`. |
| … any other HikariCP property | — | HikariCP's own | HikariCP | — | Still accepted as passthrough, judged by the save-time pool build (§5.4). Not offered in the dialog. `connectionInitSql` and `readOnly` are §5.6-refused. |

**The ranges are REFUSALS, and that is the point (094).** `HikariConfig.validateNumerics()` enforces almost all of these floors by logging a WARN and **overwriting** the value: `maxLifetime = 5000` silently becomes 1 800 000, `keepaliveTime = 10000` silently becomes 0 (disabled), `leakDetectionThreshold = 500` silently becomes 0, `minimumIdle = 50` against `maximumPoolSize = 10` silently becomes 10, and an `idleTimeout` within a second of `maxLifetime` is silently disabled. (Only `connectionTimeout`, `validationTimeout`, a `maximumPoolSize` below 1 and a negative `minimumIdle` are hard refusals in HikariCP's own setters.) The value the row stores and the screen shows would then not be the value the pool runs with, and nothing would say so — so every one of them is refused at save with `datasource.validation.properties_invalid`, naming the key and the floor. None of these rules is invented: each restates a rewrite HikariCP would otherwise perform, and the test that justifies them builds a real pool with each out-of-range value and asserts the rewrite.

**A field left at its default is not persisted.** The dialog prefills every field with the effective default; only values that DIFFER are written to `properties.hikari`. Freezing today's defaults into every datasource created through the form would mean a later change to a product default reached nothing.

**Reading the effective settings.** `GET /api/v1/datasources/{name}` and the `datasources_get` MCP tool return a `pool` object beside `properties`: each key's effective value, its unit, and its source (`configured` / `dialect_default` / `application_default` / `hikari_default`). `properties.hikari` is what the row STORES — empty for almost every datasource; `pool` is what the pool RUNS with.


**Server-managed keys.** `jdbcUrl`, `username`, `password`, `driverClassName`, `dataSourceClassName`, `poolName`, `metricRegistry`, and `healthCheckRegistry` are derived from the entity and from the dialect adapter. Supplying any of them under `properties.hikari` is a validation failure (`datasource.validation.properties_invalid`) rather than a silent override.

**`properties.jdbc.*` — driver connection properties.** Every entry is passed through as a JDBC connection property (`HikariConfig.addDataSourceProperty`), i.e. what the driver would read from the `Properties` argument of `DriverManager.getConnection`. Values are strings. This is where TLS and driver-specific behavior live; the meaningful keys are the **driver's**, and each dialect adapter contributes `defaultProperties` (§4.2) that callers may override.

Postgres TLS example (`sslmode` values are the [`SslMode`](enums.md#14-sslmode--datasource-tls-mode) catalog):

| `properties.jdbc` key (PG) | Example | Description |
|---|---|---|
| `ssl` | `"true"` | Enable TLS. |
| `sslmode` | `"verify-full"` | `disable` \| `prefer` \| `require` \| `verify-ca` \| `verify-full`. |
| `sslrootcert` | `"/etc/ssl/certs/pg-prod-ca.pem"` | CA cert path on the **server** filesystem. |

Other dialects use their own equivalents (MSSQL `encrypt`/`trustServerCertificate`, MySQL `useSSL`/`sslMode`, Oracle wallet properties); this spec does not restate driver documentation.

**Rationale.** An allowlist of pool keys guarantees the one property an operator needs is the one we forgot. Passthrough plus save-time pool construction (§5.4) gives full coverage *and* fails invalid configuration before the row is written.

### 5.1 Pool sizing guidance

Per datasource, `properties.hikari.maximumPoolSize` should be sized to:
- **Support concurrent pipeline node executions** against this datasource.
- **Stay under the source DB's connection limit.**

Default 10 is conservative. High-traffic datasources can be tuned up. `datapipelines.executor.max-parallel-nodes` ([Configuration §3.2](configuration.md#32-executor), default 4) means up to 4 simultaneous queries against the same datasource within one execution; across executions, the pool is shared, so the practical upper bound is `max-parallel-nodes × concurrent executions touching this datasource`. With N replicas the bound of §5.7 applies — **N pools per datasource: `maximumPoolSize × replicas ≤ the source DB's connection limit`**.

### 5.2 Pool lifecycle

- Pool created lazily on first lease.
- Pool kept alive for the datasource's lifetime.
- On datasource update (PUT), the old pool is **retired** and the next lease builds a new one from the new row.
- On datasource delete (soft), the pool is **retired** and new leases miss it.
- The managed lake datasource's pool (§8C.10) is also retired when its generation is older than `datapipelines.lake.reads.max-generation-age-seconds` (checked at each lease, and by the reaper's every pass when nothing leases, with no statement either way), and when the freshness tick finds that the catalog has changed since the generation was built. Either way the next lease builds a new generation from the catalog.

#### Retire, then close (094)

Until 094 a save or delete removed the pool from the map and `close()`d it in the same breath — and `HikariDataSource.close()` **aborts** the connections still in use once its shutdown grace elapses. An execution that happened to be mid-statement against that datasource lost its connection and failed. Retirement splits the two halves that were being conflated:

1. **Retire.** The pool leaves the live map at once (new leases miss it and build a fresh pool from the new row, exactly as before), its `minimumIdle` is set to `0` so the house-keeper stops refilling a pool nobody may lease from, and `HikariPoolMXBean.softEvictConnections()` runs: idle connections close now, in-use connections are marked and close when their borrower returns them — **never mid-statement**. Every actual `LAKE` generation retirement (managed or external, when `generation != null`) logs one INFO `lake.generation_retired` carrying the initiating `trigger` outside the map lock ([Observability §3.4C](observability.md#34c-the-lake-instance-events-152)); missing pools, failed identity checks, capped freshness ticks, suppressed duplicate projection repairs and application shutdown emit none.
2. **Reap.** A per-instance scheduled tick closes each retired pool once its `activeConnections` reaches 0 — or at the **ceiling** (`datapipelines.datasources.retire-ceiling-seconds`, [Configuration §3.26](configuration.md#326-datasource-pools); default = `node-query-timeout-seconds` + 30 s), whichever comes first. **A retired managed lake generation (§8C.10) has its own ceiling** (#824): `datapipelines.datasources.managed-retire-ceiling-seconds`, default `node-query-timeout-max-seconds` + 30 s (930 s shipped), because a managed node may raise its statement timeout up to that maximum and a generation is retired by its age bound or the freshness tick, not because its readers finished. Every other retired pool keeps the general ceiling. Each pool's deadline is stamped at retirement from the ceiling that applies to it, and the ceiling close's WARN reports that pool's own `ceiling_seconds`. A genuinely hung statement must not pin a deleted datasource's pool forever. A ceiling close logs one WARN naming the datasource and the connections it took down ([Observability §3.4A](observability.md#34a-the-pool-retirement-events-094)) and increments `datapipelines.datasource.pool.hard_closed`; every retirement increments `datapipelines.datasource.pool.retired`.

Retiring pools are held in a **queue, not a map keyed by name**: a datasource saved twice in quick succession, with a lease in between, legitimately has two pools draining at once, and a name-keyed map would drop the first one un-closed. Application shutdown closes everything at once — `ExecutionDrainLifecycle` has already cancelled the live statements by then.

#### A LAKE pool generation owns its engine (152, #128)

For a `LAKE` datasource the pool is more than a set of connections: it OWNS one embedded DuckDB instance. Each pool build — the first lease, and every rebuild after a retire — is a **generation**: it opens ONE retained owner connection on the datasource's URL, initializes the instance on it exactly once (extensions, the S3 secret, ATTACHes, the engine limits of §8C.4, the per-table views of §8C.2), and keeps that connection open, never leased, for the generation's life. Every physical connection HikariCP opens is the driver's `duplicate()` of that owner — a second connection to the SAME instance — plus the session-scoped search path. Hikari's own lifecycle is unchanged: leases, validation, `maxLifetime` and idle replacement all still happen, but replacing a physical connection no longer discards the engine, its catalog or its **external-file cache** — until 152 every physical connection was its own instance, so a routine replacement (every 22.5–30 min by Hikari's defaults) sent the next scan of the same objects back to a cold read (the #128 timeouts).

The ownership rules, each pinned by a test that its inverse turns red:

- **One owner = one generation = one instance.** A rebuild opens a NEW owner, so a retiring generation and its replacement never share catalog, secret or cache state, and two datasources never share an instance — the anonymous `jdbc:duckdb::memory:` URL has no process-global name to collide on. An in-flight reader on the old generation keeps its snapshot; new leases see the new rows.
- **Retire leaves the owner alive; reap closes it — and ONE caller owns the whole close.** The old generation's instance lives while its leases drain under the rules above and is released by the reaper's close, which is a fixed sequence: the owner is marked retiring (no new physical connection may join the generation from here on), every registered handle receives an independent physical close attempt, one thread per handle (`lake.instance_readers_interrupted`). A native reader can remain blocked in I/O; managed reader pins follow confirmed physical closure (§8C.10), Hikari shuts down (its bounded wait for a connection mid-creation, then its existing abort-at-the-ceiling policy for a stuck borrower), then the owner is released. The physical close attempts start before Hikari's shutdown so its wait for a connection still being created cannot delay starting them; it reaches only this generation's handles, never another generation's. **The reaper's pass never runs a close itself:** it hands each one to a `dp-pool-close` thread (one per close, daemon) and moves on, so a slow or stuck close never delays the next pass. A close still running at its own deadline after the hand-off (#840: that pool's HikariCP `connectionTimeout`, Hikari's three fixed 10 s shutdown waits, 5 s for the owner release and, for a managed generation only, the bound of its reader-pin release, which is the metadata pool's `connectionTimeout` plus the pin DELETE's 5 s statement bound plus the driver's 10 s cancel wait, because against a server that never answers a statement ends only when the driver's cancel gives up (#837); 65 s for a pool on HikariCP's 30 s default, 90 s for a managed generation on a 30 s lake pool with the metadata pool's shipped 10 s acquire bound (§3.13, #837)) is logged once as `datasource.pool_close_stuck` with that `deadline_seconds` and counted (`datapipelines.datasource.pool.close_stuck`), never retried; a close that throws is logged as `datasource.pool_close_failed`. Application shutdown closes every pool synchronously, as before. The first `close()` runs all three steps; a concurrent or later `close()` returns at once without touching the owner — the same contract `HikariDataSource.close` has for its own second caller, and the reason the guard sits before Hikari's close rather than around the release. **Every physical connection the generation creates stays registered with it until its closure is CONFIRMED** — the driver has returned from `close()` without throwing, through the connection's own wrapper (a throwing close, an `abort()` — asynchronous by JDBC contract, refused outright by the pinned DuckDB driver — or a close still in flight on another thread leave it registered). At the generation's release, whatever is still registered is released by the generation itself. Since #818d physical closes start before Hikari shuts down. Handles already confirmed closed leave the registry; refused or still-running closes remain counted at release. Before #818d these reached the release: a creation that straddled the shutdown and was refused by Hikari's already-closed bag (HikariCP does not close what it refuses — its JDBC setup and bag admission run after the datasource has returned the connection, past any retire check), a borrower Hikari abandoned at its own ceiling, and a handle whose earlier close the driver refused are all closed there, and counted in the `lake.instance_handles_closed` WARN as `closed` / `already_closed` / `in_flight` / `close_failures` ([Observability §3.4C](observability.md#34c-the-lake-instance-events-152)). **Ownership is a per-handle protocol** (one metadata lock per handle, one monitor for the registry, no driver call under either, nothing waits): at every instant an identifiable actor owes the next close attempt — the holder while it is inside the driver, the generation until its release has passed, the in-flight closer after the release found it inside the driver (the hand-off is decided in that closer's own failure transition, so it cannot be missed), and the creator for a duplicate refused at registration (registered for accounting; closed by the creator; left to the release if it has not run, retried once by the creator if it has). **The attempt bound, exactly:** every explicit `close()` makes at most one driver attempt of its own plus at most one hand-off retry over the handle's life; a concurrent close that finds another close in flight returns immediately without making an attempt; the generation makes at most one per handle; a `SQLException` and a nonfatal `RuntimeException` from the driver are the same failure transition and never leave a handle mid-close with its actor gone, never skip a sibling, never skip the retained owner. If the generation wins the close and a concurrent holder returns while it runs, a refusal of that sole generation attempt is a counted, reported residual even if the refusal was transient; there is no guaranteed second attempt in that order. The retained owner connection itself gets one close attempt under the same policy — an `SQLException` or a nonfatal `RuntimeException` is contained and reported (`lake.instance_owner_close_failed`, and `lake.instance_closed` says `retained_owner_closed=false`), never propagated: the release runs inside the shared pool manager's loop over every retired pool, and one lake's driver fault must not stop the cleanup of the pool behind it. The instance is freed only after every physical handle closes. A managed generation retains its reader pins while any handle remains physically live; the residuals are a duplicate whose every permitted close the driver refuses (registered, counted, reported once as `lake.instance_handle_exhausted`) and a retained owner connection the driver refuses to close (reported once) — neither is ever called closed.
- **Fully initialized or not at all.** A strict-init failure (adapter init, prelude) or a failed Hikari construction closes the owner before the error propagates; no half-initialized instance is ever handed to a pool. A per-table view failure is isolated as before (§8C.2).
- **No silent reconnect.** If the owner is ever lost, new leases fail with a connection exception (SQLSTATE `08003`) naming the datasource and generation, logged once — the pool never opens a fresh engine behind the caller's back, because that engine would carry none of the generation's views or secrets. Retire-and-rebuild is the remedy.
- **The owner is not a borrower.** It occupies no `maximumPoolSize` slot and is not an active connection in the reaper's count or the metrics.

**Scope of the shared instance.** Every shipped and documented LAKE URL is the anonymous in-memory form, and the isolation above is exactly that form's. A `jdbc:duckdb:memory:<label>` or file-backed `jdbc:duckdb:/path.db` URL passes validation and takes the same owner path, but those URLs name a JVM-wide instance the driver shares by name/path — two datasources on the same label, or a retiring and a fresh generation of one, share it. That sharing pre-dates 152 and is not changed by it; the anonymous URL is the supported shape. Saved URLs are never rewritten. The registration pre-flight, the §8.1 probe and the save-time test build (§5.4) each open their own scratch engine and never join a live generation.

**Reconcile on (re)subscribe.** §5.7's Redis channel is fire-and-forget: a message published while an instance was disconnected is gone, and pub/sub has no replay. So every instance also implements the subscription callback its listener container fires on the initial subscribe AND after every reconnect, and each callback compares the `updated_at` its live pools were built from against the rows — retiring every pool whose row has moved or gone. One two-column query, no Redis key, no TTL, nothing to expire wrong. A missed ping is caught at reconnect, by comparison rather than by replay.

**Concurrency.** `poolFor(datasource)` (§6.1) is called from many executor coroutines at once, so lazy initialization must be **atomic**: pools live in a `ConcurrentHashMap<String, ConnectionPool>` keyed by datasource name and are created with `computeIfAbsent`, so exactly one `HikariDataSource` is constructed per datasource even under a concurrent first-lease burst. Two consequences the implementation must respect:

- The mapping function does no blocking I/O beyond `HikariDataSource` construction (Hikari fills the pool asynchronously; `initializationFailTimeout` is left at Hikari's default for runtime pools, so an unreachable DB surfaces as a lease failure, not a map-wide stall).
- Replacement on update/delete is `remove()`-then-`softEvict()` on the **retired** pool, never anything at all on a pool still reachable from the map — in-flight leases drain against the old instance while new leases go to the new one. The `close()` belongs to the reaper above, not to the save.

### 5.3 Lease lifecycle

```kotlin
suspend fun <T> withConnection(datasourceName: String, block: (Connection) -> T): T {
    val datasource = registry.get(datasourceName) ?: throw DatasourceNotFoundException(...)
    val pool = poolFor(datasource)
    val connection = pool.connection    // blocks up to hikari connectionTimeout
    return try {
        block(connection)               // caller sets Statement.setQueryTimeout per §5.5
    } finally {
        connection.close()              // returns to pool
    }
}
```

No credential decryption happens on this path — the pool already holds the credential from its build (§7.4).

Acquisition timeout (`properties.hikari.connectionTimeout`, 30 000 ms default) exceeded → `pipeline.node.datasource_connection_failed`.

#### The selector lease's cleanup endings (#336)

`ReadOnlyStatementLease`'s endings (§7D's read path) follow one rule at each of its three seams:

- **Unwinding under a primary failure** — a refused statement or connection close while `open`'s own failure propagates — attaches the refusal to that failure with `addSuppressed`. The primary stays the result; the refusal is never discarded.
- **A refused cancel in `abandon()`** is one WARN (`event=datasource.lease_cleanup_failed`, class + SQLState, the datasource named — [Observability §3.4L](observability.md#34-whats-logged-per-module)), and the discard runs unconditionally: the connection is never returned to service because a cancel did not land.
- **A refused close** is one WARN per refused ending (statement, connection), and **a connection whose `close()` failed is DISCARDED, never returned** — a driver that refuses the close may hold session state the pool would hand to the next borrower. The pool's own `discard` is the disposition: for `HikariConnectionPool`, `evictConnection` (the entry leaves the bag, the physical close is the close executor's problem); the interface default closes. A refused physical close remains the driver's residual, as in the §5.2 pool retirement.

#### Discard — a connection that must never return (#194 lane C)

`ConnectionPool.discard(connection)` says "this connection, leased from this pool, must never
return to it". `HikariConnectionPool` — every production pool kind, the in-process H2 pool and
each LAKE generation included — implements it with HikariCP's (7.0.2, unchanged from 6.3.3)
`HikariDataSource.evictConnection`: on a connection its borrower has not closed the eviction is
immediate — the entry leaves the pool, its physical connection is closed on the pool's close
executor, the pool refills towards `minimumIdle`, and the borrower's later `close()` returns
nothing. A pool already shut down, or a connection that is not the pool's, is a no-op; `discard`
never throws. The interface's default closes the connection — a discard only for a pool that
does not pool (one fresh physical connection per lease), so a pooling implementation overrides it.

Discard frees the POOL, not the server: measured against Postgres, the backend that was running
the statement keeps running it after the client side closes (a server notices a vanished client
only when it next writes). Stopping the statement is `Statement.cancel()`'s job — best effort by
the JDBC contract — which is why the one caller cancels first and discards second.

The caller is the parameter engine's selector runner, through `ReadOnlyStatementLease` — a sibling
of the block-shaped lease above for a statement that may have to be ABANDONED from another thread
(the parameter-engine record §2.5, P31): it runs §7D's read-only gate before any lease, sets the
statement timeout to the datasource's `query_timeout_seconds` clamped to the caller's ceiling (the
ceiling itself when the datasource declares none), `maxRows` and `fetchSize` to the caller's row
budget, and hands back a `LeasedStatement` whose `abandon()` is `cancel()` then `discard`. Its two
endings exclude each other: once `close()` has returned the connection, `abandon()` does nothing
— the pool may already have handed it to the next borrower, whose statement a late `cancel()`
would stop. Guarded by `ConnectionPoolDiscardIntegrationTest` and `ReadOnlyStatementLeaseTest`
against the module's Postgres container (a sleeping statement discarded mid-flight; falsified with
`evictConnection` a no-op — the total/active-connections assertion goes red).

### 5.4 Test pool build (save-time validation)

Datasource create and update run a **test pool build** before the row is written — this is how the passthrough model of §5 stays safe without an allowlist, and it is this entity's instance of the universal validate-on-write principle ([Pipeline Contract §2](pipeline-contract.md#2-design-principles)).

Sequence:

1. The dialect adapter builds a `HikariConfig` from the entity fields plus `defaultProperties`.
2. Every `properties.hikari.*` entry is applied to that `HikariConfig`. HikariCP resolves property names reflectively — an unknown name, a wrong value type, or an out-of-range value throws here.
3. Every `properties.jdbc.*` entry is added via `addDataSourceProperty`.
4. `HikariConfig.validate()` runs, then a `HikariDataSource` is constructed with `initializationFailTimeout = -1` so **no connection to the source database is required** to save the entity.
5. The test pool is closed. Nothing from it is retained.

Any failure in steps 2–4 rejects the save with `datasource.validation.properties_invalid`; the error `details` carry the offending key and the underlying message.

**Limits of this check, stated honestly:** it validates *pool* configuration completely and *driver* property **names** only to the extent the driver rejects unknowns at `Properties` parse time. Driver properties that are only interpreted while opening a socket (a bad `sslrootcert` path, an unsupported `sslmode` value) surface at first connection and via `POST /api/v1/datasources/{name}/test` (§8.1) — not at save. Save-time validation guarantees a *constructible* pool, not a *reachable* database; reachability is deliberately not a save precondition (a datasource may legitimately be registered before its network path exists).

### 5.5 Query timeout precedence

Per-node JDBC statement timeouts resolve in one order (156, #2 — the full five-tier precedence,
including the pipeline- and node-authored overrides above this datasource tier and the
operator's per-dialect default below it, is stated once in
[Configuration §3.2](configuration.md#32-executor) and [pipeline-contract §4.11/§5.3](pipeline-contract.md); this datasource's own place in that order is):

1. The datasource's `query_timeout_seconds`, **when set** — it overrides the pipeline's own
   setting and every operator default for every node executing against this datasource, but is
   itself overridden by that node's or its pipeline's own `settings.query_timeout_seconds`.
2. Otherwise the operator's per-dialect default (`node-query-timeout-seconds-by-dialect.<dialect>`),
   else `datapipelines.executor.node-query-timeout-seconds` (default 60), both defined in
   [Configuration §3.2](configuration.md#32-executor).

The executor applies the resolved value with `Statement.setQueryTimeout` per node. Note this is a *per-statement* timeout and is independent of `datapipelines.executor.execution-timeout-seconds`, which bounds the whole execution.

### 5.6 Refused property keys (normative security exception to passthrough)

Passthrough (§2 principle 8) has one bounded exception: a key is **refused** when the pinned driver treats its value as a class name to instantiate, a file path to read or write, connect-time SQL, or a TLS-verification switch. Refusal applies to **both carriers identically**: a key rejected under `properties.jdbc.*` (`datasource.validation.properties_invalid`) must also be rejected when smuggled into `jdbc_url`'s query/property segment (`datasource.validation.jdbc_url_malformed`) — the URL and the property map are validated against the same union of the server-managed set and the dialect's refusal set.

**Credentials are refused in the URL outright**: `user`, `password`, and driver aliases (e.g. MSSQL `userName`) must arrive via the dedicated `username`/`password` fields — `jdbc_url` is stored plaintext and returned to `read`-scope principals (§3.2), so a credential embedded there defeats §7.1 encryption at rest. This covers a credential smuggled as a query/property key **and** a **userinfo authority in any position** — not only a leading `//user:pw@host` but Oracle's native `jdbc:oracle:thin:user/pw@//host` and H2's `jdbc:h2:tcp://user:pw@host` forms, whose scheme prefix precedes the authority. The authority scan must find the `user[:/]…@` segment wherever it appears, not key off a `//` prefix.

**Secret-valued properties are refused in both carriers**, regardless of whether they also load a class or name a file. `properties.jdbc` is stored plaintext in `properties_json` and returned to `read` scope (§3.2) exactly like `jdbc_url`, so any property whose *value* is credential material is a plaintext-secret exposure. Beyond the enumerated per-dialect keys, a **suffix predicate** over the key name refuses `*password`, `*passwd`, `*pwd`, `*secret`, and `*clientkey` (case-insensitive) — layered on top of the tabled sets so a new driver version's secret key is covered by construction. Named instances that the predicate would otherwise miss (e.g. MSSQL `keyVaultProviderClientKey`) are also listed in the dialect set.

The TLS-verification **switches** refused below (`trustServerCertificate`, `verifyServerCertificate`, `allowPublicKeyRetrieval`) are best-effort: the `sslmode` / `useSSL` / `sslMode` family is deliberately left operator-controlled (§5, [Enums §14](enums.md#14-sslmode--datasource-tls-mode)) because operators legitimately select TLS modes. Refusing a hard "trust anything" switch on one dialect while permitting a mode selector on another is intended, not an inconsistency.

The authoritative enumeration is the module's per-dialect refusal sets, pinned by tests against the driver versions in `libs.versions.toml`; **a driver upgrade must re-review its dialect's set**. Each set must at minimum refuse:

| Dialect | Minimum refused keys (case-insensitive) |
|---|---|
| POSTGRES | `socketFactory`, `socketFactoryArg`, `sslfactory`, `sslfactoryarg`, `sslhostnameverifier`, `authenticationPluginClassName`, `sslkey`, `sslpassword`, `loggerFile`, `loggerLevel` |
| MSSQL | `socketFactoryClass`, `socketFactoryConstructorArg`, `trustStore`, `trustStorePassword`, `trustStoreType`, `keyStoreLocation`, `keyStoreSecret`, `keyStoreAuthentication`, `keyStorePrincipalId`, `clientCertificate`, `clientKey`, `clientKeyPassword`, `trustServerCertificate`, `keyVaultProviderClientKey`, `keyVaultProviderClientId` |
| MYSQL | `allowLoadLocalInfile`, `autoDeserialize`, `allowPublicKeyRetrieval`, plus every `*FactoryClass`/plugin-class property of the pinned Connector/J |
| H2 | `INIT` (RUNSCRIPT vector), `AUTO_SERVER` (the embedded engine would open a TCP listener with `-tcpAllowOthers` — a network port is a deployment change, not a connection property) |
| SQLITE | `enable_load_extension`, `limit_attached` |
| DUCKDB | the session-init-SQL-file option family of the pinned driver (connect-time fetch-and-run SQL); the six embedded-hardening keys of the paragraph below, `lock_configuration` included (#816); the extension trust-store path and repository policy, implicit host credential fallback, the file-capable logging sink, extra HTTP headers and the HTTP log redaction control; `http_proxy`, `http_proxy_username` and `http_proxy_password` (#845: a datasource's outbound path is configuration's, never a caller's — `LAKE` shares this set) |
| ORACLE | reviewed set of the pinned ojdbc when built with `-Poracle` (class-loading and file-path properties at minimum) |

**The credential-carrier rule (087), stated once:** a credential travels ONLY in `credential` (§3.4) — never in `jdbc_url`, never in `properties.*`. `credential.secret` is encrypted at rest (§7.1); `jdbc_url` and `properties_json` are stored plaintext and returned to `read`-scope principals (§3.2). There is no third carrier and no exception.

The suffix predicate below covers `…password`, `…passwd`, `…pwd`, `…secret` and `…clientkey`, which is narrow on purpose — a legitimate property cannot end in one of those. Narrowness has a cost the 2026-09-07 contract audit found: it misses every secret whose name ends in a bare `key` or `token`, and both spellings are real in the drivers of the connectors on the roadmap. Verified against the vendors' current documentation, read 2026-09-07: BigQuery's `OAuthPvtKey` is "the service account key … a raw JSON keyfile object or a path", and `OAuthAccessToken`/`OAuthRefreshToken` are the pre-generated-token credentials; Databricks's OAuth token-passthrough flow is `Auth_AccessToken=<token>`. **Those names are ENUMERATED** (`RefusedPropertyKeys.SECRET_VALUED_KEYS`) rather than fixed by widening the suffix list, because `key`/`token` as suffixes would refuse future properties that merely end in those words and destroy the predicate's justification. The rule that follows: **before a dialect ships, every driver property whose value is credential material and whose name escapes the suffixes is added to that set.** The names are cross-dialect, so the guard exists before the dialect does and nobody has to remember.

Under `properties.hikari`, `exceptionOverrideClassName` joins the server-managed refusal set (arbitrary class instantiation). `connectionInitSql` joins it too (DS-SEC-22, 087): HikariCP runs it on every new connection, so it is connect-time SQL — the same §5.6 category as H2's `INIT` and DuckDB's `session_init_sql_file`, and it executes IN THIS PROCESS on the embedded engines. It is additionally server-DERIVED since 087 (§4.2A), so an operator passthrough would also silently replace the adapter's own setup. `readOnly` joins it too (workspaces design §6 layer 2b): the flag is the entity's — the server derives `HikariConfig.isReadOnly` from `is_readonly` — so operator passthrough must not flip it EITHER way on ANY datasource (`datasource.validation.properties_invalid` for `true` on a writable datasource and for `false` on a readonly one alike; silently hardening a writable one would be as much a lie as silently un-hardening a readonly one, and a properties-derived flag is a second source of truth the executor never sees). The refusal sets are part of every dialect adapter's contract — an adapter without a reviewed set is a defect, and the validation path must fail **closed** (an unknown or non-conforming adapter yields no exemption from refusal, never an empty set).

**Embedded in-process dialects harden at the adapter, not just the refusal set (normative).** DuckDB and SQLite run **inside the server JVM**, so author-authored SQL against such a datasource executes in-process — a loaded native extension is arbitrary code in the server, not in a remote database. The refusal set governs `properties.jdbc`/`jdbc_url` keys, but DuckDB **autoloads** known/community extensions with no property involvement at all (`allow_community_extensions` and `autoload_known_extensions` default `true`). Therefore `DuckdbDialectAdapter.defaultProperties` sets, at connect (exact set verified against the pinned driver): `allow_unsigned_extensions=false`, `allow_community_extensions=false`, `autoload_known_extensions=false`, `autoinstall_known_extensions=false`, `enable_external_access=false`, and (#816, §5.8) `lock_configuration=true`. The **load-bearing lock is `enable_external_access=false`**: it is non-overridable by session SQL (a `SET … = true` from author SQL fails — "cannot enable external access while database is running"), and with the filesystem and network off, no `INSTALL`/`LOAD`/`ATTACH`/`read_csv`/`COPY` path is reachable regardless of the autoload toggles. (Verified before #816: `autoload_known_extensions`/`autoinstall_known_extensions` were settable at runtime, but **inert** — every actual load path is closed by the external-access lock; a `LOAD json` succeeds only because that extension is statically linked into the pinned jar, not fetched. Since #816 `lock_configuration=true` freezes them and every other engine setting after connect — measured on the pinned driver: of its 158 settings only the session state `search_path` and `schema` (`USE`) still change.) These six keys are **additionally refused in `properties.jdbc` / `jdbc_url`** (the DUCKDB entry of the §5.6 refusal set) — because `properties.jdbc` is applied *after* `defaultProperties` (§4.2), an operator could otherwise set `enable_external_access=true` and re-open the RCE surface; for an in-process engine that operator foot-gun is refused, not merely defaulted. `SqliteDialectAdapter.defaultProperties` sets, at connect: `enable_load_extension=false` (explicit hardening; already the driver default) and `limit_attached=0`. The **load-bearing lock is `limit_attached=0`**: this sets `SQLITE_LIMIT_ATTACHED` via the xerial driver's `sqlite3_limit()` call, which runs before author SQL and prevents any `ATTACH DATABASE` — a filesystem-access primitive that would let an attacker open and query any file on the server filesystem. Both keys are **additionally refused in `properties.jdbc` / `jdbc_url`** (the SQLITE entry of the §5.6 refusal set) so an operator cannot set `limit_attached=10` and re-open the surface. This is the datasource analogue of Staging §9.5's de-privileging: an in-process engine must not give author SQL — or an operator's `properties.jdbc` — a code-execution or filesystem-access primitive.

The lake adapter disables implicit host credential fallback after it loads the AWS extension, then
forbids custom extension repositories after its extension setup. Both settings apply to the whole
engine, including later connections. A failed setup statement stops the pool from opening. Explicit
credential-chain secrets continue to work.

### 5.7 Readonly datasources (flag semantics and enforcement layers)

A datasource flagged `is_readonly` (metadata-db §4.10, V4; workspaces design 2026-08-16 §6, D6) forbids the **three and only three** write-shaped uses in the pipeline contract: a `DML` node's `source`, a `DDL` node's `source`, and any node's `output.target: "datasource"`. `DQL` reads and everything `tempdb` are untouched — the check is on the use, never on the datasource alone. Enforcement is layered, each layer with its own raise site:

1. **Save-time validation** (primary UX): `pipeline.validation.datasource_readonly` (HTTP 400, [Pipeline Contract §12.5](pipeline-contract.md#125-datasource-validations)) — one code, `details` carrying node id + datasource name + which shape fired. **Reads the LIVE row, past the §6.3 metadata cache** (044 F4): the resolver behind the contract registry (`getVisibleLive` / `getLive`) answers from the same row the executor's live backstop answers from, so a row-level flag flip — either direction — is honored by the next save, not by the next cache expiry. A cached read here would have refused VALID saves in the un-flip direction with a wrong 400 that no other layer covered. Cost: one indexed PK read per referenced datasource per save; the REST GET hot path keeps the §6.3 cache.
2. **Executor backstop** (the D10 flip window): `pipeline.node.datasource_readonly` (HTTP 500, [Pipeline Contract §13.4](pipeline-contract.md#134-node-execution)) — the executor re-checks the live registry entry at node execution time, past the §6.3 metadata cache, so a datasource flipped readonly after a pipeline version was saved fails at the NEXT execution, not at the next cache expiry. Covers all three shapes and a composed PIPELINE node's child nodes (each child node passes the same backstop in its own execution). The read is **flag-only** (`isReadonlyLive` — one indexed `SELECT is_readonly`, no credential ciphertext, no properties parse) per write-shaped node execution, and a DQL node whose `output.target: "datasource"` names a readonly datasource is refused at the CONNECT phase, **before** its source query runs (044 F9) — the write-back shell re-checks at write time and remains authoritative.
3. **Pool-level connections** (defense in depth): the dialect adapter builds every pool for a readonly datasource with Hikari `readOnly = true` — the pool-level flag, proven on the real pool build. Treated as defense in depth, not proof, for two stated reasons: JDBC read-only enforcement strength varies by driver (the Postgres driver enforces read-only transactions; others are advisory), and pool→connection propagation of the flag is not guaranteed either (verified against the pinned HikariCP 6.3.0 + H2 2.3.232: the flag reaches the pool, not the leased connection). `properties.hikari.readOnly` is §5.6-refused in both directions for exactly this reason (§5.6, above). **The read-only PATHS add a per-lease mode, and this pool flag stays advisory (#463):** dashboard sources, published GET endpoints and the children they compose run every `DQL` node's statements inside `ReadOnlyConnectionMode` on the leased connection — whether or not the datasource is flagged — where the dialect's database refuses a write (`DATABASE` on Postgres, MySQL and SQLite, measured; `DECLARATIVE_ONLY` on the rest), and the lease is restored or evicted before it returns to the pool ([DAG Executor §8.2](dag-executor.md#82-error-code-mapping) holds the per-dialect table). It is a property of the execution path, not of this flag, and it changes nothing above. **DuckDB-family exception (089, corrected 2026-09-08):** the DuckDB driver refuses to CHANGE a connection's read-only state, and HikariCP calls `setReadOnly` exactly when the connection's own `isReadOnly()` differs from the pool flag — so for `DUCKDB` and `LAKE` the pool flag MIRRORS the state the connection opens in (`properties.jdbc.access_mode: READ_ONLY` ⇒ `true`, otherwise `false`) instead of following `readonly`; the D6 layer-2a executor backstop is the enforcement that remains. For `LAKE` that opening state is the pool generation's (§5.2, 152): every physical connection is a duplicate of the generation's owner and reports the access mode the owner opened with, so the flag is one value per generation, never per connection. Forcing it either way fails the whole pool build: forced on broke the `:memory:` lake (089 §F), forced off broke every `--demo trade` datasource (093 §2). **Cross-instance eviction (050/R1, M3 closed for registry-mediated writes; #1022 cause-aware projection repair):** every registry save, delete, credential resync, managed resync, lake-table registry mutation and committed projection repair publishes an envelope (`origin`, `name`, optional `cause`) on the Redis channel `dp:datasource-invalidated` after the row commits, beside the synchronous local retirement (or bounded local comparison for projection repair); every instance subscribes (Spring's `RedisMessageListenerContainer`, subscribed before the instance serves traffic). On a valid foreign envelope, only the exact string `cause = "projection_repair"` requests a bounded read-only `REPEATABLE READ` comparison against a live managed generation (suppressing duplicate rotation and advancing that generation's recorded row version on a positive match); all other causes — including missing, invalid or unrecognized values — retire unconditionally so the **next use rebuilds from the row**. Every actual retirement initiated by the subscriber attributes `trigger=peer_invalidation` regardless of the sender's cause, and reconnect reconciliation (`reconcilePools`) applies the same pool-identity and row-version discipline so a stale observation cannot evict a newer verified generation. The publishing instance skips its own origin; a Redis fault at publish degrades to a WARN, never a failed save. Global datasources (`workspace = null`) ride the same channel — instances stay symmetric, deliberately (R1 rejected workspace→instance affinity). **Sizing under replication:** with N instances a datasource has N pools, so `properties.hikari.maximumPoolSize × replicas ≤ the customer database's connection limit` must hold for every datasource. **Known residual window (044 F5, narrowed):** a **row-level** flip written out of band (manual SQL/restore, the D10 channel — not a registry save) still publishes nothing and leaves pre-flip pools serving until the next registry save/delete on that datasource or a restart; the window is bounded in practice: every write-shaped path crosses layer 2's live check first, so a stale **writable** pool cannot ship a write layer 2 refuses — the stale pool only serves reads the flag never forbade. This is the same mechanism the architecture audit tracked as M3, resolved 050 ([ARCH-AUDIT-2026-08](ARCH-AUDIT-2026-08.md#m3--datasource-connection-pools-never-expire-cross-instance--critical-verified)).

**The backstop's null semantics (044, normative).** The live read is three-valued, and all three values are decisions — "I could not read the row" is **never** "there is no restriction":

- live row readonly → refuse (`pipeline.node.datasource_readonly`);
- live row writable → proceed;
- **no live row** (soft-deleted by manual SQL — the D10 channel — or unknown) → refuse (`pipeline.node.datasource_not_found`): a cached entry and a warm pool must not carry a write to a datasource the live registry no longer holds;
- **the read itself failed** (metadata database unavailable) → refuse with `pipeline.execution.aborted`, the message naming the **metadata** database, never the healthy target datasource.

**Metadata-DB dependency (044 F3, stated):** every write-shaped node execution — and, since F4, every save-time validation — performs the live read above, so both depend on metadata-DB availability at that moment. This is the cost of fail-closed: an unreachable metadata DB refuses writes rather than guessing the flag, and the refusal says which database to page.

**Normative deployment guidance (layer 3): the flag is contract, not containment.** A datasource whose data must not change gets a **SELECT-only database user** regardless of the flag — the flag gives agents fast machine-readable feedback and the executor a deterministic refusal, but only the credential gives the guarantee (the datapipelines.co demo's seeded datasources are `global` + `readonly` AND run under SELECT-only users). The read-only paths' per-lease mode (#463, above) does not change this: it covers only those paths, and only the dialects marked `DATABASE`; on every other dialect and every writable path the credential remains the guarantee.

The flag is a first-class writable field since the workspaces surfaces slice. Whoever may edit a datasource may flip `readonly` on it — EXCEPT on an INSTANCE datasource (owned by no workspace; `global: true` on the wire), where only a super admin may, because every mutation of an instance datasource is a super admin's (workspaces design §6 last paragraph, D8; `DatasourceWorkspaceRules`). Every flag write crosses the registry's save boundary, so the pool is drained on update and rebuilds under the new `readOnly` setting at the next lease; there is no column-level UPDATE path, by construction. The §5.2 pool lifecycle is the mechanism — this paragraph is the pointer, not a second statement of it.

### 5.8 The author-SQL guard on DUCKDB and LAKE leases

Every connection a `DUCKDB` or `LAKE` pool hands out passes statement text through
the shared author-SQL guard before the driver sees it. DuckDB staging uses the same guard.

**Temporary part (owner ruling 2026-11-03).** It accommodates a defect in the pinned engine,
reported privately to its maintainers. This part comes out when a fixed engine is pinned,
and nothing else may come to depend on it.

**Standing part (owner ruling 2026-12-11).** It refuses engine-wide activity and resource
features, parser controls, cloud administration and newer catalog maintenance and scan
interfaces. The table-function review test loads the four verified extensions. A new
function must be reviewed and either allowed or refused before an upgrade can pass.

It also refuses statements, by their keywords:

| Statement | Why | Instead |
|---|---|---|
| `ATTACH`, of any kind, an in-memory one included | it opens storage the datasource did not register | a lake's catalogs are its `attach` setting (§4.2A); a pipeline's intermediate tables live in staging |
| `IMPORT DATABASE` | it runs SQL read from a file | write the SQL in the node |
| `CONNECT`, new in DuckDB 2.0 | it opens storage the datasource did not register | a datasource of its own for each database |
| The statements that manage or list external resources, new in DuckDB 2.0 | engine-wide resource features, as above | none |

`DETACH` is not refused. The statement sweep tests ask the pinned engine, for every code point up to U+2FFFF, which spellings of these it runs, and require each to be refused.

- **Where.** At the pool: the lease is a JDBC decorator (`co.datapipelines.typesystem.jdbc`, [Module Structure §5](module-structure.md)) over Hikari's own connection, so every author path — pipeline nodes, `sql_probe`, preview rows, parameter selectors, introspection — is covered with no call site changed. Every JDBC entry point that takes SQL text (each `execute*`/`addBatch`/`prepareStatement` overload) checks first; `prepareCall` is refused; nothing reachable unwraps to the driver. DP's own connection setup (`connectionInitSql`, the lake owner's initializer, the session postlude) runs on the physical connection inside the pool and never meets it. Every other dialect's lease is unchanged.
- **Rule.** Both parts inspect the whole text, case-insensitively, including strings, quoted identifiers and comments. The temporary part also refuses calls to the engine's SQL-text functions. The names live in source. The spelling tests check the pinned engine's accepted call forms.
- **Refusal.** SQLState `42501`, a message naming what was found and never echoing the author's text. An author statement's refusal surfaces as `pipeline.node.query_execution_failed` carrying that message — on a pipeline node, `sql_probe`, preview rows and a parameter selector — never `datasource.table_forbidden`, because the privilege classifier (§5.6's boundaries, 123 §A) excludes the guard's own refusal type: no table was read and no credential is at fault.
- **False positives (stated).** The guard reads raw text, so it also refuses an ordinary statement whose string literal, comment or identifier — a lake table's name or location included — contains one of the refused names, or that writes one of the SQL-text function names directly before `(` or a comment. The statements add their keywords: the bare word `attach`, anywhere, in any case (a string, a comment, a column named `attach` or `reattach`); the words `import database` together; and the bare word `connect` unless a quote stands directly before it (`'connect'` and `"connect"` pass). A longer word passes: `attachment`, `attached`, `attach_id`, `import_date`, `disconnect`, `connect_rate`. The author rewrites the statement; there is no escape hatch. A statement DP generates meets the same rule, so a writeback into, or the introspection of, a table so named fails under that operation's own code.
- **What the statement rules do not claim.** They close author text. The add-ons a lake loads stay loaded, and its storage secret stays visible to them; taking the cloud add-on out of the engine that runs author SQL is tracked separately.
- **Configuration lock.** A `DUCKDB` instance freezes engine settings at open and still accepts session state such as `SET search_path` and `USE`. Managed lake generations lock their settings after initialization. External lake engines stay unlocked so a joining pool can apply its limits. Every lake engine forbids custom extension repositories at open, and the engine keeps that restriction for its lifetime. Where the adapter loads AWS it turns off implicit host credential fallback. The adapter can still use host identity through its configured secret. An external lake can already create a secret through author SQL under its existing engine policy.
- **Cost.** With every rule in place (measured 2026-12-11), the mean on the 10 kB SQL fixtures was 143 µs without the SQL-text function word and 392 µs with that word in each of 1,000 column names.
- **Residuals.** `ResultSet.getStatement()` returns the driver's statement, and `DatabaseMetaData` runs the driver's own SQL — both reachable from DP code only, never from author text.

### 5.9 DuckDB 2.0 and saved author SQL

The bundled engine is DuckDB 2.0. Two expressions an author may have saved before the upgrade read differently on it. Measured 2026-12-10 on both drivers (`duckdb_jdbc` 1.5.6.0 and 2.0.1.0), each with its own defaults; `names` holds the rows `cat` and `bobcat`:

| Saved SQL | 1.5 | 2.0 | Write instead (the same result on both) |
|---|---|---|---|
| `SELECT name FROM names WHERE name ~ 'cat'` | `cat` (the whole value must match) | `cat`, `bobcat` (a match anywhere) | `WHERE regexp_full_match(name, 'cat')` → `cat` |
| `SELECT name FROM names WHERE name !~ 'cat'` | `bobcat` | no row | `WHERE NOT regexp_full_match(name, 'cat')` → `bobcat` |
| `SELECT list_apply([2,4], x -> x + 1)` | `[3, 5]` | refused: `Binder Error: Deprecated lambda arrow (->) detected` | `list_apply([2,4], lambda x : x + 1)` → `[3, 5]` |

The first two are the ones to look for: they still run, and return other rows. The third fails the node, so a run shows it.

DP does not rewrite saved SQL and sets no legacy parser option: what an author wrote is what the engine reads. Before an upgrade, find the pipelines and templates that use these forms and compare their results on both versions ([Deployment §3.1.1](deployment.md#311-upgrading-a-deployment-across-duckdb-20)). This applies to SQL that runs on DuckDB: a `DUCKDB` or `LAKE` datasource, and a DuckDB tempdb.

**2026-12-11: two statements stop working (compatibility).** A node on a `DUCKDB` or `LAKE` datasource, or on DuckDB staging, can no longer run `ATTACH` (an in-memory one included) or `IMPORT DATABASE`: the author-SQL guard refuses both (§5.8), and the node fails with `pipeline.node.query_execution_failed`. Text that only holds the bare word `attach` is refused too. Both ran on a 1.5 release. Before upgrading, search saved SQL for both words.

### 5.10 The metadata database is never a datasource

A SQL datasource may never reach the application's own database, and may never sign in as one of its logins (#1236). The metadata database holds every user, key hash, sealed credential and session; a pipeline that could read it would be a way around every permission in the product.

**What is refused.** Two independent rules, on `POSTGRES` datasources (the metadata database speaks nothing else):

| Reason | The datasource |
|---|---|
| `target` | reaches the host, port **and** database of `spring.datasource.url`, whoever it signs in as; or names a place nobody can check (a `service` definition, a URL the driver cannot read, a value holding a control character) |
| `login` | signs in as `spring.datasource.username` or `spring.flyway.user`, whatever database it names |

A **different database on the same server, under its own login, is an ordinary datasource** and is admitted.

**What is compared** is where the connection would really go, not the URL's text. The driver's own reading of the URL, its properties and the pool's login is asked for, so a property or URL argument that redirects the host, port, database or user redirects the answer too; a URL with no host is this machine; a URL with no database means the one named after the login; every host of a multi-host list counts. Host names are compared after folding case, a trailing dot, an IP address's spellings and the loopback ones. No name is resolved, so a second DNS name or address for the same server has to be listed in `datapipelines.datasources.metadata-host-aliases` ([Configuration §3.26](configuration.md#326-datasource-pools)). The database's own privileges ([Metadata DB §7.9](metadata-db.md#79-the-privilege-split-v70-1236)) hold either way.

**When.** At save (§9, before the §5.4 test pool build) and again before every physical connection: a pool build (§5.2), a connection test (§8.1), and the bootstrap credential check (§8A.3 rule 3). The second check matters because a row can be older than the rule, or written straight into the table.

**What the caller sees.** `datasource.validation.metadata_target_forbidden`, and no connection is opened. At save it is a validation error on `jdbc_url` (`target`) or `username` (`login`). At a test it is HTTP 400 rather than a failed `TestResult`: the answer is not "could not connect". A pipeline run carries the same code in its error, never `pipeline.execution.datasource_unreachable`.

**Upgrading with such a datasource.** Startup reads the saved registrations once, connects to none of them, and logs one WARN for each it will refuse, `event=datasource.metadata_target_conflict` with the datasource's name and the reason and nothing else. The application starts, every other datasource works, and the refused one stays unusable until an administrator points it at another database or deletes it. A **new** bootstrap entry (§8A) that breaks the rule refuses startup, like any other invalid entry.

---

## 6. Datasource Registry

### 6.1 Interface

```kotlin
interface DatasourceRegistry {
    fun list(dialect: Dialect? = null): List<Datasource>   // optional filter backs GET /datasources?dialect= (§11)
    fun get(name: String): Datasource?       // null if not registered or soft-deleted
    fun getLive(name: String): Datasource?               // full live row, past the §6.3 cache (044 F4/F6 — abstract)
    fun getVisibleLive(name: String, workspaceId: UUID): Datasource?   // save-time validation's live read (§5.7 layer 1, 044 F4)
    fun isReadonlyLive(name: String): Boolean?           // the executor backstop's flag-only read (§5.7 layer 2, 044 F2/F7 — abstract)
    fun exists(name: String): Boolean
    fun save(datasource: Datasource, actor: UUID): Datasource   // create or update; validates first (§5.4, §9). actor: created_by (Metadata DB §4.10) + the §7.4 audit actor
    fun delete(name: String): DeleteResult         // soft delete; fails if in use
    fun poolFor(datasource: Datasource): ConnectionPool   // lazy, thread-safe (§5.2)
    fun testConnection(name: String): TestResult?  // null = no such datasource (caller maps to 404); records the outcome on the row (§8.1B). Throws MetadataTargetForbiddenException, with nothing opened or recorded, for a §5.10 refusal
    fun validate(datasource: Datasource): ValidationResult
    fun resyncBootstrapCredential(name: String, fileCredential: String): CredentialResync  // §8A.3 rule 3; defaults to NOT_APPLICABLE
    fun metadataTargetConflicts(): List<MetadataTargetConflict>  // §5.10's start-up inventory: saved rows that will be refused; opens none of them
}
```

(v1.4: `save` gained the required `actor` parameter — `created_by` is `NOT NULL` and §7.4 audit events record an actor, so the v1.1 signature was unimplementable; `list` gained the optional dialect filter §11 already promises; `testConnection` returns `null` for an unknown name instead of a synthetic failed `TestResult` whose `errorClass` was not an FQCN. 044: the live reads are first-class — `getLive` and `isReadonlyLive` are **abstract** (020 F6: a cached default was the exact hole the live read exists to close), `getVisibleLive` defaults to `getVisible` for in-memory fakes; visibility-scoped `listVisible`/`getVisible` (workspaces design §5.3) are elided from this sketch, not from the interface.)

Return types:

```kotlin
/** Outcome of a soft delete. Never throws for the in-use case — the caller needs the list. */
data class DeleteResult(
    val deleted: Boolean,
    val name: String,
    val errorCode: String? = null,          // 'datasource.in_use' when deleted = false
    val references: List<DatasourceReference> = emptyList(),  // the ANY-VERSION scan (§6.2): one entry per referencing NODE
    val parameterSetReferences: List<ParameterSetDatasourceReference> = emptyList()  // #873: one per selector occurrence
) {
    // The lock's evidence, every workspace's; a surface names it only through the caller's scope (§6.2).
    fun usagesVisibleTo(visibility: ReferenceVisibility): DatasourceUsages
}

/** One node of one stored pipeline version referencing a datasource — the delete guard's evidence (§6.2). */
data class DatasourceReference(
    val pipelineName: String,
    val pipelineVersion: Int,               // WHICH stored version carries it — the field the old guard did not have
    val versionStatus: String,              // DRAFT | RELEASED | DISCARDED
    val nodeId: String,
    val workspaceId: UUID                   // where it was found — what a refusal is scoped by; never on a wire
)

/** #873: one selector of one stored parameter-set version naming a datasource (`parameters[i].source.datasource`). */
data class ParameterSetDatasourceReference(
    val parameterSetName: String,
    val parameterSetVersion: Int,
    val versionStatus: String,              // DRAFT | RELEASED | DISCARDED
    val path: String,                       // parameters[i].source.datasource
    val workspaceId: UUID
)

/** Which branch of §8A.3 rule 3 ran for one bootstrap entry. */
enum class CredentialResync {
    NO_LIVE_ROW, CREDENTIAL_MATCHES, STORED_WORKS, RESYNCED, BOTH_FAILED, STORED_UNREADABLE, MANAGED_ROW,
    METADATA_TARGET_FORBIDDEN, NOT_APPLICABLE
}

/** The stored outcome of the last connection test (§8.1B) — the persisted twin of TestResult. */
data class DatasourceTestOutcome(
    val testedAt: Instant,
    val ok: Boolean,
    val message: String? = null             // driver message on failure, server version on success; scrubbed at the probe
)

/** Outcome of a live connectivity probe (§8.1). Failure is data, not an exception. */
data class TestResult(
    val connected: Boolean,
    val testedAt: Instant,
    val latencyMs: Long? = null,            // present when connected
    val serverVersion: String? = null,      // DatabaseMetaData.getDatabaseProductVersion(), when connected
    val error: String? = null,              // message, when not connected
    val errorClass: String? = null          // exception FQCN, when not connected
)

/** Outcome of save-time validation (§5.4, §9). Also returned by DialectAdapter.validateJdbcUrl. */
data class ValidationResult(
    val valid: Boolean,
    val errors: List<ValidationError> = emptyList()
) {
    data class ValidationError(
        val code: String,                   // a §9 code, e.g. 'datasource.validation.properties_invalid'
        val field: String?,                 // JSON pointer-ish path, e.g. 'properties.hikari.maximumPoolSize'
        val message: String                 // human-readable; safe to surface (never contains credentials)
    )
    companion object { fun ok() = ValidationResult(true) }
}
```

`ValidationResult.errors` is **complete, not first-failure** — a save returns every rule that failed so the UI can render one form pass. `TestResult.error` and `ValidationResult.ValidationError.message` are redaction-scrubbed: neither ever carries `password` or the credential portion of a JDBC URL (redaction rules: [Observability spec](observability.md)).

### 6.2 In-use check on delete

`DELETE /api/v1/datasources/{name}` fails with `datasource.in_use` if any non-deleted pipeline
or parameter set, in **any** workspace, references this name **in any version it has ever stored** — DRAFT,
RELEASED and DISCARDED alike (a parameter set through a selector's `parameters[i].source.datasource`, #873). Pipeline versions are immutable and executable by explicit version
([Versioning §7.1](versioning.md#71-authoring-reads-return-the-working-version-039)), so a reference living only in a released
v1 that a later v2 dropped is a live reference: deleting the datasource out from under it fails
that version's next execution at connect.

This is the **any-version** scan, and it is deliberately not the one the pipelines listing uses.
A dashboard's `end_user_lookup.datasource` also protects this name. Every stored version counts while the dashboard has a live draft or release, including a discarded lookup beside a live lookup-free version.

The two questions are different and 040 already split them for templates:

| Question | Scan | Reads |
|---|---|---|
| "Which pipelines am I looking at?" (the listing's datasource filter) | working version | each pipeline's current version |
| "Would deleting this break anything?" (this guard) | **any version ever** | stored versions of eligible pipelines, parameter sets and dashboards |

Conflating them is how the guard under-reports. It did: the delete guard read `current_version`
only until 2026-09-03, so a released pipeline whose older version pinned the datasource was
invisible and the delete succeeded.

The error response carries the distinct pipeline names AND one entry per referencing node with
the pipeline version and that version's status — the shape `template.in_use` uses — because the
version is what tells the operator which body to go and change. Since #873 every `references` entry
carries `kind` (`pipeline` or `parameter_set`); a parameter-set entry is `{kind, parameter_set,
parameter_set_version, version_status, path}`, and `referencing_parameter_sets` lists the distinct sets. Visible dashboard lookup references add `referencing_dashboards` and rows with `kind: dashboard`, `dashboard`, `dashboard_version`, `version_status` and `path: end_user_lookup.datasource`.

**The details are scoped to the caller's workspaces (#873).** The lock counts every workspace's
references, so a datasource granted to another workspace stays protected while that workspace uses it.
The refusal NAMES only what the caller may read: a super admin sees every reference; anyone else sees only
the references in the workspace they act in. A reference outside that scope contributes no name, version,
link, count or workspace — a datasource in use only elsewhere is refused with empty lists and the message
"Datasource '…' is in use and cannot be deleted.", the same body however many references lie outside. The
scope comes from the authenticated caller, never from the request.

**A datasource is a prerequisite node, never released (#873).** In the dependency graph a datasource is a
leaf that pipelines, parameter sets and dashboard lookups point at. It has no version and no release status, so a release plan
lists it in `prerequisites` (never as a node to tick), consent over it is that the named datasource exists
when the release applies, recreating it under the same name does not invalidate a plan, and planning never
connects to it. This name lock is what keeps consent by name safe: the name cannot disappear while a stored
body names it. The release rules are [Versioning §5.3](versioning.md#53-release-lock) (a)–(f).

**The screen asks the same question, first (094).** The datasources list's **Delete** action opens
a dialog that runs THIS scan before it offers anything, and renders its rows as
`pipeline › node (v3 released)`, and a parameter-set selector as `set › parameters[i].source.datasource
(v2 discarded)` with its own link. The rows are scoped exactly as the `409` details are; a datasource in use
only outside the caller's scope takes the in-use branch with no rows. On the in-use branch there is no confirm button at all, so the
refusal cannot be clicked past; only an unused datasource gets a confirm, and that confirm names
it. The dialog and the `409` cannot disagree because they are the same scan — but the POST
**re-runs** the guard anyway: a pipeline can start referencing the datasource between the dialog
opening and the button being pressed, and the screen is never the authority. The D8
instance-datasource rule applies exactly as it does for update (anyone below super admin deleting
an instance datasource is told so before the scan even runs).

Deleting a datasource **retires** its pool on every instance rather than closing it (§5.2), so a
query already running against it finishes on the connection it holds. That is what the dialog's
"queries already running finish first" sentence promises, and what the two-instance harness
measures.

### 6.3 Cache

- Datasource metadata cached in memory (low churn).
- Cache invalidated on create/update/delete — **local instance only**.
- Entries carry a **short TTL** (default 60s, matching the auth liveness cache) so a change made on one instance becomes visible on every other instance within the TTL. The local invalidation is an immediacy optimization for the instance that made the change; the TTL is what bounds cross-instance staleness in the multi-instance deployment model (auth §8) — without it, an operator repointing a datasource would be invisible to sibling instances until restart.
- **Negative lookups are never cached** (a miss re-reads), so the cache cannot be grown by `GET`s for non-existent names and is bounded by the number of real datasources.
- Connection pools cached separately (lazy init, see §5.2); the pool-build path bypasses this cache (it must reload the encrypted credential).

---

## 7. Credential Storage

### 7.1 Encryption at rest

Passwords are **never** stored in plaintext. Encryption approach:

- **AES-256-GCM**. Stored value = `version ‖ nonce ‖ ciphertext ‖ auth tag`; a fresh random 96-bit nonce per encryption.
- **The first byte is the KEY VERSION** the value was sealed under (`1..255`; `0` is reserved as "not a version", so a zeroed page cannot forge one). It selects which data key decrypts the row. It is not itself authenticated and does not need to be: it picks a key, and a wrong key fails the GCM tag — so flipping it is a tamper signal either way. A blob whose version this deployment holds no key for is **refused** with the same decryption error, which is the "wrong deployment / retired key" signal.
- **The datasource `name` is bound as GCM associated data (AAD)** on both encrypt and decrypt. A stored ciphertext therefore decrypts only under the name it was sealed with: a row copied or renamed at the database level fails the tag rather than silently decrypting, closing the lift-a-ciphertext-to-another-row attack (`name` is immutable, §11.1, so this never obstructs legitimate use). Any code path that decrypts — pool build, connection test, and the §7.3 rotation pass — MUST pass the row's name as AAD.
- Data keys come from a **key provider** (§7.1.1), selected by `datapipelines.db.key-provider` ([Configuration §3.20](configuration.md#320-credential-key-provider)) and defaulting to `env`.
- Keys are **required and fail-fast**: a missing key, invalid base64, a key that is not exactly 32 bytes, or a provider whose backing service is unreachable **stops startup**. There is no fallback chain — no implicit KMS lookup, no generated key file.

**Why no fallback.** A silently generated key file is how credentials become undecryptable on the next redeploy (new container, new file, every stored password now garbage) — the failure appears long after the deploy that caused it, and no backup of the metadata DB can repair it. Refusing to start is the cheap failure.

#### 7.1.1 The key provider seam

The seam is the **key**, not the ciphertext. One `CredentialEncryptor` implements the crypto above; where its keys come from is an interface:

```kotlin
package co.datapipelines.datasources.crypto

/** A 32-byte AES key and the version the ciphertext will carry. */
class DataKey(val version: Int, val bytes: ByteArray)   // version 1..255

interface KeyProvider {
    val name: String                     // the config value that selects it: "env", "aws-kms", …
    fun current(): DataKey
    fun byVersion(version: Int): DataKey?
}
```

`current()` supplies the key for every new encryption; `byVersion()` the key for a row written under an earlier one. An unknown version returns `null`, which the encryptor turns into the decryption error. Three invariants every implementation owes, pinned by one shared suite (`KeyProviderContractTest`):

1. `current()` is **stable for the life of the process** — the encryptor caches it at construction.
2. `byVersion(v)` keeps answering for any `v` that `current()` ever returned on this deployment, for as long as a stored row carries it.
3. Both fail at **boot**, not at first decrypt, when the backing service is unreachable — a misconfigured pod must never start and serve.

A provider never sees a password, and never logs key material.

**The shipped provider is `env`:** `datapipelines.db.encryption-key` is version 1 forever; optional `datapipelines.db.encryption-keys` adds `version → base64` entries for a rotation; `datapipelines.db.encryption-key-current` selects which one new writes use (default: the highest configured). All of it is [Configuration §3.20](configuration.md#320-credential-key-provider).

**Implementing another one** — AWS KMS, GCP KMS, Azure Key Vault, Vault transit — is a written procedure, not a design exercise: see [Key providers](key-providers.md). It is an implementation of the contract above plus a config block, a validator branch and a subclass of the shared contract suite. Nothing in the crypto changes.

### 7.2 Schema

**DDL authority: [Metadata DB §4.10](metadata-db.md#410-datasources).** No DDL block lives in this spec — `metadata-db.md` is the only doc that writes DDL, so there is exactly one table definition to keep true.

The semantics this spec depends on, which the DDL must satisfy:

- `name` is the **primary key** (`TEXT`), constrained to 63 characters and to the identifier regex of §9 via `CHECK` — pipelines reference datasources by this value, so it is also the immutability anchor (§11.1).
- `description` is **optional** (nullable / no `NOT NULL` requirement) — matching §3.3.
- `credential_encrypted` (V13; `password_encrypted` before it) is `BYTEA` — AES-256-GCM output per §7.1 (`version ‖ nonce ‖ ciphertext ‖ tag`), never plaintext, never returned by any endpoint. Rows written before the version byte existed were prefixed with `0x01` by a one-off migration; the application accepts ONLY versioned blobs and never guesses the old layout. **NULLABLE since V13**, and null exactly when `credential_kind = 'none'` — the blob itself is kind-agnostic (§3.4), so a token, a PEM and a service-account document are sealed exactly as a password is.
- `credential_kind` is `TEXT NOT NULL DEFAULT 'password'` with a `CHECK` over the [Enums §5A](enums.md#5a-credentialkind--what-a-datasources-stored-credential-is) set (V13, §3.4); `username` is nullable, and two further CHECKs pin the §3.4 field rules at the column.
- `properties_json` is `JSONB` and holds the §5 object verbatim (`{"hikari": {...}, "jdbc": {...}}`), defaulting to `{}`.
- `dialect` is `TEXT` with a `CHECK` constraint enumerating the [Type System §5](type-system.md#5-source-to-canonical-mapping-tables) dialect values — a database-level guard duplicating the §9 application check on purpose.
- `created_at` / `updated_at` are `TIMESTAMPTZ` (UTC); `updated_at` is set by the application in every UPDATE.
- `created_by` is a `UUID` **foreign key to `users(id)`**.
- `is_deleted` supports soft delete (§6.2); lookups filter it.

### 7.3 Key rotation

The version byte (§7.1) makes rotation **lazy-safe**: there is no big-bang re-encrypt and no window in which two keys must be applied by hand.

**The flow an operator runs:**

1. Generate a key: `openssl rand -base64 32`.
2. Add it as the next version ([Configuration §3.20](configuration.md#320-credential-key-provider)):

   ```yaml
   datapipelines:
     db:
       encryption-key: ${DATAPIPELINES_DB_ENCRYPTION_KEY}          # version 1, unchanged
       encryption-keys:
         2: ${DATAPIPELINES_DB_ENCRYPTION_KEY_V2}
       encryption-key-current: 2
   ```

   - **Single replica:** add version 2, set `encryption-key-current: 2`, and restart.
   - **Multiple replicas (rolling restart):** first add version 2 to every replica while keeping `encryption-key-current: 1` explicitly pinned (omitting `encryption-key-current` defaults to the highest configured version), and finish rolling every replica so every replica can open version 2 before any replica seals with it — an un-restarted replica rejects a version-2 row with `CredentialDecryptionException`. Only after every replica holds version 2, change `encryption-key-current` to `2` and roll every replica again so every replica seals new writes with version 2.
3. Once every replica runs with version 2 as its current key, every new encryption carries version 2 while existing rows keep decrypting under the version they carry, because version 1 is still configured.
4. Datasource rows migrate to the current key **as their passwords are next saved** — no pass over the table, no downtime.
5. **Removing a key.** Under the `env` provider — the one this build ships — **version 1 is never removed**: `datapipelines.db.encryption-key` is version 1, it is read at every start, and the application refuses to start without it ([Configuration §3.20](configuration.md#320-credential-key-provider)). After a rotation away from version 1 the setting stays configured; once the checklist below is clear for version 1, nothing is sealed under it any more. What an operator can remove is an **additional** version (2 to 255), by deleting its entry from `encryption-keys`. **Retirement checklist — remove an additional version only after EVERY replica runs with a newer version as its current key AND every store on the shared key is clear of the version being removed:**

   - **Datasource credentials (`public.datasources.credential_encrypted`):**

     ```sql
     SELECT get_byte(credential_encrypted, 0) AS key_version, count(*)
     FROM public.datasources
     WHERE credential_encrypted IS NOT NULL
     GROUP BY 1 ORDER BY 1;
     ```

   - **Legacy unread sealed API-key copies (`public.api_keys.secret_sealed`)** — one-time copies left from migrated login-minted keys (newly minted keys never store one):

     ```sql
     SELECT get_byte(secret_sealed, 0) AS key_version, count(*)
     FROM public.api_keys
     WHERE secret_sealed IS NOT NULL
     GROUP BY 1 ORDER BY 1;
     ```

   - **Management MFA active seeds (`public.member_authenticators.secret_sealed`) and setups in progress (`public.member_mfa_challenges.pending_secret_sealed`):** run `dp-admin mfa-rewrap --batch-size 100` on any replica, repeating until one run exits `0` with `remaining=0 pending=0` ([Deployment §5.1](deployment.md#51-what-the-app-requires-to-start)). Each run first closes the setups on an older key that expired more than a minute ago, waiting for one that is completing at that moment; then it rewraps active seeds; then it counts, in one snapshot, every active seed and every setup still open on an older key. A setup still open stays in `pending` until it completes (the next run rewraps its seed) or expires and is closed by a later run; never edit rows by hand to clear a count.

   - **Issuer signing keys (`public.oauth_signing_keys`, and `business_auth.oauth_signing_keys` when Business is installed, #1239):** at most one sealed private key per side. A reported row is cleared by rotating that key ([Metadata DB §8.9](metadata-db.md#89-issuer-signing-keys-1239)); the replacement is sealed with the current version.

     ```sql
     SELECT encryption_key_version, count(*)
     FROM public.oauth_signing_keys
     WHERE private_key_sealed IS NOT NULL
     GROUP BY 1 ORDER BY 1;
     ```

   While any of these SQL queries reports any row on the version being removed, or `dp-admin mfa-rewrap` reports `remaining` or `pending` above `0`, removing that version's key makes those rows undecryptable (and can lock out a member whose setup finishes on the old key). Only when every SQL query reports no row on that version AND a `dp-admin mfa-rewrap` run taken after every replica uses the newer version as current prints `remaining=0 pending=0` may that version's entry be deleted from `encryption-keys` and the deployment restarted.

   **Worked removal — version 2 retired in favour of version 3.** Add version 3 as step 2 adds version 2 (on multiple replicas, pinned to `encryption-key-current: 2` until every replica holds version 3), set `encryption-key-current: 3` and roll every replica, then run the checklist above for version 2 until it is clear. The final configuration keeps version 1 and drops only version 2:

   ```yaml
   datapipelines:
     db:
       encryption-key: ${DATAPIPELINES_DB_ENCRYPTION_KEY}          # version 1: required at every start, never removed
       encryption-keys:
         3: ${DATAPIPELINES_DB_ENCRYPTION_KEY_V3}                  # version 2's entry deleted
       encryption-key-current: 3
   ```

**Deliberately NOT shipped:** a rotation *endpoint* or CLI that decrypts and re-encrypts every row. It is not needed for correctness under versioned blobs, and it is a bulk-decrypt surface — every stored password in memory in one pass, behind a trigger an operator can be talked into pulling. The audit event `datasource.key_rotation` ([Enums §15](enums.md#15-authauditevent--auth-audit-log-events)) stays registered and is emitted by nothing. An operator who needs every row moved NOW — a suspected key compromise — re-enters the affected credentials, which also rotates the *database* passwords, which is what a key compromise actually calls for.

A re-encrypt, whenever one happens, must carry the row's `name` through both halves as AAD (§7.1): a decrypt/re-encrypt that drops it fails every GCM tag.

### 7.4 Decryption points and audit log

**Decryption happens once per pool build — not once per connection lease.** HikariCP necessarily holds the credential for the pool's lifetime (it opens new physical connections on its own schedule, without the caller present), so a per-lease decrypt would be theatre: the plaintext is already resident in the pool. The credential is decrypted exactly at:

1. **Pool build / rebuild** — lazy first lease (§5.2), or a rebuild after datasource update or key rotation.
2. **Connection test** (§8.1) when it constructs a throwaway pool for a datasource with no live pool.
3. **Key rotation** (§7.3), which decrypts every row in one pass.

An audit event is written at each of those points — **never per lease**. The module emits them through an injected audit sink (a `fun interface` sibling of `DatasourceReferences`, with a no-op default so the module stays dependent on `typesystem` alone); the application wires the sink onto the shared `audit_log` writer at assembly (v1.4). The earlier "audit every lease" model produced unbounded event volume (one row per query, per node, per execution) that recorded nothing the execution record did not already contain, and it implied a decrypt that does not happen.

**`pool_build` vs `pool_rebuild` timing.** A datasource update evicts the live pool immediately (synchronously, with the operator's identity in hand) but decrypts nothing then — the lazy rebuild on the next lease is what decrypts, and it emits its own `pool_build` (actor = system, executor-initiated). So an update to a datasource with a live pool produces `pool_rebuild` (operator actor, marks the eviction) followed later by `pool_build` (system actor, marks the actual decryption). `pool_rebuild` exists to capture the operator who triggered the change — an identity that is gone by the time the lazy build runs — not to mark a decryption of its own. `actor` is the system principal for executor-initiated pool builds and the operator's user id for operator-initiated actions (update, connection test); `cause` (execution id + node id) is populated only for a `pool_build` triggered from an execution, where the executor supplies the context.

Each event records:
- Timestamp (`TIMESTAMPTZ`, UTC)
- Datasource name
- Event name: `datasource.pool_build` | `datasource.pool_rebuild` | `datasource.connection_test` | `datasource.key_rotation` (registered in [Enums §15](enums.md#15-authauditevent--auth-audit-log-events) alongside the auth audit events)
- Actor (user id for operator-initiated actions, or the system principal for executor-initiated pool builds)
- Cause, when the trigger is `pool_build` from an execution: the execution id and node id that took the first lease

Stored in the audit log table ([Metadata DB §4.3](metadata-db.md#43-audit_log)); retained per `datapipelines.audit.retention-days` ([Configuration §3.12](configuration.md#312-audit)).

Per-node datasource *usage* remains observable without any credential-audit event: it is already recorded on the execution and its per-node stats.

---

## 7A. Schema Introspection

Shipped in v1.1 (was datasources §14 future work). Read-only live schema metadata over a registered datasource's JDBC `DatabaseMetaData`, so agents can enumerate real schemas, tables and columns instead of hallucinating them when authoring SQL templates.

Three read operations, all served by the module's `SchemaIntrospector` through the existing `DatasourceRegistry` pool (`poolFor`, §5.2 — introspection opens a live connection, exactly like a connection test). They form the **only introspection flow**: schemas → tables → columns — list the schemas, list one schema's tables, then read columns for only the tables the SQL needs. Nothing bundles columns into a table listing; table listings stay lightweight so more tables fit in one response.

| Operation | Returns | Notes |
|---|---|---|
| Schemas | `{"schemas": ["label", ...], "entries": [{namespace: [...], label}], "truncated": bool}` | The flow's entry point: the driver-reported namespaces, engine system schemas excluded. `entries` (087) is the shape to read — `namespace` is the ordered path a caller passes back as a filter, `label` its last segment; `schemas` repeats the labels for pre-087 clients and is kept for one release. Two entries can share a label and differ only by their outer segment, which is exactly what the array form exists for. On MySQL the databases arrive as JDBC catalogs (Connector/J defaults), so the listing reads `getCatalogs()`/TABLE_CAT — the `innermostArrivesInCatalog` routing the other operations use; `getSchemas()` there reports a single blank schema. For every other dialect it reads `getSchemas()`, whose TABLE_CATALOG column is what makes two same-named schemas in different catalogs two DIFFERENT entries. **An empty list is a valid result**, not an error: a schemaless dialect (SQLite, single-db DuckDB) has no schemas to list. `getSchemas()` carries no remarks, so none are returned. Capped at **2000 schemas** (`truncated: true` when the cap dropped any) — the listing walks `getCatalogs()`/`getSchemas()` under the pooled lease, and on MySQL catalog routing that is every database the server grants, so the walk and the payload are bounded like the tables listing. |
| Tables | `{"tables": [{namespace: [...], schema, name, type, remarks?}], "truncated": bool}` | Tables and views; `namespace` (087) is the containing path outermost-first and `schema` is its last segment, kept for one release so a pre-087 client reads what it always read; `type` is the driver's raw JDBC table type (`TABLE`, `VIEW`, `BASE TABLE`, ...); `remarks` is the engine-stored comment (JDBC REMARKS), omitted when the driver/database has none. Optional namespace filter (see below); without one the listing **spans namespaces** — pass each table's reported `namespace` to the columns operation. A listing cannot merge (every row carries its own schema), so there is deliberately **no unknown-current-schema guard here** — the guard, and its cannot-merge rationale, belong to the columns operation alone. Capped at **2000 tables**; `truncated: true` when the cap dropped some. Nothing bundles columns into this listing — it stays lightweight so more tables fit in one response; columns are read per table. |
| Columns (one table) | `[{name, type, precision?, scale?, nullable?, source_type, warnings, remarks?}]` | `type` is the canonical Type System type, mapped through the dialect's ingress type mapper ([Type System §5](type-system.md#5-source-to-canonical-mapping-tables)); `source_type` is the driver's own type name; `warnings` carries the mapper's warning messages (§8.2/§10.5), empty when the mapping was clean; `remarks` is the engine-stored column comment (JDBC REMARKS), omitted when there is none. Pass the table name exactly as the tables operation returned it — JDBC metadata name matching is case-sensitive. System-schema rows are excluded. Without a namespace filter the read defaults to the connection's **current namespace** — its current catalog AND schema, routed per dialect like an explicit filter — so same-named tables in different schemas, or in different catalogs, cannot merge their columns; a datasource that reports **no current schema** (or the JDBC blank sentinel, which means "objects without a catalog/schema", not a schema named `""`) cannot honor that default, and the unfiltered read it would fall back to is exactly the merge the contract forbids — such a read **fails** with the catalogued `pipeline.execution.parameter_required` (the caller lists schemas and passes one explicitly; the schemas operation keeps its unfiltered-minus-system listing, which is how the caller recovers). The flat dialects (SQLite: no namespace dimension at all, so same-named tables cannot exist in different schemas) are the deliberate exception and keep the unqualified read. |

The table-type vocabulary and the system-schema exclusion are **per-dialect properties on the `DialectAdapter`** (next to the type mapper): every dialect that has an `information_schema` excludes it (case-insensitive); Postgres additionally lists `PARTITIONED TABLE`, `MATERIALIZED VIEW` and `FOREIGN TABLE`, and excludes `pg_catalog` as well. System catalogs that report under the dedicated JDBC types (`SYSTEM TABLE`, `SYSTEM VIEW`) are kept out by the type vocabulary itself — but that mechanism has holes: some engines report their system schemas under the plain types (MySQL's Connector/J reports `sys`, `performance_schema` and `mysql` as ordinary TABLE/VIEW rows), which is why the per-dialect schema lists carry more: MySQL excludes `mysql`, `performance_schema`, `sys`; Oracle excludes `SYS`, `SYSTEM`, `OUTLN`, `XDB`, `CTXSYS`, `MDSYS`, `ORDSYS`, `DBSNMP`, `WMSYS`, `AUDSYS`, `OLAPSYS`, `XS$NULL` and `APEX_*` (a prefix entry — Oracle versions its APEX schemas, e.g. `APEX_240100`); SQL Server excludes `sys` alongside `INFORMATION_SCHEMA`, plus the built-in fixed-role/special schemas every SQL Server database carries (`db_owner`, `db_accessadmin`, `db_securityadmin`, `db_ddladmin`, `db_backupoperator`, `db_datareader`, `db_datawriter`, `db_denydatareader`, `db_denydatawriter`, `guest` — `dbo` is deliberately NOT excluded: it is the database's default user schema); DuckDB, being Postgres-lineage, excludes `pg_catalog` beside `information_schema`. The MSSQL and DuckDB lists are floors, deliberately known-incomplete exactly like Oracle's — no arm64 containers exist for either dialect (pre-existing), so both are unit-verified against mocked metadata rather than container-verified. **These lists are a floor, explicitly known-incomplete** — they name the schemas the pinned drivers verifiably report as plain user rows, not every schema an engine ships; extending them is additive.

**The floors can over-exclude, and `introspection_include_schemas` is the escape hatch.** A prefix entry cannot tell the engine's schemas from a customer's own: any Oracle schema starting `APEX_` — including a team's own `APEX_REPORTING` reporting schema — is invisible to all three operations, with no warning, and the authoring agent is then told the data does not exist. A datasource registered with `introspection_include_schemas: ["apex_reporting"]` (§3.3) exempts exactly that name from the exclusion in all three operations — every other floor entry, including the rest of the `apex_*` family, stays hidden. Exact names — or dotted NAMESPACES (087: `a1.sales` exempts one catalog's `sales` while leaving the other's excluded, which a bare name cannot express) — over the legal-identifier alphabet of the supported dialects: letters, digits, `_`, `$`, `#`, lowercase, in one or more dot-separated non-empty segments (the prefix language belongs to the floors; a pattern or quoted identifier would look like it exempts a family while exempting nothing, so anything outside the alphabet is rejected at save, while `_` is an ordinary name character exempting the exactly-named schema). A single segment matches the schema level on every dialect, so every entry stored before 087 keeps working; normalized by the ONE rule — trim, lowercase, drop blank-after-trim entries, deduplicate (first-seen order) — at the registry's save boundary (every write path crosses it) and again at the repository's read boundary (restore and manual JSONB edits bypass save, and an unnormalized entry silently exempts nothing); matching case-insensitive like the exclusion itself; absent/empty = today's behavior.

**Namespace filters (087).** All three operations speak the dialect's `NamespaceShape` (§4.2), not "a schema".

- REST takes `?namespace=a1&namespace=sales` (repeated) or `?namespace=a1.sales` (dotted shorthand); MCP takes `"namespace": ["a1", "sales"]`. The pre-087 `schema` parameter keeps working forever (§12.1) and accepts the dotted form too, so an agent can pass back exactly what a listing gave it. `namespace` wins when both are present.
- Routing: a catalog-routing dialect takes its single level in the JDBC **catalog** argument and leaves the pattern null (Connector/J's default — otherwise a filter selects nothing and every table reports a null schema). Every other dialect takes the innermost segment in `schemaPattern` and the **next-outer segment in the catalog argument**. That last part is what 087 fixed: the catalog argument was a hard-coded `null` on all three operations, which is correct only while a connection has exactly one catalog.
- A filter DEEPER than the dialect's namespace matches nothing and returns an empty result — it cannot name a real place, and silently dropping its extra segments would answer a different question.

**The merge this fixed was measured, not inferred.** Verified 2026-09-07 against duckdb_jdbc 1.5.5.1 with two `ATTACH`ed database files, each holding a `sales.orders`: the schemas listing reported two indistinguishable `sales` rows, and `getColumns(null, "sales", "orders", "%")` returned **both tables' columns as one table's** (`id, one_col, id, two_col`). The same read qualified by catalog returns each table's own columns. An authoring agent handed the merged list writes SQL against columns that do not exist in the table it named.

Rules:

- **Scope: `author`** on every surface (REST and MCP), matching the [§8.1](#81-post-apiv1datasourcesnametest) connection-test precedent — introspection opens a live connection against a production datasource, and its stated consumer (authoring agents) holds `author` ([Auth §7.6](auth.md#76-operation-matrix--the-permission-catalog-authoritative)).
- **Read-only by construction**: these three operations issue only `DatabaseMetaData` calls, no statements. The statement-executing siblings landed later and are non-writing by their own construction: §7C's table statistics run bounded catalog queries, and §7D's probe runs one classified SELECT — neither writes, and neither relaxes anything said here.
- **`table`, `schema` and `namespace` filters are exact-match identifiers, not LIKE patterns** — `_` and `%` in a name are escaped with the driver's `getSearchStringEscape()`, so a filter for `order_items` cannot match a sibling table like `order1items`. The escape applies only to the true pattern arguments (`schemaPattern`, `tableNamePattern`); the JDBC **catalog argument is a literal** ("must match the catalog name as it is stored") and is never escaped — an escaped catalog would match nothing for a MySQL database whose stored name carries `_`/`%`.
- **An unknown schema or namespace FILTER on a listing is not an error** — it matches nothing and returns an empty list (the house filter philosophy; see `datasources_list`'s dialect filter in [MCP §6.2.10](mcp-server.md#6210-datasources_list)). A table-ADDRESSED read is different — see the three-state rule below.
- **A table-addressed read resolves its table first (123 §A).** Every read that names one table — the columns operation, the §7C catalog statistics, and `datasources_preview_rows` — first resolves the table through the module's `TableResolver`, using the SAME catalog call the tables listing uses (same namespace routing, the dialect's full `introspectionTableTypes` so a VIEW is never "missing", exact-match identifiers). Three states:
  1. **Present** → the read proceeds exactly as before. An existing table with zero readable columns, or an engine holding no catalog stats for an existing table, stays an EMPTY result — empty is valid when the table exists.
  2. **Absent** → the read is refused with **`404 datasource.table_not_found`** ([Pipeline Contract §13.8](pipeline-contract.md#138-datasource)). The message wording follows the dialect's `introspectionCatalogIsComplete` (table below): on a complete catalog it asserts "table `<t>` does not exist in `<namespace>`"; on a privilege-filtered one it says "table `<t>` was not found — it does not exist, or this datasource's credentials cannot see it". When a listed name is close — case-folded equality first, then an edit distance ≤ 2 over the names the namespace's listing returned — the message adds "Did you mean `<name>`?" and `details` carries `table`, `namespace` and `suggestion`. Note the corner this creates deliberately: a table-addressed read inside an UNKNOWN namespace reports the table as not found in that namespace (a namespace with no visible tables and one that does not exist are indistinguishable to the catalog read) — only the LISTING operations keep the empty-list rule for unknown filters.
  3. **Present but unreadable** — the read itself fails with a permission SQLSTATE → **`403 datasource.table_forbidden`**: "table X exists but this datasource's credentials cannot read it". Classified per dialect — Postgres `42501`; MySQL vendor codes 1142/1143 under `42000` (discriminated on the vendor code, not the state); SQL Server 229/230 under `42000`; Oracle `ORA-01031` (vendor 1031) — at the statement-executing boundaries (`datasources_preview_rows`, `sql_probe`; there is no REST stats/preview endpoint). A permission refusal on an absent table cannot happen, so translating only after resolution said present is sound. Oracle's `ORA-00942` is deliberately ambiguous between absent and invisible and stays on the not-found path. The metadata reads themselves (columns, stats) need no translation: on the dialects whose drivers privilege-filter column metadata at all, a present-but-unreadable table simply yields zero rows — state 1's empty result.
- **Catalog completeness is a per-dialect fact** (`DialectAdapter.introspectionCatalogIsComplete`):

  | Dialect | Complete? | Evidence |
  |---|---|---|
  | POSTGRES | yes | pgjdbc 42.7.13 `PgDatabaseMetaData.getTables` selects from `pg_catalog` and appends `AND has_table_privilege(...)` ONLY when `connection.getHideUnprivilegedObjects()` is true; the property defaults to false and is set nowhere in this repo |
  | MYSQL | no | Connector/J reads `information_schema`, which lists only the tables the login has some privilege on |
  | ORACLE | no | `ALL_TABLES` lists only tables the user has any privilege on |
  | MSSQL | no | `sys.tables` is permission-filtered (Microsoft: a login sees only securables it owns or has some permission on) |
  | H2 | yes | embedded engine; the catalog IS the database, no privilege filtering on metadata reads |
  | DUCKDB | yes | embedded engine, same reasoning as H2 |
  | SQLITE | yes | embedded engine, no grants concept at all |
  | LAKE | n/a | resolves through its own registry branches (`lake_table_not_found`); the property is declared `true` (the underlying DuckDB catalog is complete) but is not consulted |
- **An unknown datasource name is `datasource.not_found`** ([Pipeline Contract §13.8](pipeline-contract.md#138-datasource)).
- **A connection failure during introspection is `pipeline.execution.datasource_unreachable`** ([Pipeline Contract §13.8](pipeline-contract.md#138-datasource); HTTP 502 on REST, an `isError` envelope on MCP) — a customer database being down is not a server error: no raw 500, no `-32603`, logged at WARN without a stack. The translation happens at the introspector's lease boundary and covers **both** failure families: the `SQLException` of a refused/timed-out lease or a connection that died mid-read, and the RuntimeException family of pool construction (`PoolInitializationException` at first lease on a down database, a missing driver class, a property rejected at parse time). Post-lease the SQLException translation narrows to the **connection family only** — SQLState class 08 (checked on the exception itself and along its `cause`/`nextException` chains, because some drivers carry the state only on a wrapped exception), the JDBC connection-exception subclasses, `SQLRecoverableException`, `SQLTimeoutException`, and the per-driver connection-loss knowledge: SQLite's result codes (`BUSY`, `IOERR`, `CANTOPEN`, `NOTADB` — the vendored driver reports `SQLiteException` with a null SQLState, so the state-based branches cannot see it; classification is by primary code, never a blanket "null SQLState means down"), h2's closed-connection codes (`90007` closed object, `90098`/`90121` closed database — h2 carries the code as BOTH SQLState string and vendor code, outside the SQL-standard class range), and the DuckDB/SQLite JDBC-layer closed-connection lifecycle messages (both drivers report a closed connection as a plain `SQLException` with null state and code 0 — the message is the only discriminator, and the exact message + exact plain class keeps native errors out). Any other `SQLException` from a **metadata read walk** is a defect in this module or a driver bug and propagates as-is rather than being masked as "database unreachable". The **current-schema read** inside columns() is classified at the same place with the same family: feature-unsupported (the typed exception or SQLState `0A000`) reads as "driver reports none"; connection loss is the 502 path above; anything left (a non-connection failure of the read itself — pgjdbc's `getSchema()` executes `select current_schema()` on the server, so a statement cancel `57014` or permission error lands here) is the catalogued `pipeline.execution.parameter_required` with the driver exception attached as cause — never a raw rethrow to either surface. **The outer-catalog read is classified with the same three families (#336):** on a two-level shape the same rule applies to `getCatalog()`, because there the silent fallback is exactly the merge this section exists to prevent — a capability statement keeps the un-cataloged default, any other failure raises. The stats read (§7C) shares the current-namespace default and the rule. Driver text never reaches the wire (the caller can run the §8.1 connection test for the scrubbed failure detail).
- Credentials are never part of any introspection payload — the operations read schema metadata only.

`quoteIdentifier` has a second consumer since 087: the executor's **write-back** identifiers ([DAG Executor §6.4.3](dag-executor.md#643-outputtarget-datasource--write-back)) route through it instead of quoting `"…"` unconditionally — the SQL standard's spelling, which MySQL rejects without `ANSI_QUOTES` and MSSQL spells with brackets.

Surfaces: REST `GET /api/v1/datasources/{name}/schemas`, `/tables`, `/tables/{table}/columns` ([REST API §9.7](rest-api.md#97-schema-introspection)); MCP `datasources_get_schemas`, `datasources_get_tables`, `datasources_get_columns` ([MCP §6.2.16–18](mcp-server.md#6216-datasources_get_schemas)). The two statement-executing siblings are MCP-only: the catalog-statistics read `datasources_get_table_stats` (§7C) and the classified free-SQL probe `sql_probe` (§7D).

---

## 7C. Catalog table statistics

Shipped in 107 as the MCP tool `datasources_get_table_stats` ([MCP §6.2.33](mcp-server.md#6233-datasources_get_table_stats); MCP-only — no REST twin). One table's statistics, **always from the engine's OWN catalog** — `pg_class`, `information_schema`, `sqlite_stat1`, Parquet footers — and **never from scanning the table**: there is no `COUNT(*)` and no `COUNT(DISTINCT)` anywhere on this path, by construction, so the read is safe at any table size. It rides the same `SchemaIntrospector`/registry-pool lease boundary as §7A (same visibility gate, same `datasource.not_found` / `pipeline.execution.datasource_unreachable` translations), with the dialect's per-engine recipe declared as a `TableStatsPlan` on the adapter (`TableStatsPlans`).

**Payload:** `{row_estimate?, stats_as_of?, stats_source, indexes: [{name, columns, unique, primary, kind}], columns: [{name, n_distinct?, distinct_is_ratio, null_fraction?, min?, max?}]}`. The stat fields follow the envelope's omitted-when-null convention — a missing `row_estimate` asserts "the catalog does not hold this", never a zero. `stats_source` names the catalog the numbers came from, or `"none"` — a valid answer, not an error. A LAKE table has no indexes; its registered partition column IS the access structure the engine prunes on, so it reports as a pseudo-index `{name: "partition", kind: "partition"}`. **The per-column `min`/`max` are the catalog's estimates, not a scan** — the planner's histogram ends from the last `ANALYZE` (the parquet footer's stored bounds for a lake), so a value can sit outside them: read them as bounds and `sql_probe` for the exact bound (139 §F — an agent read "max 260" as a data oddity when the true max was 265 and the rows between were live).

**Per-dialect support** (each row names the catalog the numbers come from):

| Dialect | row_estimate | stats_as_of | indexes | column stats | stats_source |
|---|---|---|---|---|---|
| POSTGRES | `pg_class.reltuples` (`-1` = never analyzed → null) | `greatest(last_analyze, last_autoanalyze)` | `pg_index`/`pg_attribute` in key order (`unnest(indkey) WITH ORDINALITY` — never a parse of `pg_indexes.indexdef`); expression-index columns drop out | `pg_stats`: `n_distinct` (a NEGATIVE value is a ratio of the table, normalized against the row estimate — `distinct_is_ratio` travels when it cannot resolve), `null_frac`, `histogram_bounds` first/last as min/max (the `anyarray` column travels as text; unnesting it is refused outright) | `pg_class` |
| MYSQL | `information_schema.tables.table_rows` (InnoDB's estimate) | — | `information_schema.statistics` in `seq_in_index` order; functional key parts (null column) drop out | none (`information_schema.column_statistics` histogram JSON has no reliably typed min/max — deliberately not read) | `information_schema.tables` |
| H2 | `information_schema.tables.row_count_estimate` | — | `information_schema.indexes`/`index_columns` | none | `h2_information_schema` |
| DUCKDB | `duckdb_tables().estimated_size` | — | `duckdb_constraints()` (PRIMARY KEY / UNIQUE, ordered key arrays) merged with `duckdb_indexes()` (explicit `CREATE INDEX`; columns parsed conservatively from the `expressions` text — a computed expression names no column and is dropped) | none | `duckdb_tables` |
| SQLITE | `sqlite_stat1`'s leading stat token — **post-ANALYZE only**: the catalog table does not exist until the first `ANALYZE`, and that absence is absorbed into a null estimate | — | `pragma_index_list`/`pragma_index_info` (an `INTEGER PRIMARY KEY` rowid alias has no index — none is reported, which is the truth of the storage engine) | none | `sqlite_stat1`, falling back to `none` when the catalog does not exist |
| ORACLE | `all_tables.num_rows` | `last_analyzed` | `all_indexes`/`all_ind_columns`, primary flag via `all_constraints` | none | `all_tables` |
| MSSQL | summed `sys.partitions.rows` over the heap/clustered allocation (`index_id IN (0,1)` — summing every partition would count nonclustered copies) | — | `sys.indexes`/`sys.index_columns` in `key_ordinal` order (included columns dropped) | none | `sys.partitions` |
| LAKE (parquet) | sum of `parquet_metadata` row-group `num_rows` over DISTINCT (file, row group) — footer reads, one row per (file, row group, column), so a naive sum multiplies by the column count | — | the partition pseudo-index (`kind: "partition"`) from the registry's `partition_column` | `null_fraction` (summed null counts over value counts; a writer omitting null counts makes it unknowable — null, not a guess) and numeric-aware min/max from `stats_min_value`/`stats_max_value` (the catalog types them VARCHAR; the comparison is done in Kotlin because SQL's MIN/MAX would compare `"100" < "9"` lexically) | `parquet_metadata` |
| LAKE (iceberg) | — | — | the partition pseudo-index is still reported | none | `none` — the registered location is the table's metadata JSON, and the DuckDB 1.5.x iceberg extension exposes no per-column statistics a footer-style read can reach; a documented gap |

Rules:

- **An unknown TABLE is the §7A refusal, not empty stats** (123 §A): the stats read is table-addressed, so it resolves the table first and an absent one is `datasource.table_not_found`. Empty stats now mean exactly one thing — the table EXISTS and the catalog holds nothing for it: the stat fields are null/absent, `indexes`/`columns` empty, and `stats_source` carries the dialect's own label (`none` when even the catalog is absent). An unknown DATASOURCE is `datasource.not_found`.
- **The statement timeout is clamped to 10 s** — the datasource's own `query_timeout_seconds` applies only when TIGHTER. Catalog reads never scan a table — that is the whole point of the section — so they must not wait on a table scan's budget. The one exception is the lake's footer read, clamped to **60 s**: it is still metadata (no data pages are read), but a day-partitioned table is hundreds of Parquet footers over object storage — the demo's two-year `hvfhv_trips` (~700 files, unsigned S3) does not answer inside the catalog bound (measured live, 107). Footer rows are bounded at 65,536 so a million-file glob cannot stream its catalog through the wire.
- **Namespace routing is §7A's**: the caller's `namespace` filter, else the connection's current namespace — and a datasource reporting no current schema fails with `pipeline.execution.parameter_required` exactly like the columns read. A filter deeper than the dialect's namespace names no real place and answers empty stats. A lake's unfiltered read resolves only when exactly one namespace is registered; several refuse the same way.
- **Scope: `read`** on the MCP surface — the engine's own stored ESTIMATES about shape, never customer row data (the `templates_used_by` reasoning, [Auth §7.6](auth.md#76-operation-matrix--the-permission-catalog-authoritative)) — which is why it sits below the §7A tools' `author` floor.
- The LAKE location reaches `parquet_metadata(...)` only after the registry's location grammar is re-checked at the SQL-emission boundary (`s3://`/`file://`, no quotes/whitespace/control characters — the same total grammar the view generation enforces); JDBC-path identifiers are prepared-statement binds, never interpolated.

## 7D. The SQL probe

Shipped in 107 as the MCP tool `sql_probe` ([MCP §6.2.34](mcp-server.md#6234-sql_probe); MCP-only). The bounded, read-only free-SQL probe: **ONE** classified `SELECT`/`WITH` against a datasource, row-capped and timeboxed, answering rows + the canonical column schema + `wall_ms` of query time + the EXPLAIN plan captured BEFORE the query ran — a debug probe for authoring, not an export. `tempdb` is not a datasource read but a scratch check (since 2026-09-11; contract corrected 2026-09-16, #119): the statement is prepared against a fresh, empty in-memory H2 in the staging mode, and the payload's `validation_status` says how far the engine got — `executed` when a self-contained statement ran (rows), `incomplete` when H2 stopped at a staged table that exists only inside a full execution, in which case nothing after that table was checked and `parsed` is `null`. The contract, the H2 measurement behind it and the two ways to finish an incomplete check are in [MCP §6.2.34](mcp-server.md#6234-sql_probe). Since 186 the scratch engine opens **de-privileged** (staging §9.5's two-phase shape, shared as `H2RestrictedSession`): the probe's session is a grantless non-admin user, so a host-reaching function the SELECT shape can carry — `FILE_READ`, `CSVREAD` — is refused by H2 (SQLState `90040`, classified permission-denied) rather than answered.

**The gate runs before anything is leased.** There is deliberately no general SQL parser in this repo, so `SqlStatementClassifier` is a conservative token scan with one job: admit exactly one `SELECT`/`WITH` statement, and nothing carrying a statement or session verb that can write, mutate session state, or shell out to the engine — `INSERT UPDATE DELETE MERGE UPSERT REPLACE DROP CREATE ALTER TRUNCATE GRANT REVOKE DENY CALL EXEC EXECUTE COPY ATTACH DETACH INSTALL LOAD PRAGMA SET USE VACUUM ANALYZE EXPLAIN IMPORT EXPORT CHECKPOINT INTO`. (`INTO` earns its place one step past a plain keyword list: `SELECT ... INTO t` is the one statement that STARTS with `SELECT` and still writes. `EXPLAIN`/`ANALYZE` are denied because the probe wraps the statement itself and a nested one would defeat the timebox accounting.) The scan strips line comments (`#` on MySQL only — elsewhere `#` is an operator), nested block comments, quoted literals (MySQL backslash escapes included) and Postgres/DuckDB dollar-quoted strings first, so a denylisted word inside a string or comment never trips the gate and a `;` inside one never counts as a statement separator. **Refusals are conservative BY DESIGN: false positives err toward refusal** — a column named `merge` trips the denylist — and the inverse gap is documented, not hidden: a statement-shaped trick the scanner cannot see through (a side-effecting function call such as `pg_terminate_backend`) is NOT caught. The gate is a shape check, not a side-effect proof; the datasource's own DB-user privileges remain the last line (§5.7).

**The plan comes first.** The dialect's EXPLAIN wrapper runs on the SAME lease, BEFORE the query, with the same binds and the same timeout (a plan can depend on the values) — so a timed-out probe still answers with the plan that explains it. Any EXPLAIN failure (unsupported shape, driver refusal, its own timeout) degrades to a null `plan` rather than failing the probe: the plan is best-effort, never the point of failure. `plan` carries `{scan?, estimated_rows?, raw, partitions_scanned?, partitions_total?}` — `scan` is the short per-dialect access description (`seq`, `index:<name>`, `partition_prune x/y`), `raw` the full plan text capped at 4096 chars (256 result rows), and every field but `raw` is a best-effort extraction that is omitted-when-null.

| Dialect | EXPLAIN form | What the summary reads |
|---|---|---|
| POSTGRES | `EXPLAIN <sql>` | root `QUERY PLAN` line: `seq` for `Seq Scan`, `index:<name>` for `Index [Only] Scan using`; row estimate from the root's `rows=N` |
| MYSQL | `EXPLAIN <sql>` | first row's `type` (`ALL` → `seq`; else `index:<key>` when a key is read) and `rows` estimate |
| H2 | `EXPLAIN <sql>` | the access path rides in the rewritten statement's `/* ... */` comment — `/* PUBLIC.TRIPS.tableScan */` → `seq`, `/* PUBLIC.IDX_CITY: CITY = 'x' */` → `index:PUBLIC.IDX_CITY`; no row estimate |
| DUCKDB / LAKE | `EXPLAIN <sql>` | the box-drawing plan text; the pruning marker is `Scanning Files: x/y` → `partition_prune x/y` with `partitions_scanned`/`partitions_total`; the row estimate is the first `~N row` or `~N rows` annotation in the plan, the root's when the root carries one. Without the marker `scan` is the plan's first scan node as `SEQ_SCAN`, `READ_PARQUET`, `TABLE_SCAN` or `INDEX_SCAN` (DuckDB 2.0 prints the name as a title in the box's border; the summary keeps the earlier spelling), absent when the plan has none. With no static file filter the marker is ABSENT (and a filter selecting every file is optimized away entirely) — the partitions fields stay null, the honest "no pruning information", never `y/y`. DuckDB 1.5.6.0 still prunes through `CAST`/`UPPER` on the partition column (verified, re-probed 2026-11-13 by `SqlProbeLakeTest`) — a function on the column does NOT defeat the pruning this marker reports |
| SQLITE | `EXPLAIN QUERY PLAN <sql>` | the `detail` column: `SCAN t` → `seq`, `SEARCH t USING [COVERING] INDEX <name>` → `index:<name>`; no row estimate |
| ORACLE / MSSQL | none — `plan: null` | `EXPLAIN PLAN FOR` writes a plan TABLE and `SHOWPLAN` needs session state; neither is a read, so no wrapper is declared |

**The gate is shared.** The parameter engine's selector runner (#194) runs every rendered selector through this same `SqlStatementClassifier` gate, before any lease, through `ReadOnlyStatementLease` (§5.3) — a refused statement is a per-parameter error at evaluate and `selector_query_failed` at save, never an execution.

**Parameters are the pipeline grammar's.** `:name` placeholders bind through the same Spring `NamedParameterUtils` binder pipeline SQL uses, so probe SQL parses `:name` exactly the way a template's rendered output does; every referenced name must be supplied in `parameters` with its canonical type (`type` is a LogicalType — `NULL` is not declarable — and `value` its wire string: BIGINTEGER/BIGDECIMAL as plain decimal text, temporal in exact ISO forms, BINARY as padded base64; a null value binds SQL NULL). **The forms are judged by the one strict coercion every parameter surface shares (#265)** — a value that does not parse as its declared type is refused, nothing is trimmed (`" 12 "` for an INTEGER is refused, not read as 12 — rest-api change log v2.36's rule, now true here too), booleans are exactly `true`/`false`, and numeric text over 1024 digits is refused before parsing (#278). A reference with no supplied value is refused, never bound as null silently; both are `-32602` argument faults — nothing was leased, nothing ran — and the refusal names the parameter, never the value text.

**The clamps.** `limit` defaults to 50, clamps to 500 (not refused — a probe asking for more is a sizing error, and `truncated` already says the rest exists); `timeout_seconds` defaults to 10 and is the statement timeout, clamped to **the node's statement timeout for the datasource's dialect** (#167) — [Configuration §3.2](configuration.md#32-executor)'s `node-query-timeout-seconds-by-dialect.<dialect>` when the operator set one (LAKE ships 180), else `node-query-timeout-seconds` (60). One knob, not a second constant: a probe exists to verify what a node is about to run, and a ceiling below the node's own budget refused exactly the verification scans the node completes (an acceptance run's percentile probe over the lake table timed out at the old static 30 s while the same scan ran as a node). A datasource's own `query_timeout_seconds` **tightens** that ceiling and never loosens it (#405): the bound is `min(ceiling, query_timeout_seconds)`, because a datasource that declares a value below the ceiling gives its nodes that value unless a node or its pipeline sets its own (§5.5), so its probe gets no more; a value above the ceiling changes nothing. A stored value is always ≥ 1 (the `chk_datasource_query_timeout` constraint and `datasource.validation.query_timeout_invalid`, §9), so no stored datasource can unbound or zero a probe; an in-memory non-positive value falls back to the ceiling. A request above the bound is clamped, not refused, and the payload's `timeout_seconds` reports the timeout the statement ran under (the `tempdb` scratch check clamps to the H2 ceiling). A driver timeout arrives as `SQLTimeoutException` OR as a server-side cancel (pgjdbc delivers `queryTimeout` as SQLState 57014, a plain `PSQLException`) — both classify as the timeout, surfaced as the catalogued `pipeline.node.query_timeout` ([Pipeline Contract §13.4](pipeline-contract.md#134-node-execution), since T202) with `details` carrying `reason: "timeout"`, `wall_ms`, `timeout_seconds` and the pre-captured plan. Any other driver refusal is `pipeline.node.query_execution_failed` with the bounded driver message; an unreachable datasource is `pipeline.execution.datasource_unreachable`.

**Scope: `author`** — the probe returns arbitrary customer ROW DATA, the 037 F rule it shares with `datasources_preview_rows`. **Audit:** the `sql` argument never reaches the audit log — the dispatcher records `sql_sha256` + `sql_length`, never the text ([MCP §14](mcp-server.md#14-audit)).

---

## 7E. Learned facts (the semantic layer beside introspection)

Round 118 ([design record](superpowers/specs/2026-09-11-learned-semantic-layer-design.md) v0.1 — the authority; this section is a pointer). What an agent learns about a datasource that JDBC metadata cannot say — a unit, a time zone, a sample rate, a grain, what a coded value means, a join that holds, a trap — is recorded as a structured row keyed by the object it describes (`learned_facts`, [metadata-db §4.18](metadata-db.md#418-learned_facts)) and served INLINE by the three §7A operations and `GET /datasources/{name}` ([REST API §9.7A](rest-api.md#97a-learned-facts-on-the-introspection-endpoints-118), [MCP §6.2.18a](mcp-server.md#6218a-the-learned-fact-block-on-introspection-responses-118)), so the next session reads it where it is already looking.

The rules that touch this module:

- **Nothing introspection provides is stored** (D-S2): the closed kind list ([Enums §19](enums.md#19-learnedfactkind--what-a-learned-fact-is-about)) has no type / nullable / key / comment / partition kind; §7A stays the source for those and is what facts are checked against.
- **Refs are validated against live introspection at record time** (§3.1) — one `columns()` read per referenced table, whose result is also the table's fingerprint (§3.2); a ref that does not resolve is `semantics.ref_unresolved` and the store never starts stale.
- **A WORKSPACE rule may be a pure rule** (136 §B / T278): a `definition`, `exclusion` or `preference` may carry NO refs — a rule that spans datasources ("busiest day = A + B combined") is recorded once, against the datasource the question is mostly about, and names no table; it stays bound to that datasource for visibility and for the `definitions` block the listing carries, its fingerprint is empty, and the drift check has nothing to compare (never `stale`). A DATASOURCE-scope kind keeps requiring a ref (`semantics.fact_invalid`); the database says the same in V26's `chk_learned_facts_refs`.
- **Evidence runs through the §7D probe path** — the same classifier, lease and timebox as `sql_probe`; a statement the classifier refuses or the database refuses does not record the fact.
- **Trust follows the evidence, except for a choice** (design §5, C.2): a fact recorded with `evidence_sql` is `observed`, without it `asserted` — but a `definition`, `exclusion` or `preference` is a workspace's choice and lands `asserted` whatever it carries (the evidence is still run and stored); `verified` is a person's confirmation, `observed` is for facts about the data. The derivation is `LearnedFactRecorder`'s one expression.
- **Drift is detected at read** (§6): `columns()` recomputes each fact's per-table fingerprint and a complete `tables()` listing checks each fact's tables; a demotion (`needs_review`, `stale`) is written back. Nothing re-maps — a rename and a "drop + unrelated add" are indistinguishable to a machine.
- **Visibility follows the grant** (D-S1/D-R7): a DATASOURCE fact is visible wherever the datasource is; a WORKSPACE fact is one workspace's. The record verbs are the `semantics_*` MCP tools ([MCP §6.2.37–39](mcp-server.md#6237-semantics_record)); the refusal codes are [Pipeline Contract §13.15](pipeline-contract.md#1315-learned-semantics).
- **A WORKSPACE rule can be implemented by a script** (7e, the [transform-nodes design record](superpowers/specs/2026-09-09-transform-nodes-design.md) §2.3/§8.3; [Templates §3.4](templates.md#34-implements-and-drift)): a `jsonata`/`javascript` template version may cite `definition`, `exclusion` and `preference` facts in `implements` (a `template_implements` row per citation, [metadata-db §4.21](metadata-db.md#421-template_implements)); DATASOURCE facts cannot be cited. Every WORKSPACE fact on `semantics_list` and on the listing's `definitions` carries `implemented_by: [{template_id, version}]` under the reader's template lens. **Retiring or superseding a cited rule never edits the script**: every citing version reads `needs_review` on read, naming the retired fact and its successor, until a deliberate re-cite clears it. A cited fact cannot be hard-deleted (the citation's FK has no cascade) — retirement is the only way out, as it always was (D-S11).

## 8. Connection Testing

### 8.1 `POST /api/v1/datasources/{name}/test`

```json
// Response (200 OK):
{
  "schema_version": 1,
  "correlation_id": "uuid",
  "data": {
    "connected": true,
    "server_version": "PostgreSQL 16.2 on x86_64-pc-linux-gnu, ...",
    "tested_at": "2026-08-05T14:30:00Z",
    "latency_ms": 23
  }
}
```

Or on failure:

```json
{
  "schema_version": 1,
  "correlation_id": "uuid",
  "data": {
    "connected": false,
    "tested_at": "2026-08-05T14:30:00Z",
    "error": "Could not acquire connection: Connection refused.",
    "error_class": "java.net.ConnectException"
  }
}
```

Note: connection test failure is **not** an HTTP error. The caller asked "can I connect?" and got an honest answer. HTTP 200 always, provided the datasource exists and may be connected to at all: a datasource that reaches the metadata database is refused with `400 datasource.validation.metadata_target_forbidden` and nothing is tried (§5.10). The `data` object is the wire form of `TestResult` (§6.1). The datasources screen and the MCP tool `datasources_test` report the same code.

### 8.1B The last test's outcome is stored, and listed

A connection test writes its outcome to the datasource row: `last_test_at`, `last_test_ok` and
`last_test_message` (metadata-db §4.10, migration V9). Every read path projects them as the
additive `last_test` object (§3.2), and the datasources screen renders them as a column — an
`ok` / `failed` badge, the timestamp, and the driver's message.

**Why this exists.** Listing a datasource does not connect to it. On 2026-09-02 every
multi-node demo pipeline failed at CONNECT with `password authentication failed for user
"dp_demo_ro"` while the datasources screen showed `sample-trips` as fine — there was no surface
on which a datasource could be *wrong*, only surfaces on which it could be *silent*. This is the
column that would have said "auth failed since 2026-08-30".

Three paths write it, all through the same probe (§8.1): `POST /datasources/{name}/test`, the
UI's Test button, and the §8A.3 rule-3 bootstrap credential check. `last_test_message` carries
the driver's own sentence on failure (the DEEPEST cause with text — HikariCP's "Connection is
not available, request timed out" names no database and diagnoses nothing) and the server
version on success. It is redaction-scrubbed at the probe like every other `TestResult` message,
so it is safe on the wire and on the screen.

**The write is an observation, not an edit.** It touches those three columns and nothing else —
in particular it does **not** move `updated_at`. That is the single documented exception to
metadata-db §2's "every UPDATE sets `updated_at`", and it exists so §8A.3 rule 1's promise (an
operator's row survives a boot byte-untouched) stays a mechanical check rather than a claim.

This is **not** a health poller. It records the outcome of tests that already happen; the
scheduled polling of §8.3 remains v1.1+.

### 8.2 Pre-execution check

Before pipeline execution begins, the executor pre-checks that every datasource referenced by the pipeline's nodes is configured and reachable. Failures here abort before any node runs, with error code `pipeline.execution.datasource_unreachable` (registered in the central catalog, [Pipeline Contract §13.8](pipeline-contract.md#138-datasource) — HTTP 502).

Pre-check is a fast `SELECT 1` (or dialect-equivalent) against each datasource. Cost: milliseconds per datasource, parallelizable.

### 8.3 Background health checks (optional)

In v1.1+, the system can poll datasources on a schedule and surface health in the UI. Not in v1.

---

## 8A. Bootstrap registration (config-declared datasources)

A deployment can declare datasources in a file and have the app register them at startup:
[`datapipelines.bootstrap.datasources-file`](configuration.md#318-bootstrap), unset = off. The
mechanism is generic (IaC-style environment setup); the datapipelines.co demo is its first user,
registering the sample databases as `global` + `readonly`.

Bootstrap entries cross the SAME §9 validation as the API — there is no startup-only shortcut —
so since 186 a file-backed entry (the demo's SQLite and DuckDB samples) additionally needs its
path under a declared [`datapipelines.datasources.file-roots`](configuration.md#326-datasource-pools)
root, or startup fails naming the entry. `app.sh --demo …` exports `/srv/sample` (the read-only
sample volume) for exactly this; the super-admin registration gate does not apply to bootstrap —
the file IS the operator.

### 8A.1 File shape

The `POST /api/v1/datasources` field vocabulary of §3.1, plus two flags. Unknown keys are a
startup refusal, not a silent skip — a mistyped `jdbc_ur` would otherwise register a datasource
with no URL that fails at first query.

The credential follows §3.4: a `credential: {kind, username?, secret?}` block, or the legacy
top-level `username`/`password` pair which means `kind: password` and keeps every pre-087 file
working. Declaring BOTH is a startup refusal rather than a precedence rule — they can disagree, and
no silent winner is defensible. Declaring NEITHER is a refusal too, naming both shapes: that is the
shape of a file whose `password:` key was mistyped, and it must not quietly become "no credential".

```yaml
# /etc/datapipelines/bootstrap-datasources.yml
datasources:
  - name: sample-trips
    display_name: "NYC Taxi Trips (sample)"      # optional; defaults to `name`
    dialect: POSTGRES
    jdbc_url: jdbc:postgresql://postgres:5432/dp_sample_trips
    credential:                                  # §3.4
      kind: password
      username: dp_demo_ro
      secret: ${SAMPLE_PG_PASSWORD}
    readonly: true                               # writes `is_readonly` (§5.7)
    global: true                                 # required, and must be true in v1
  - name: sample-reference
    dialect: SQLITE
    jdbc_url: jdbc:sqlite:/srv/sample/nyc_reference.db
    # SQLite is a FILE: no server, no login, and the xerial driver ignores a
    # username and password entirely. Until 087 this entry carried
    #     username: "sqlite"
    #     password: "sqlite-file-datasource-has-no-authentication"
    # not because anything used them but because the contract had no way to say
    # "there is no credential": §9's `datasource.validation.password_missing`
    # rejects a null-or-empty password on create, and bootstrap registration runs
    # the full §9 validation with no startup shortcut (§8A.3) — an empty password
    # fail-fasted startup with "A password is required on create." (boot-verified,
    # T38). `credential.kind: none` (§3.4) is that way, and V13 stores it as a NULL
    # `credential_encrypted`.
    credential:
      kind: none
    properties:
      jdbc:
        open_mode: "1"                           # xerial read-only open mode — see §8A.4
    readonly: true
    global: true
```

`readonly: true` writes `datasources.is_readonly`, so every §5.7 enforcement layer applies to a
bootstrapped datasource exactly as to one created over the API. `global: true` means
`owner_workspace_id` NULL: an instance datasource, which the registration grants to no workspace. The
`demo` workspace's seeder grants every instance datasource to `demo` (`InstanceDatasourceGrants`);
every other workspace gets each grant from a super admin.

**`global` is required and must be `true`.** The flag is written explicitly rather than defaulted
because registration runs before any workspace exists, so there is no answer to "which workspace
does a non-global entry bind to". `global: false` and a missing `global` are both parse-time
refusals, with different messages; requiring the word means a file written for a later version
cannot be silently read as global by this one.

**A LAKE entry's registry seed (089 §E).** A `dialect: LAKE` entry may additionally declare the
dp-catalog rows its datasource serves (§8C.1), in ONE of two forms:

- **`tables:`** — inline registry rows, each the [rest-api §9.8](rest-api.md#98-lake-tables-the-dp-lake-catalog)
  register shape: `{namespace?, name, format, location, partition_column?}`.
- **`import_manifest:`** — the URL of an 088 `manifest.json` whose `tables[]` the bootstrap
  imports through the registry service's IDEMPOTENT path, so a re-boot re-asserts the registry
  instead of duplicating it. The fetch is server-side and passes the same SSRF boundary as
  `POST …/tables/import`: restricted to the datasource's own `dialect.endpoint` /
  `catalog.ref`, or a plain AWS S3 host — never an arbitrary URL.

Two qualifiers: **`namespace:`** is the shared namespace a seed row without its own lands in
(the demo's manifest carries no namespaces; its tables land in `[nyc, mobility]`), and
**`only_tables:`** filters an import to the named tables — the demo uses it to exclude the
manifest's Iceberg copy as demo scope, the Iceberg read path being proven by the integration
suite rather than the demo datasource. The parse-time refusals: both seed forms together
(they can disagree — the credential-shape rule); either form on a non-LAKE entry (a JDBC
database's tables are discovered, never registered — a `tables:` block under a Postgres entry
is a paste error); `namespace:` / `only_tables:` with no seed (they qualify a seed, they are
not one); and an explicitly EMPTY `tables:` block (a seed of zero tables is a mistake, not a
policy). The demo entry is [`deploy/sample-data/bootstrap-datasources-lake.yml`](../deploy/sample-data/bootstrap-datasources-lake.yml).

### 8A.2 `${ENV_VAR}` resolution

Secrets never live in the file. Every string in the tree — not just `password`; a passphrase is as
likely to sit in `properties.jdbc` — has its `${NAME}` placeholders resolved against the **process
environment** at read time. This is the app's own substitution, not Spring's: the file is runtime
data named by a config key, read from disk after the context is built, so `${...}` in it means
nothing to Spring's placeholder resolution.

A placeholder whose variable is not set is a startup refusal naming the variable. It is never left
as a literal, because a datasource registered with `${SAMPLE_PG_PASSWORD}` as its credential fails
much later, as an unintelligible authentication error against a database nobody suspects.

### 8A.3 Semantics: create-if-absent, never update

Applied once per startup, after Flyway and after the [Auth §4.4](auth.md#44-bootstrap-admin)
actor is resolved, before the server accepts traffic. `created_by` is that actor for every entry.

- **Create-if-absent by `name`.** An existing row is left byte-untouched and logged at INFO. This
  is the operator's guarantee: a restart never reverts an edit they made, and a datasource they
  deleted never resurrects itself. "Existing" includes **soft-deleted** rows — `name` is the
  primary key (§9 `duplicate_name`), so a soft-deleted name is permanently taken.
- **Full §9 validation per entry, test pool build (§5.4) included.** Registration goes through the
  same save path as the REST endpoint; there is no startup-only shortcut. Skipping the pool build
  because "it is slow at boot" would ship a demo that registers dead connections and discovers it
  at first query.
- **One entry at a time, fail-fast.** Entries are applied in file order, each fully validated and
  written before the next is attempted. The first failure refuses startup: a half-registered demo
  is worse than a loud one, and create-if-absent makes the operator's retry idempotent.
- **Rule 3 — a credential desync is reconciled by CONNECTING, never by preferring a source**
  (added 2026-09-03). For an entry whose row already exists AND whose file credential **differs**
  from the stored one — equal credentials are the ordinary boot and nothing is probed:

  | Probe result | What happens |
  |---|---|
  | the STORED credential authenticates | the row is left **byte-untouched**. Rule 1 stands: the operator's edit works, so it is kept |
  | stored fails, the FILE's authenticates | **the credential alone is updated** — not the name, the display name, the URL, the properties, the readonly flag or the binding — the pool is evicted, and a WARN names the datasource |
  | neither authenticates | the row is left alone and an ERROR names the datasource and the environment variable an operator would change |
  | the stored ciphertext cannot be DECRYPTED | the row is left alone and an ERROR names the encryption key. A credential that could not be READ is not one that failed a LOGIN, and overwriting it would paper over a key problem every other datasource shares |

  A row §5.10 refuses (it reaches the metadata database) is never reconciled: the check comes before
  the credentials are compared, nothing is probed, the stored credential stays, and startup goes on.

  A **soft-deleted** row is never reconciled: rule 1 promises a deleted datasource never
  resurrects, and writing its credential back would be a resurrection in all but the flag.

  Startup does **not** fail on a broken credential — the app has to boot for an operator to be
  able to fix the row — so the ERROR line is the loud part. Every branch that probed records its
  outcome on the row (§8.1B), which is what puts the answer on the screen.

  **Why this is not "always update".** Always-update would revert an operator's edit on every
  boot, which is exactly what rule 1 exists to prevent. Rule 3's narrowness is entirely in the
  fact that a *probe*, not a *preference*, decides: it fires only on a difference, writes only on
  a proven failure paired with a proven success, and writes only one column.

  **The incident it closes.** `sample-trips` was registered on 2026-08-30.
  `SAMPLE_PG_PASSWORD` later changed; the sample database's role got the new password at the next
  load, the stored row kept the old one, and nothing compared them. A clean-machine rehearsal
  cannot see this class of defect at all — it exists only on the upgrade path.

Failures here are startup refusals, not API errors — nobody submitted a request — so they carry no
`datasource.validation.*` response code of their own. An entry that fails §9 raises that rule's
code in the startup log, exactly as it would have in a `400`.

### 8A.4 SQLite read-only open mode

`readonly: true` is a datapipelines-level flag (§5.7); making the SQLite *driver* open the file
read-only is a `properties.jdbc` key, and the two are independent — set both for a sample database.

The key is **`open_mode: "1"`** (`1` = `SQLiteOpenMode.READONLY`), verified against the pinned
driver `org.xerial:sqlite-jdbc:3.49.1.0` rather than recalled: with it, `Connection.isReadOnly()`
is true and both `INSERT` and `CREATE TABLE` fail `SQLITE_READONLY`. The similarly-named
`jdbc.explicit_readonly` is **not** a read-only switch — with it alone the same writes succeed; it
only makes an explicit `Connection.setReadOnly(true)` meaningful. Re-verify the key against the
driver on any xerial upgrade.

### 8A.5 DuckDB read-only open mode

The DuckDB analogue of §8A.4, used by the trade family's `sample-trade-us` entry. The mechanism
is the DuckDB config `access_mode = READ_ONLY`, delivered as a **connection property** — verified
against the pinned driver `org.duckdb:duckdb_jdbc:1.5.5.1` (2026-09-04), two probed facts:

- the **URL-parameter form** (`jdbc:duckdb:…?access_mode=READ_ONLY`) is **silently ignored** — the
  connection opens read-write and writes succeed;
- the **connection-Properties form** (`properties.jdbc.access_mode: READ_ONLY`) is honored: writes
  on an existing file fail, and opening a read-only connection to a file that does not exist fails
  at connect ("Cannot open database … in read-only mode: database does not exist") — so the loader
  must place the file before the app registers the datasource, which the demo profile's service
  ordering guarantees.

`access_mode` is not in the DUCKDB §5.6 refusal set (only the five extension keys are), so the
bootstrap entry may set it. The demo additionally mounts the sample volume read-only into the
app container — the filesystem-level backstop under the driver lock and the §5.7 flag.

---

## 8C. dp-lake — the catalog, the per-table views, and registry introspection

**dp-lake** is the offering built on the `LAKE` dialect (§4.1): Parquet and Apache Iceberg
tables on S3 or S3-compatible object storage, queried **in place** — no warehouse, no load
step, nothing copied. DuckDB is the engine underneath (an in-memory instance per pooled
connection); the catalog is **dp-catalog**, our own minimal registry, because the engine
cannot LIST a bucket. A LAKE datasource is a READ connector: nothing here writes to the
object store.

### 8C.1 dp-catalog — the registry

A LAKE datasource's tables are exactly the rows of `lake_tables` (V15; [metadata-db §4.15](metadata-db.md#415-lake_tables))
— the registry IS the catalog. `datasource_id` holds the datasource **name**, which is the
`datasources` primary key; there is no surrogate id to point at.

- **`namespace`** — 1–9 segments, each following the pipeline/template segment grammar
  **without `.`** (the dotted shorthand on the wire must round-trip). The view mapping
  (§8C.2) supports one or two segments today; deeper namespaces are registered, recorded
  with a `last_error` and skipped at connect rather than being silently flattened.
- **`name`** — one segment of the same grammar. **`format`** — `parquet` | `iceberg`
  (CHECK-constrained: a third value would generate bad view SQL later).
- **`location`** — `s3://bucket/prefix[/glob]` or a `file://` path; **no other schemes**, and
  no quotes, backslashes, whitespace or control characters anywhere — the value is later
  interpolated into the engine's `CREATE VIEW`, so the refusal is total (a value that would
  need escaping is refused, never escaped). Iceberg tables are registered by their current
  metadata FILE — the measured rule is §8C.7.
- **`partition_column`** — optional; the column the engine's partition pruning keys on.
- **`last_error` / `last_error_at`** (V22) — the connect-time view creation's recorded
  failure and when it was newly recorded (109 §A). NULL/NULL is the healthy spelling;
  recording is transition-only, so `last_error_at` reads as "broken since". Maintained by
  the pool's view application alone; cleared by the next successful view creation.

**Registration pre-flight (109 §A).** `register` and `importTables` prove a candidate table
READABLE before its row is stored: on a scratch connection built exactly like the
datasource's pool (same adapter init, same bundled-extension posture), the table's view is
created and one row is scanned through it. A failure refuses the write with
`datasource.validation.lake_table_unreadable` (400) carrying the engine's error text,
bounded to 2000 characters — a table that cannot be read is never stored to fail every
connect after. Import pre-flights only the triples not already registered: an idempotent
re-import (bootstrap re-runs it on every boot) neither re-reads nor fails on tables that
are already registered.

The surface:

- **REST** ([rest-api §9.8](rest-api.md#98-lake-tables-the-dp-lake-catalog)):
  `POST /api/v1/datasources/{name}/tables` (register one), `DELETE …/tables/{ns}/{table}`,
  `POST …/tables/import` (an inline `tables[]` block, or a `manifest_url` fetched server-side
  and restricted to the datasource's OWN bucket/endpoint — the SSRF boundary), and
  `GET …/lake-tables` (the registry's own rows, `read` scope). The writes are `author`;
  mutating an INSTANCE datasource's registry is super-admin-only, the same workspaces D8 rule as
  an update (`LakeTableMutationGate`).
- **MCP**: `lake_tables_register`, `lake_tables_import`, `lake_tables_unregister`
  ([mcp-server §6.2.29–31](mcp-server.md#6229-lake_tables_register)) over the same
  application service, so validation, the duplicate refusal and the pool invalidation are
  identical on both surfaces.
- **UI**: a LAKE datasource's detail page shows the registry as a READ-ONLY namespace tree
  with each table's format and partition column. Registration stays REST/MCP — authoring is
  agent-first by design.

Every successful registry write **evicts the datasource's connection pool and publishes the
§5.7 invalidation** (Redis channel `dp:datasource-invalidated`): every instance rebuilds the
pool on the next lease — so a table registered on instance A is visible on instance B's next
execution — and registry-backed introspection (§8C.3) catches up within its 60 s cache TTL.

### 8C.2 A view per registered table, built at connect — and isolated per table

("Built at connect" means at the generation's connect — once per pool build, not once per
physical connection, since 152.) A raw open on `jdbc:duckdb:` / `jdbc:duckdb::memory:` is its
OWN in-memory DuckDB instance (verified 2026-09-07 against duckdb_jdbc 1.5.5.1: objects created on one connection are
invisible to a second, while both are open). Since 152 (#128) a LAKE pool generation opens
exactly ONE such instance and every physical connection HikariCP creates is the driver's
`duplicate()` of the generation's retained owner (§5.2): the catalog/schema/view set is built
ONCE, on the owner, and shared by every connection of that generation. Isolation across
datasources — and across a retiring generation and its replacement — is the generation's:
each has its own instance, and the anonymous URL has no name for two to collide on. The one
per-connection statement is the search path (below), which the engine keeps per session.

**Per-table isolation (109 §A).** The views do NOT ride HikariCP's `connectionInitSql` — one
string, no try/catch, so a single failing `CREATE VIEW` (a bad prefix, a wrong format, a
file that is not Parquet) used to fail the whole pool build and make EVERY registered table
unreachable. Instead the generation's initializer (`LakeInstanceInitializer`, run on the
owner before Hikari opens its first connection) applies the adapter's own `connectionInit`
statements (§4.2A) and the shared prelude (extension loads, ATTACHes, schema creations)
STRICTLY — a failure there is a datasource fault and fails the pool build as before — and
then each table's view **independently**: a failing view is caught, recorded on the table's
registry row (`last_error` / `last_error_at`, bounded to 2000 characters) and **skipped**,
and the build succeeds with the surviving views. The same isolation covers the SQL-emission
boundary's own refusals (an unmappable 3+-segment namespace, a location that fails the
grammar, an unknown format): the refusal is captured per table and recorded, never thrown
into the pool build — with ONE exception (158, #129): when EVERY registered table is
emission-refused there is nothing to isolate, no schema exists and no view would serve, so
the pool factory records each refusal on its registry row and refuses the build with
`datasource.validation.lake_no_healthy_tables` (400), the message naming every table and its
reason. (Pre-158 that registry built a pool whose search-path postlude named a schema that
was never created, so the first physical connection failed with the engine's parser/catalog
error — the all-tables-down outcome, without the reason.) Recording is otherwise **transition-only** — the initializer compares against the
state the pool was built with, so an unchanged outcome writes nothing; a success after a
failure CLEARS the row's `last_error`. A recorder that itself fails (the registry write) is
logged and never fails the build. Because the statements run once per generation, no
`CREATE OR REPLACE VIEW` and no global `SET` ever runs beside an active reader on routine
connection creation; a registry change reaches readers through a NEW generation (§5.2's
retire-and-rebuild), which is the supported refresh boundary — there is no cache TTL and no
promise of automatic remote-object freshness inside a generation.

**The broken table at query time.** A node whose rendered SQL references a table with a
recorded `last_error` fails at the CONNECT phase with the catalogued
`datasource.lake.table_unavailable` (502), `details` carrying `table` and `last_error` —
the recorded reason — instead of the engine's raw "table not found". The detail page's
registry tree and `GET …/lake-tables` show the broken table with its recorded error (a
`view failed` badge carrying the text on hover).

The **namespace mapping** follows DuckDB's exact three-level object space
(`catalog.schema.object`; its parser refuses a deeper `CREATE SCHEMA` outright):

- **two segments** `["nyc", "mobility"]` — the head becomes an in-memory ATTACHed catalog
  (`ATTACH IF NOT EXISTS ':memory:' AS "nyc"`, the one writable catalog a view needs to live
  in) and the rest a schema inside it.
- **one segment** `["nyc"]` — a schema in the connection's default catalog; no ATTACH.
- **three or more** — recorded as the table's `last_error` (the
  `datasource.validation.lake_namespace_invalid` message) and its view skipped: the engine
  cannot name the place, and flattening would alias two different registry namespaces onto
  one schema.

Then one view per registered row:

```sql
CREATE OR REPLACE VIEW "nyc"."mobility"."hvfhv_trips" AS
SELECT * FROM read_parquet('s3://bucket/hvfhv_trips/pickup_date=*/part-*.parquet', hive_partitioning = true);
-- format = iceberg instead:
CREATE OR REPLACE VIEW "nyc"."mobility"."trips_iceberg" AS
SELECT * FROM iceberg_scan('s3://bucket/iceberg/trips/metadata/00002-….metadata.json');
```

`hive_partitioning = true` is emitted UNCONDITIONALLY for Parquet: it is harmless on a
non-partitioned layout (a plain file reads normally), and making it conditional on
`partition_column` would let a registered-but-wrong partition column silently disable pruning
for a table that IS partitioned. The engine's partition pruning then applies to the
underlying `read_parquet` scan unchanged — a predicate on the partition column reads only the
partitions it names.

**The search-path rule — when bare table names resolve.** When ALL of the datasource's
registered tables share EXACTLY ONE distinct namespace, the last statement is
`SET search_path = '<catalog>.<schema>'` (verified to resolve bare table names on duckdb_jdbc
1.5.6.0, re-probed 2026-11-13; the catalog-qualified spelling cannot drift into a same-named schema elsewhere) —
provided at least one table in that namespace is emission-healthy (158, #129): the prelude
creates no schema for an all-refused namespace, so a search path naming one would fail every
physical connection, and the count of namespaces still reads ALL registered rows, so a broken
table's namespace never silently changes what bare names mean.
**This is the documented choice, and the demo uses it**: the `sample-lake` datasource's four
tables all live in `[nyc, mobility]`, so templates read `FROM hvfhv_zone_day` bare. With ZERO
or MULTIPLE distinct namespaces nothing is set — there is no defensible default — and queries
must use the fully qualified `catalog.schema.table` form.

### 8C.3 Introspection reads the registry, not JDBC metadata

For a LAKE datasource the §7A operations are served from dp-catalog (round 089 §C), with no
new wire fields — 087's `namespace` carries everything:

- **schemas** = the registry's distinct namespaces.
- **tables** = the registry's rows, each reported as JDBC type `VIEW` (what the engine made
  it — §8C.2) with its `format` in `remarks`.
- **columns** = a zero-row `SELECT * FROM <view> LIMIT 0` read through `ResultSetMetaData`
  and mapped by the adapter's DuckDB mapper exactly like a JDBC `getColumns` row — nested
  LIST/STRUCT/MAP arrive as STRING with the mapper's warning. (`DESCRIBE SELECT …` reports
  the same schema as STRINGS, so the mapper's DECIMAL precision/scale inputs would have to be
  re-parsed; the structured read is the faithful one.) With MULTIPLE registered namespaces an
  unfiltered columns read cannot pick one and fails with the §7A current-schema-unknown rule
  — pass the table's `namespace`, the same recovery as the JDBC path.

All three are cached per datasource for the §6.3 60 s TTL; on S3 the zero-row columns scan is
a footer read over the network, which is what the cache is for.

### 8C.4 Engine limits — compute is on the app's box

Every lake pool generation gets the engine limits as `SET` statements, applied ONCE on the
instance every pooled connection shares (152, §5.2) — they are ONE budget for the pool, not
one per connection, and the pool size does not multiply them
([configuration.md §3.24](configuration.md#324-lake-datasource-engine-limits-dp-lake)
is the operator paragraph): `dialect.memory_limit` (default **25 % of the container's memory
as the cgroup-aware JVM reports it**, floored at 64 MiB and hard-capped at 4 GiB — an
explicit value is the operator's own number and is not capped), `dialect.threads`,
`dialect.temp_directory` (explicit, or for an anonymous in-memory URL a unique absolute
`datapipelines-lake-<UUID>` path under the JVM temporary directory; named/file URLs retain
the engine setting when unset), and `preserve_insertion_order = false` ALWAYS —
insertion order costs memory and temp-file discipline the engine would otherwise spend on a
guarantee a read-only lake never asks for. DuckDB shares the box with the JVM, which is what
the default's cap exists for. The existing row cap and `node-query-timeout-seconds` apply
unchanged. Concurrent queries on one lake share that one budget: an over-budget query fails
with the engine's out-of-memory error on its own connection while its siblings keep working,
and a host running N lake datasources holds N such budgets (plus, briefly, a retiring
generation's while it drains). The default spill path survives physical connection replacement,
is isolated between independent in-memory generations, and is created and removed by DuckDB
on spill and normal instance shutdown respectively. The JVM temporary directory must be writable
and disk-backed; explicit overrides, crash cleanup, and sizing are described in configuration §3.24.

### 8C.5 Extensions, bundled in the image

A `LAKE` datasource whose data is on S3 needs DuckDB's `httpfs` and `aws` extensions, and the
Iceberg catalog kinds additionally need `iceberg` (which requires `avro`). Where the binaries
come from is the operator key `datapipelines.duckdb.extension-directory`
([configuration.md §3.25](configuration.md#325-duckdb-extension-directory-dp-lake)):

- **Set — the shipped image**: the published image bundles the four extensions for DuckDB
  core **v2.0.1** under `/opt/duckdb/extensions/v2.0.1/<platform>/` (+161 MB uncompressed),
  the `<platform>` following the image build's architecture (`linux_amd64` or `linux_arm64`
  via the Dockerfile's `TARGETARCH` mapping), and
  exports the variable from the Dockerfile. Every lake connection then runs
  `SET extension_directory` plus BARE `LOAD`s and **never an `INSTALL`** — in DuckDB v1.5.6
  `LOAD` strictly loads already-present files (no download code path runs at all, re-probed 2026-11-13 on v1.5.6 and first measured in
  the 089 §7.3 spike with `--network none`), so **a hardened dp-lake deployment needs no
  egress to `extensions.duckdb.org` at all**.
- **Unset**: the explicit `INSTALL`+`LOAD` pairs developer machines rely on — which requires
  egress to DuckDB's extension repository at connect time.

Independently of the declared `catalog.kind`, the view seam (§8C.2) loads the `iceberg`
extension **whenever the registry holds an iceberg-format table**, in either mode — a bare
`LOAD avro` then `LOAD iceberg` against the bundled directory, or `INSTALL iceberg` (which
pulls `avro` in as a dependency over the network) without one. `catalog.kind: s3` loads only
`httpfs`+`aws` on its own, and an Iceberg view would otherwise be the table that fails at
connect. Parquet-only registries load nothing extra: an extension nothing will call is
surface for nothing.

### 8C.6 Credentials and addressing

The S3 credential comes from the datasource's §3.4 credential, never from `properties.*`:

- **`credential.kind: none`** — the engine's `credential_chain` provider (IAM role,
  environment, shared config/profile). The self-hosted answer, with nothing to encrypt or
  rotate.
- **`credential.kind: password`** — an explicit key pair: the access key id as `username`,
  the secret as the stored credential, emitted as `KEY_ID`/`SECRET` in the connect-time
  `CREATE OR REPLACE SECRET`.
- **A PUBLIC bucket declares `dialect.unsigned: "true"`** and gets **no S3 secret at all** —
  the engine's reads go unsigned. This is not optional decoration: `credential_chain`
  VALIDATES at create time, so on a credentials-free box the `CREATE SECRET` fails and takes
  the pool down with it (found by the 089 live gate). `unsigned` beats every credential
  kind; the demo's `sample-lake` sets it.

`dialect.region` sets the secret's region; `dialect.endpoint` (host[:port], no scheme) points
at an S3-compatible store — MinIO, on-prem — and a declared endpoint always emits
`USE_SSL false` (MinIO and most on-prem S3 endpoints are plain HTTP; a declared endpoint is a
deliberate non-AWS target, so TLS is not assumed for it); `dialect.url_style` is `path` or
`vhost` for those endpoints. `dialect.catalog.kind` accepts
`s3` (what the demo and this round's suites use) and — accepted by the adapter since 087 —
`glue` | `s3_tables` | `rest`, which the registry does NOT read (§8C.8).

### 8C.7 The Iceberg location rule — register the metadata FILE

Measured 2026-09-08 against duckdb_jdbc 1.5.5.1 (the 089 §F MinIO suite): DuckDB resolves an
`iceberg_scan` location through `version-hint.text` by CONSTRUCTING `v<n>.metadata.json` /
`<n>.metadata.json` filenames, which never match the Iceberg spec's
`%05d-<uuid>.metadata.json` names pyiceberg actually writes — so scanning a table by its
**root** (the directory holding `metadata/`) fails, and only the explicit metadata file
scans. **Register the table's CURRENT metadata FILE as `location`**
(`s3://bucket/table/metadata/00042-<uuid>.metadata.json`). This contradicts the design
record's "the table root holding `metadata/`" — the tree won. The corollary for an Iceberg
table that still receives commits: every commit writes a new metadata file, so the registry
row must be re-registered to follow the table.

### 8C.8 Not in this round

- **External catalogs as a registry source.** `catalog.kind glue | s3_tables | rest` is
  accepted by the adapter (087) but dp-catalog does not read AWS Glue, S3 Tables or a REST
  catalog — a LAKE datasource's tables are exactly the registered rows (§8C.1). External
  catalogs remain a later, optional source.
- **Writes to the lake.** dp-lake is a read connector; there is no write path to the object
  store.
- **Scheduler, dashboards — general features.** A LAKE-backed pipeline is scheduled like any
  pipeline ([Scheduler §1](scheduler.md)) and is a dashboard source like any pipeline
  ([Dashboards §1 and §4.3](dashboards.md)): the same source rules apply, with SQL output
  columns judged against the release's record, never the live schema. Nothing LAKE-specific
  is withheld for either feature.
- **Nested types.** LIST/STRUCT/MAP columns introspect as STRING with the mapper's warning
  (§8C.3); they are queryable in SQL but not type-mapped.
- **Athena / Glue as engines.** Out by thesis — paid services; DuckDB on the app's box is the
  engine.

### 8C.9 Which versions read which table — the lake reference index

#778 (dp-lake design record §7): every RELEASED pipeline and parameter-set version is scanned
for the lake tables it reads, and the answer is stored (metadata-db §4.41
`lake_reference_scans`, §4.42 `lake_table_references`). The scan runs in the SAME transaction
as the release or import that made the version RELEASED, so a failed scan rolls the write back.
On boot, a backfill scans each released version that has no row, or a row from an older scanner.

- **A site** is a pipeline node whose `source` is a LAKE datasource, or a parameter-set
  selector whose `source.datasource` is LAKE. Each one is rendered the way the editor renders
  it: the §12.6 sample values over the deployment's org and platform values, and for a selector the
  same values plus a type sample per parent. A key another node of the pipeline writes is rendered
  from its §12.6 sample (never the deployment's value), so such a node is indexed and never blocks
  the release.
  The rendered SQL is then handed to the engine's OWN parser (`json_serialize_sql`, on a
  parse-only in-memory connection with `enable_external_access = false`). Regex never decides
  what a table is: the parser sees CTE names, quoted identifiers, comments and table functions
  correctly where a pattern does not.
- **Resolution** follows the LAKE connection's view naming (§8C.2): `a.b.t` is namespace
  `[a, b]`, and in the default catalog it is `[b]`; `s.t` is `[s]`. A bare `t` resolves only
  when the datasource's registry holds exactly ONE namespace. CTE names, system catalogs and
  schemas, and the engine's internal views are not table positions. The default catalog is the
  site's DATASOURCE's, read from its URL without opening a connection: `memory` for the
  anonymous URL and for `:memory:<label>` / `memory:<label>`, and for a file the name DuckDB
  gives it (the last path segment up to its first `.`, so `/data/shop.db` is `shop`; a file
  named `main`, `temp` or `system`, in any case, gains `_db` and keeps its case: `main_db`, `Main_db`). When the catalog cannot
  be read (the datasource is gone, or its URL is another form, such as `md:`), a name written
  with a catalog is recorded unresolved and gets no availability check; one- and two-part names
  resolve as above. Only a later scan corrects it: a new release, or the next scanner version.
- **The status is honest about its reach.** `exact` means the body's output depends on no
  value: literal text, comments, and directives that print nothing (an `<#assign>`, or a macro
  definition that is never called), with no library imported. `partial` covers everything else:
  a `${…}` interpolation, an `<#if>` or `<#switch>`, a `<#list>`, an `<#include>`, a macro call,
  an imported library, any other directive, or a body the classifier cannot parse. In those
  cases one sample render may not show every table the body can produce. The rule is
  deliberately conservative, so an `<#if>` around a WHERE clause is `partial` too.
  `unscannable` means the site could not be rendered or parsed. Each reason names the construct
  and the site, never the rendered SQL. That SQL may embed sample values, so it is neither stored
  nor logged.
- **Who reads it.** A promotion receiver refuses a batch that reads a table its own registry
  does not hold ([Versioning §10.5](versioning.md#105-datasource-pre-validation),
  `pipeline.promotion.lake_table_unavailable`), and, since #791, a BARE name its registry
  cannot resolve (no namespace or several: state `unresolved`). It admits what the index cannot
  see, a partial branch, an unscannable site or an unresolved name that writes a catalog and a
  schema, and leaves those to the runtime gate `datasource.lake.table_unavailable` (§8C.2). A
  promotion SENDER reads its own rows of the versions a batch carries and sends their resolved
  identities (`lake_references`); the receiver compares them with its own rows and reports a
  position resolved to a different table (`lake_warnings`), without refusing. Since #792 the
  SENDER also reads its rows of every planned release before the first push and asks the target
  about each name as written (rest-api §18.3); the target answers from its own registry, with the
  same resolver and decision as its per-step check, and a name it cannot serve refuses the press
  before anything is sent. The by-table lookup (datasource, namespace,
  table) is the read dp-lake's table lifecycle uses next.

### 8C.10 The managed lake datasource

Managed lake tables (tables DP defines and writes, [Lake §9](lake.md#9-reads)) are read through ONE datasource that DP creates itself: the **managed lake datasource** (#818, design record §6, §10). It is an ordinary `LAKE` datasource in every respect §8C.1–§8C.9 describe. The differences are listed here.

- **Configuration is its only source.** When `datapipelines.lake.enabled=true`, boot creates the row (named `datapipelines.lake.name`, default `lake`; dialect `LAKE`; URL `jdbc:duckdb::memory:`; read-only; an instance datasource, no owner workspace). On each later boot it rewrites the row if configuration has changed. An unchanged boot writes nothing. The row carries `properties.dialect.managed = "true"`, the store's addressing (region, endpoint, URL style) and the reader memory limit. A REST `PUT` or `DELETE` of it is refused with `datasource.managed` (409), and the UI's edit form refuses it too. A name already held by another datasource, live or soft-deleted, refuses the boot with `lake.boot.datasource_name_taken`; rename that datasource or choose another `datapipelines.lake.name`. The managed row is written before bootstrap registration runs (§8A), so a bootstrap entry with the same name is skipped as already present, and its credential is never probed or written (`datasource.bootstrap_managed_name`).
- **Its credential.** The reader pair (`storage.reader-access-key` / `reader-secret-key`), when both are set, is the row's stored credential. Otherwise the writer pair is, and with neither the instance's credential chain is used. The credential is encrypted like every other datasource credential (§7). It never enters `properties.dialect`, a log line or an event. The reader pair is read-only by **operator contract** ([Configuration §3.36](configuration.md#336-managed-lake-dp-lake-785)): DP cannot verify what the pair is allowed to do.
- **Every workspace sees it, and the server holds the grant (#823).** Boot grants it to every workspace. A workspace created later is granted in the same transaction that creates it, as the server's system actor, so it can use the lake from its first request: if the grant cannot be written the workspace is not created, and the creation is audited only after the grant. The freshness tick remains the repair path: it grants any workspace that lacks the grant (one that predates the lake, one created while the lake was disabled, or one whose grant row was deleted from the database) within one tick. A repair writes no `datasource.granted` audit row, because the server, not a person, made it; neither does the creation-time grant. A revoke of this grant is refused, because the tick would undo it and the workspace would be without its lake until then: the REST `DELETE /api/v1/datasources/{name}/grants/{workspace}` and the UI's revoke answer `datasource.managed` (409) whether or not the workspace holds the grant, nothing is deleted and no `datasource.revoked` row is written, and the grants dialog shows "granted by the server" instead of a Revoke button. The shipped `demo` workspace is not created through that path — its seeder (§8A.1) creates it at first boot — and receives the grant during startup, before the first freshness tick (#881): the managed row is registered, and granted to every workspace that exists then, while the application's beans are created, before the seeder runs; the seeder then grants `demo` every instance datasource, the managed lake among them, as the system actor and with no `datasource.granted` row. A `demo` created while the lake was disabled is granted by the boot that enables it. Granting it by hand stays idempotent. No new permission: the refusal is a property of the datasource, so every role gets the same answer. Its tables are the managed tables. Registry rows for tables defined before the datasource existed are written at boot.
- **Its views read the catalog.** A generation's view for a managed table reads the metadata location in the Iceberg catalog row (`iceberg_tables`) at build time, never the registry's copy. A table that is archived or purged, has no catalog row, has no lifecycle row, or belongs to a disabled lake (`datapipelines.lake.enabled=false`) gets no view. Each omission logs `lake.table_unavailable_omitted` ([Observability §3.4C](observability.md#34c-the-lake-instance-events-152)). A node that reads such a table is refused before a connection is leased, with `lake.table.unavailable` (409) naming the table and the reason. The refusal is judged against the generation the lease comes from: the executor resolves the pool, asks that generation's snapshot, then leases from the same pool, and no catalog is read at CONNECT. So a table archived after the generation was built keeps being served until the generation is replaced, a table restored after it was built stays refused until then, and a catalog outage refuses nothing a live generation serves. A deprecated table keeps its view, and its notice appears in the table listing's remarks (`iceberg; deprecated: …`).
- **A generation is bounded in age.** The statement-free `dp-reaper` pass retires a managed generation past its age bound, even with no borrower, and hands close to `dp-pool-close`. The reaper delay is 7 s. The five-term boot rule is age + 2 × reaper delay + managed retire ceiling (§5.2, #824) + freshness tick ≤ protection window / 24 ([Lake §9](lake.md#9-reads)). This bounds staleness. A reader's termination is unbounded on a trickling store, so snapshot safety uses reader leases instead: pin before publication, heartbeat on `dp-reader-lease` while any physical handle remains, release only after confirmed closure. A failed pin is `lake.unavailable`; a lost heartbeat retires the generation and logs `lake.reader_lease_lost`. The pin deadline is the build instant plus the protection window. The HTTP SETs remain locked hygiene for silent stores; their values are unchanged. P6 must honour live pins in both snapshot expiry and orphan removal; a metadata outage lasting TTL can lose a live reader's pin and cause a missing-file error ([Lake §9](lake.md#9-reads)).
- **Freshness.** New data is visible to the next query on this server and within a minute on others. After a committed display-projection repair, the local callback and peer subscribers (`cause=projection_repair`, §5.7) compare any live managed generation against a fresh read-only `REPEATABLE READ` metadata snapshot (1 s total caller wait on one lifecycle-owned worker with immediate mandatory fallback if occupied). When the live generation already matches the current datasource configuration, credentials (compared encrypted by content), policy allowance, external registrations, authoritative catalog snapshot, lifecycle and lake-enabled state, duplicate rotation is suppressed and that generation's recorded row version advances to the verified `updated_at`; any mismatch, unavailable baseline, timeout, saturation or read failure retires mandatorily even at `reads.max-retired-generations`. A peer also catches up on its next freshness tick, which remains the only retirement path that defers at the retired-generation cap.
- **No generation from an unverified read.** When the catalog read that builds a new generation fails, no generation is built, and the lease fails with `lake.unavailable` (503). A live generation keeps serving until its age bound. A failed tick read logs `lake.freshness_read_failed` (with its SQLState) and changes nothing. A generation's build reads the catalog once, and that one read is both its views and its availability; a managed table's view never falls back to the registry row's `location`.
- **The tick's statements are bounded.** The freshness tick runs on the shared scheduler thread, so each of its two steps, when queued behind a held lock, ends within 5 s. The catalog read per live generation carries its own 5 s statement timeout. The grant repair takes the datasource's writer lock first (its prerequisite key, then each lacking workspace's row; #841) and then makes its one grant `INSERT`, in one transaction under ONE 5 s budget that every wait in it shares: a wait at a lock another writer holds ends as a busy refusal (SQLState `55P03`), a statement that outlives what is left of the budget is cancelled (`57014`), and the transaction rolls back with nothing granted, the next tick repairing it. So a server whose repair queues behind another server's held grant delays its other jobs by at most 5 s for that step, never a bound for the key and another for the `INSERT` (#841 R4). Every statement of the repair, the lock's included, also carries the 10 s socket bound. The boot-time system actor is reused rather than provisioned per tick. A step that fails is one `lake.freshness_tick_failed` WARN; the tick's next step, the next tick and the other scheduled jobs still run. The catalog read a lease's build makes runs on the request's thread and carries its own 5 s statement timeout too (a code constant, `MANAGED_BUILD_READ_TIMEOUT_SECONDS`, not a key; #833). Under a held lock on the catalog tables the read is cancelled (SQLState `57014`) and that build fails `lake.unavailable` as any failed catalog read does, so a lease that needs a new generation waits at most that bound; a live generation's leases keep serving. The listings' managed enrichment chooses its bound at each call (#867). Outside a metadata transaction (the introspection and stats listings) it reads through its own bounded template: the same 5 s statement timeout and a 10 s socket read bound (the statement bound + 5 s, #837). Against a server that never answers, the read ends when the driver's cancel attempt gives up: 5 s + the driver's 10 s `cancelSignalTimeout`, about 15 s in all (measured 15.0 s against a paused metadata database). The pool discards that connection, and the next borrower gets the pool's own timeout back. Inside a metadata transaction (a release's, an import's and a promotion's: the lake reference scan, the backfill, the promotion check) it reads on the shared, unbounded template on the transaction's own connection. It inherits that transaction's policy: a bounded read's socket bound would stay on the transaction's connection until the transaction ends and cut the transaction's later, longer statements (#833 merge review). The choice follows whether a connection is bound for the metadata DataSource on the calling thread, so a scope that already holds one runs the read on it unbounded. Only the managed enrichment carries this bound. The listing's first read of the registry rows, and the rest of the caller's work, are separate, so a listing request as a whole has no wall-clock bound from this. These are code constants, not keys.
- **Locked down after its views.** Once the views are created, each managed instance turns off local file access and locks its configuration, and this holds on every connection of the generation. A query cannot read or write a local file, attach a database, or undo the lock. The engine limits of §8C.4 apply, with `datapipelines.lake.reads.memory-limit` (default `512MB`) as the instance's memory limit. With local files off, the instance cannot spill, so a query that needs more memory fails.
- **Its object-store traffic leaves through the egress proxy (#845).** With `datapipelines.lake.reads.egress-proxy` set (compose and the Helm chart set it), the row carries `properties.dialect.egress_proxy = "<host:port>"` and every generation runs `SET http_proxy` on the generation's retained owner connection (§5.2), in this order (#1321). First the adapter's setup without the proxy: `httpfs` and `aws` are loaded for a `catalog.kind` (an Iceberg kind adds `avro` before `iceberg`), implicit AWS credentials are disabled, new extension repositories are forbidden, then the secret, the attachments, the engine limits and the HTTP request bounds are prepared. Then the plan's prelude: `avro` and `iceberg` when the registry holds Iceberg tables, then the required catalog attachments and schemas. In both halves, with `datapipelines.duckdb.extension-directory` set these are local `LOAD`s; with it unset, `INSTALL` plus `LOAD` can fetch a missing extension directly from `extensions.duckdb.org` (§8C.5). The shipped proxy is store-only — it forwards to the configured store and refuses that host — so extension setup finishes before the proxy is set. `SET http_proxy` runs after the prelude and before the first view; a failed `SET` aborts the build before any view has read the store, and the per-table views that follow use the proxy. Before the lockdown the CA warm-up strictly clears the proxy (`SET http_proxy = ''`) for its tolerated loopback HTTPS read and restores the exact proxy setting in `finally`; a failed clear or restore fails the build. Last, strictly, the lockdown: one read of `duckdb_secrets()`, `LocalFileSystem` disabled and `lock_configuration = true`, which then refuses `SET`, `SET SESSION`, `SET GLOBAL` and `RESET` of it and of the proxy credentials. The key is accepted only on this row (`managed: true` with a `catalog.kind`) and only as `host:port`; any other datasource, or another shape, is refused with `datasource.validation.properties_invalid`, and `properties.jdbc.http_proxy*` is refused on every `DUCKDB` and `LAKE` datasource (§5.6). The proxy cuts each object-store connection at `datapipelines.lake.reads.egress-max-age-seconds`, so a store that trickles above curl's low-speed limit cannot hold a reader forever; httpfs retries a cut, so such a reader ends by (`http_retries` + 1) × max-age + slack (one derivation, `LakeHttpBounds.egressReaderEndByMillis`; [Lake §9](lake.md#9-reads)). A hygiene bound, not a safety premise (reader pins are), and a temporary accommodation until [duckdb-httpfs#519](https://github.com/duckdb/duckdb-httpfs/issues/519) lands ([Lake §9](lake.md#9-reads)). Adding or removing the key changes the row, so the first boot after an upgrade that sets it rewrites the row and builds a new generation.

---

## 9. Validation Rules

Every rule below runs on **create and update**, before the row is written (§2 principle 7; [Pipeline Contract §2](pipeline-contract.md#2-design-principles)). All failures are collected, not short-circuited (§6.1 `ValidationResult`). HTTP mappings live in the central catalog, [Pipeline Contract §13.8](pipeline-contract.md#138-datasource).

| Code | Check |
|---|---|
| `datasource.validation.name_invalid` | `name` matches `[a-z0-9_-]+`, length 1–63 |
| `datasource.validation.dialect_invalid` | `dialect` is a value of the [Type System §5](type-system.md#5-source-to-canonical-mapping-tables) dialect set |
| `datasource.validation.jdbc_url_malformed` | URL parses, matches the dialect's expected pattern (`DialectAdapter.validateJdbcUrl`), and carries no server-managed, refused (§5.6), or credential key in its query/property segment. Since 186 the row also covers the in-process FORM rules: an unknown sub-name form (H2's `zip:`/`nio:`/`async:` family, SQLite's `:resource:`, DuckDB's `md:`) is refused fail-closed, and a file-backed path must resolve under a declared [`datapipelines.datasources.file-roots`](configuration.md#326-datasource-pools) root — raw-text escape shapes (`..` segments, a leading `~`, URL-encoded separators, a relative path) are refused before any normalization is trusted, the parent directory must exist, and an empty roots list refuses every file-backed registration. Since 186b the H2/SQLite prefixes are matched case-sensitively exactly as the drivers read them, so a mixed-case `TCP:`/`MEM:`/`FILE:` prefix is the same refused unknown form (the driver would otherwise open it as a literal file under the process's working directory) |
| `datasource.validation.jdbc_url_scheme_invalid` | URL begins with `jdbc:{dialect}:` |
| `datasource.validation.password_missing` | The credential SECRET is required on create, for every `credential.kind` but `none` — and on an UPDATE that changes the kind, since keeping the stored secret would relabel it (§3.4). The code keeps its pre-087 spelling — the catalog ([Pipeline Contract §13.8](pipeline-contract.md#138-datasource)) is the authority for concrete codes and this rule did not gain one; its meaning is widened, not moved. |
| `datasource.validation.properties_invalid` | The **test pool build** (§5.4) succeeded: `properties.hikari.*` names/values are accepted by `HikariConfig`, `properties.jdbc.*` is a flat string map, no server-managed key (`jdbcUrl`, `username`, `password`, `driverClassName`, `dataSourceClassName`, `poolName`, `exceptionOverrideClassName`, …) is present under `hikari`, no refused key (§5.6) or server-managed/credential key is present under `jdbc`, and `properties` contains no namespace other than `hikari` / `jdbc`; and `introspection_include_schemas`, when present, lists exact schema names over the legal-identifier alphabet of the supported dialects — letters, digits, `_`, `$`, `#`, lowercase (entries outside the alphabet are rejected; §3.3). Also the §3.4 credential-shape rules: `credential.kind` is one this dialect's driver accepts, `username` is present exactly when the kind allows it, and `secret` is absent for `kind: none`; and a payload carrying both `credential` and the legacy `username`/`password` pair. The offending field and the underlying Hikari/driver message are returned in `details`. |
| `datasource.validation.query_timeout_invalid` | `query_timeout_seconds`, when present, is an integer ≥ 1 |
| `datasource.validation.metadata_target_forbidden` | The datasource does not reach the application's own metadata database and does not sign in as one of its logins (§5.10, #1236) |
| `datasource.validation.duplicate_name` | Create with a name that already exists. `name` is the PRIMARY KEY ([Metadata DB §4.10](metadata-db.md#410-datasources)), so uniqueness is GLOBAL including soft-deleted rows — a deleted datasource's name is not reusable until hard-deleted (corrected 2026-08-08: pipelines reference datasources by name, so silent reuse would repoint history; consistent with pipeline `duplicate_name`). No reactivate-on-recreate path in v1. |
| `datasource.driver_not_loaded` | The JDBC driver class for `dialect` is on the classpath (§10.3) |

`datasource.driver_not_loaded` is deliberately **not** in the `datasource.validation.*` namespace: it reports a deployment/packaging state (a missing driver JAR), not a defect in the submitted entity — the same payload becomes valid after the operator rebuilds with the right profile. The code is canonical in [Enums §16](enums.md#16-error-code-domains-prefix-catalog) / [Pipeline Contract §13.8](pipeline-contract.md#138-datasource).

`datasource.in_use` (delete blocked by referencing pipelines, §6.2) is a lifecycle error rather than a save-time rule, and is likewise catalogued in §13.8.

`DP_H2_RESTRICTED` bounds ONE thing: the SQL the app runs inside that one H2 file on an author's behalf (#204). It does not bound what the owner-password holder — the application itself — can do to the file, nor a process that opens the file with its own H2; against those the boundary is the file system, and the file system's answer is the declared roots ([`datapipelines.datasources.file-roots`](configuration.md#326-datasource-pools)): what the deployment declares is what the product will open.

---

## 10. JDBC Driver Packaging

### 10.1 The licensing problem

Some JDBC drivers have licenses that complicate redistribution in an OSS project:
- **Oracle ojdbc** — OTN license; redistributable on Maven Central but license terms bind the distributor.
- **MySQL Connector/J** — GPL-2.0 with FOSS exception; depends on the project's license compatibility.

### 10.2 Strategy

**Default distribution (clean licenses only):**
- Postgres, MSSQL, H2, DuckDB, SQLite ship in the default build.
- Default deployment can connect to PG, MSSQL, MySQL (if user supplies driver), H2, DuckDB, SQLite out of the box.

**Optional Gradle profile `-Poracle`** adds the Oracle driver as a dependency:
- Operator builds with `./gradlew -Poracle build` to include.
- Or: deploy-time, drop the JAR into `lib/` (Spring Boot's loader picks it up).

**Optional Gradle profile `-Pmysql`** does the same for MySQL Connector/J.

For self-hosted deployments where the operator has accepted the relevant licenses, both options work. Default build stays clean.

### 10.3 Driver class lookup

```kotlin
object JdbcDrivers {
    private val drivers = mapOf(
        Dialect.POSTGRES to "org.postgresql.Driver",
        Dialect.ORACLE   to "oracle.jdbc.OracleDriver",
        Dialect.MSSQL    to "com.microsoft.sqlserver.jdbc.SQLServerDriver",
        Dialect.MYSQL    to "com.mysql.cj.jdbc.Driver",
        Dialect.H2       to "org.h2.Driver",
        Dialect.DUCKDB   to "org.duckdb.DuckDBDriver",
        Dialect.SQLITE   to "org.sqlite.JDBC"
    )

    fun classNameFor(dialect: Dialect): String =
        drivers[dialect] ?: error("No driver mapped for dialect $dialect")

    fun isAvailable(dialect: Dialect): Boolean = try {
        Class.forName(classNameFor(dialect)); true
    } catch (e: ClassNotFoundException) {
        false
    }
}
```

At datasource create/update time, validation calls `isAvailable(dialect)` and rejects with **`datasource.driver_not_loaded`** if the driver JAR is missing. This check runs *before* the test pool build (§5.4) — a missing driver would otherwise surface as a confusing `properties_invalid`.

---

## 11. CRUD Operations

Wire contracts (envelopes, status codes, examples) live in [REST API §9](rest-api.md#9-datasource-endpoints); required scopes live in the [Auth §7.6 scope matrix](auth.md#76-operation-matrix--the-permission-catalog-authoritative) (read = `read`, test = `author`, create/update/delete = `admin`). This table is the operation inventory.

| Operation | Method & Path | Notes |
|---|---|---|
| Register datasource | `POST /api/v1/datasources` | Validates (§9) + test pool build (§5.4), encrypts password, stores. |
| List datasources | `GET /api/v1/datasources?dialect={d}` | Passwords never included. |
| Get datasource | `GET /api/v1/datasources/{name}` | Password replaced with `password_set: bool`. |
| Update datasource | `PUT /api/v1/datasources/{name}` | Password optional (omit to keep existing). `name` may not change (§11.1). Drains & rebuilds pool. |
| Delete datasource | `DELETE /api/v1/datasources/{name}` | Soft delete; fails with `datasource.in_use` if referenced. |
| Test connection | `POST /api/v1/datasources/{name}/test` | Returns a `TestResult` (§6.1); HTTP 200 even when `connected: false`. |

### 11.1 Rename semantics — `name` is immutable

`name` is the primary key **and** the reference pipelines carry in their JSON (§2 principle 1). Renaming it would silently break every pipeline pointing at the old value, in every environment, with no write-time signal — so **there is no rename operation**:

- `PUT /api/v1/datasources/{name}` ignores no field silently: a body whose `name` differs from the path segment is rejected with `datasource.validation.name_invalid` (`field: "name"`, message stating immutability). Every other field, including `dialect`, `jdbc_url`, credentials, `query_timeout_seconds` and `properties`, is updatable.
- A rename is therefore **delete + create**: create the new datasource, repoint the referencing pipelines (a new pipeline version per [Pipeline Contract §14](pipeline-contract.md#14-pipeline-lifecycle-operations)), then delete the old one.
- The delete step is the guard that makes this safe: it is **blocked while any non-deleted pipeline references the name** (`datasource.in_use`, §6.2), so the old datasource cannot disappear until the repointing is complete. Order matters — create → repoint → delete.

### 11.2 Identity across delete and recreation

#874; dependency-graph record §5.1, §5.3. The name stays the datasource's key everywhere: the primary key, the three foreign keys onto it, every pipeline, template and parameter-set body, and promotion, which matches datasources across deployments by name. Beside the name, each row carries two **internal** facts (V59, [Metadata DB §4.10](metadata-db.md#410-datasources)):

- **`incarnation_id`** says which incarnation of the name the row is. Every update keeps it, and so does a soft delete (which sets `is_deleted` and advances the generation, never the incarnation). A row inserted again under the same name gets a new one when the insert omits `incarnation_id` and uses its default, even when every other column is identical. Restoring a backup that includes the stored incarnation preserves that value; the default does not replace an explicitly supplied value. It is never compared across deployments.
- **`generation`** is a protected local counter (never a digest of any credential). It starts at 1 and advances by exactly one, inside the writer's guarded section (the datasource's prerequisite key, dependency-graph record §15.1), for: a definition update through the registry's save (create starts at 1), the managed LAKE row's re-sync when the configuration changed, a credential change (`updateCredential`, the bootstrap credential re-sync), a soft delete, and a grant or revoke **that changed a row** (a re-grant of an existing grant, a revoke of an absent one, changes nothing and advances nothing). It does **not** advance for a connection test (§8.1/§8.1B record an observation, not a definition change), an unchanged managed re-sync, the registry-row backfill, or any read.

Neither value reaches any wire, log line, export, promotion bundle or release consent: a release that names a datasource consents to the named datasource's existence (dependency-graph record erratum (7)), so recreating a datasource under the same name keeps every release plan that names it valid. Inside the server the pair is folded into the dependency graph's internal fingerprint of the datasource node — the graph node itself shows only `name`, `display_name`, the dialect as its subtype and `readonly` — so the graph can tell a changed or recreated datasource from an unchanged one.

**No restore, no hard delete (owner ruling 2026-11-10, option (b)).** The product offers neither: a soft-deleted name stays taken (§8A.3), and a `create` under it is `datasource.validation.duplicate_name`. The incarnation distinguishes a SQL delete-and-insert that uses the default from the original row; a backup restore that retains the stored identity retains its incarnation. The "restore keeps the incarnation" half is proven at the repository level by flipping `is_deleted` back with SQL. A restore or purge action would be its own issue, with its own roles row.

---

## 12. Stability Promise

### 12.1 Frozen in v1

- Datasource entity JSON shape, including the `properties` namespaces. **Amended additively in 087**: `hikari` and `jdbc` are unchanged and stay passthrough; a third reserved namespace `dialect` joins them, TYPED and adapter-validated rather than passthrough (§4.2A). The amendment is additive in both directions — a payload with no `dialect` block behaves exactly as before, and a `dialect` block on a dialect that declares no keys is refused rather than silently ignored, so nothing that used to work stops working and nothing that used to be rejected starts being accepted.
- The legacy top-level `username`/`password` credential pair, which means `credential.kind: password` (§3.4). Additive means additive: the `credential` block joined it, it did not replace it.
- `name` immutability and its role as the pipeline-facing reference.
- The supported dialects and their identifiers (8 as of 087 — `LAKE` joined non-breakingly under §12.2's "new dialects added non-breakingly").
- The separation of pipeline-name from connection-details.
- The encryption-at-rest requirement, and the single required key source (fail-fast).
- Save-time validation including the test pool build.

### 12.2 Not frozen

- Pool implementation (HikariCP) — could swap to AGPL-licensed alternatives if license concerns arise. Note this would change the meaning of `properties.hikari.*`; a swap therefore requires a migration path, which is why the namespace is named after the pool rather than being generic.
- The exact encryption scheme (AES-256-GCM today; KMS as an additional explicit key source in v1.1 — [ROADMAP §2](ROADMAP.md#2-v11-candidates)).
- New dialects added non-breakingly.
- Which pool/driver properties are *useful* — the passthrough model means no spec change is needed to adopt new ones.

---

## 13. Implementation Notes

### 13.1 Where this lives

`datasources` Gradle module:

- `co.datapipelines.datasources.Datasource` data class
- `co.datapipelines.datasources.Dialect` enum
- `co.datapipelines.datasources.DatasourceRegistry` — service interface
- `co.datapipelines.datasources.JdbcDrivers` — driver class lookup
- `co.datapipelines.datasources.pooling.ConnectionPoolManager` — HikariCP wrapper
- `co.datapipelines.datasources.crypto.CredentialEncryptor` — AES-256-GCM
- Per-dialect: `PostgresDialectAdapter`, `OracleDialectAdapter`, etc.

### 13.2 Testing

- Unit tests per `DialectAdapter` covering `validateJdbcUrl` and `buildHikariConfig`.
- Passthrough tests: a valid `properties.hikari` entry reaches `HikariConfig` verbatim; an unknown key, a wrong-typed value, and a server-managed key each fail the test pool build with `datasource.validation.properties_invalid` and name the offending key.
- Test pool build does **not** require a reachable database (`initializationFailTimeout = -1`): saving a datasource pointing at a dead host succeeds; `POST .../test` on it returns `connected: false`.
- Pool concurrency: N coroutines calling `poolFor()` simultaneously for a cold datasource construct exactly one `HikariDataSource`.
- Query-timeout precedence: datasource `query_timeout_seconds` set → used; unset → global `node-query-timeout-seconds`.
- Immutability: `PUT` with a differing `name` is rejected; delete while referenced returns `datasource.in_use` with the pipeline list.
- Startup: a missing / malformed / wrong-length `DATAPIPELINES_DB_ENCRYPTION_KEY` fails application startup (no fallback path exists to test).
- Integration tests via Testcontainers: spin up real PG/MySQL/MSSQL/Oracle containers, register a datasource, test connection, run a query, verify type mapping matches [Type System §5](type-system.md#5-source-to-canonical-mapping-tables).
- Credential encryption tests: encrypt/decrypt round-trip, key-rotation flow, tamper detection (auth tag failure).
- Connection pool tests: lease timeout, max-pool-size enforcement, eviction on datasource delete.

---

## 14. Open Questions / Future Additions

Out of scope for v1 (v1.1 candidates are tracked in [ROADMAP §2](ROADMAP.md#2-v11-candidates)):

- **KMS integration**: AWS KMS / GCP KMS / HashiCorp Vault as an additional **explicit** master-key source (never an implicit fallback — §7.1).
- **Background health checks**: scheduled polling of datasources with UI health indicators.
- **Pool settings beyond the eight (§5).** The dialog offers the eight keys a person tunes; the rest of HikariCP stays REST-only passthrough. A dialect that wants its own pool defaults has the seam (`DialectAdapter.defaultHikariProperties`) and no shipped dialect uses it yet — an embedded engine wanting a single-connection pool is the first plausible caller.
- **A retirement view.** `datapipelines.datasource.pool.retired` / `.hard_closed` (§5.2) are counters; there is no surface that lists what is currently draining on this instance. The reaper's state is in memory and per-instance, which is the right place for it, but it means "why is this pool still open" is answered from logs today.
- **Datasource groups / failover**: pair primary + replica, fail over on connection failure.
- **Read-only enforcement**: some datasources should be read-only by contract (we never write to sources, but enforcing at the datasource level adds defense).
- **SSH tunnel / bastion host support**: for datasources reachable only via bastion. Common in enterprise.
- **`private_key` / `service_account_json` credential kinds reaching a real dialect.** The kinds are catalogued and refused by every shipped adapter (§3.4); Snowflake key-pair auth and BigQuery service accounts are what will declare them.
- **`LAKE` dialect — an object store read in place: SHIPPED.** The dialect and adapter landed in 087; round 089 added **dp-lake** (§8C): the dp-catalog registry, per-table views on connect, registry-backed introspection, engine limits, image-bundled extensions, and the `sample-lake` demo datasource reading the published `s3://datapipelines-co/sample-data/lake/<version>/` objects in place (built by [`scripts/sample-data-lake/`](../scripts/sample-data-lake/README.md) — 088). What stays future: external catalogs as a registry source (§8C.8).

---

## 15. Adding a dialect — the checklist

Every engine touches the same places, and a new one is added by walking this list top to bottom,
not by grepping for the last one. The **code inventory** below is mechanical:
`DialectChecklistDriftTest` (`modules/datasources`) lists every main Kotlin source file under
the modules tree that names three or more of the six customer engines (`POSTGRES`, `MYSQL`, `ORACLE`, `MSSQL`,
`SQLITE`, `DUCKDB`) and fails when one of them is missing here — so a new switch point cannot
appear without appearing in this section. The other tables are maintained by hand; the test
checks only that every path they name still exists.

### 15.1 Code — per-dialect switch points (mechanical)

| File | What a new dialect needs there |
|---|---|
| `modules/typesystem/src/main/kotlin/co/datapipelines/typesystem/Dialect.kt` | the enum value (a reserved name leaves the reserved list — enums.md §3) |
| `modules/typesystem/src/main/kotlin/co/datapipelines/typesystem/TypeMappers.kt` | the ingress type mapper — the tables in [Type System §5](type-system.md#5-source-to-canonical-mapping-tables), measured against the real driver first (084 §A) |
| `modules/datasources/src/main/kotlin/co/datapipelines/datasources/DialectAdapter.kt` | the contract every adapter must satisfy — a new per-dialect fact is a property HERE first (`introspectionTableTypes`, `introspectionSystemSchemas`, `namespaceShape`, …), so the compiler refuses an adapter that forgets it |
| `modules/datasources/src/main/kotlin/co/datapipelines/datasources/DialectAdapters.kt` | the adapter: JDBC URL grammar, read-only semantics, the §7A introspection properties, `test` semantics |
| `modules/datasources/src/main/kotlin/co/datapipelines/datasources/JdbcDrivers.kt` | the driver pin (also `libs.versions.toml`, the lockfiles and dependency-verification metadata, and deployment.md §3.5's driver matrix) |
| `modules/datasources/src/main/kotlin/co/datapipelines/datasources/RefusedPropertyKeys.kt` | the driver properties a customer may not set (§3.2) |
| `modules/datasources/src/main/kotlin/co/datapipelines/datasources/SqlStatementClassifier.kt` | how the dialect's statements are classified read-only vs writing (§7B/§7C probes) |
| `modules/datasources/src/main/kotlin/co/datapipelines/datasources/TableStatsPlans.kt` | the catalog-statistics plan (§7C) or an explicit `stats_source: "none"` |
| `modules/datasources/src/main/kotlin/co/datapipelines/datasources/ExplainPlanParser.kt` | the `EXPLAIN` shape the probe summarises (§7B), or an explicit "no plan" |
| `modules/datasources/src/main/kotlin/co/datapipelines/datasources/SqlProbeExceptions.kt` | the permission SQLSTATE / vendor-code table behind `datasource.table_forbidden` (§7A's third state — 123): which error means "exists, no grant" on this engine |
| `modules/datasources/src/main/kotlin/co/datapipelines/datasources/TableResolver.kt` | nothing per dialect — it reads `introspectionCatalogIsComplete` from the adapter (declare THAT on `DialectAdapter`: true when the driver's catalog lists every table regardless of grants) |
| `modules/datasources/src/main/kotlin/co/datapipelines/datasources/ReadOnlyConnectionMode.kt` | the read-only mechanism of the read-only paths (#463): an exhaustive `when` — a new dialect is a compile error until it gets a row — that is `DATABASE` only after `ReadOnlyConnectionModeIntegrationTest`/`ReadOnlyConnectionModeEmbeddedTest` measure the database refusing a write, otherwise `DECLARATIVE_ONLY`; plus its row in [DAG Executor §8.2](dag-executor.md#82-error-code-mapping)'s table (`ReadOnlyEnforcementSpecDriftTest`) |
| `modules/dag/src/main/kotlin/co/datapipelines/executor/LocalWritePlanner.kt` | the single-database transaction's eligibility allowlist (#1033): `ELIGIBLE_DIALECTS` is derived from `LocalWriteQualification` (the engines the matrix has rows for — PostgreSQL, MySQL, SQL Server, Oracle), and run admission refuses a target whose transaction row is not `qualified` (`unqualified_transactional_target`) or a write whose operation row is not (`unqualified_write_operation`). A new dialect is INELIGIBLE by absence and never enrolls until the matrix row below gives it rows |
| `modules/typesystem/src/main/kotlin/co/datapipelines/typesystem/DmlInsertQualification.kt` | whether a DML `insert` may run on the engine (#1034, [Pipeline Contract §4.4](pipeline-contract.md#44-json-structure-dml-node)): an exhaustive `when` — a new dialect is a compile error until it gets a row — that is `true` only after the pinned driver was measured to return the named key column from its generated-key cursor, with a generated and a supplied value; otherwise the insert is refused `pipeline.node.dml_insert_unqualified` before anything executes. #1036 measured MySQL and SQL Server: both stay refused, because the driver labels the key `GENERATED_KEY`/`GENERATED_KEYS` rather than the column (#1086). Oracle has no test environment (#1085) |
| `modules/datasources/src/main/kotlin/co/datapipelines/datasources/LocalWriteQualification.kt` | the qualification matrix of the single-database transaction (#1036, [DAG Executor §16.6](dag-executor.md#166-engine-qualification-1036)): an exhaustive `when` (a new dialect is a compile error until it gets a decision) giving per engine the pinned driver, server, storage, operation, key mode, the declared key type an insert row was measured with (`insertStatus`/`qualifiedKeyTypes`; a type no row covers is refused) and `qualified`/`refused`/`unavailable` status. A row becomes `qualified` only from `LocalTransactionDialectQualificationTest` evidence against a real server; `LocalWriteQualificationSpecDriftTest` holds the §16.6 table to it. An engine with no rows stays outside the transaction |
| `modules/web/src/main/kotlin/co/datapipelines/web/ui/site/SitePages.kt` | the engine list derives from `Dialect.entries`; a new dialect needs its `EngineFacts` entry and page — `SiteEngineFactsGuardTest` refuses the build without it |
| `modules/templates/src/main/kotlin/co/datapipelines/templates/DialectBindLexer.kt` | how the engine quotes and comments its SQL text, so a `:name` inside a string, a quoted name or a comment is never read as a bind (#1135: whether a parameter set's pickers bind `:end_user_id`). A dialect it does not name gets only the common rules (`'…'`, `"…"`, backticks, `--`, block comments) — add its own quoting (escapes, bracket names, dollar or `q'` quotes, line-comment marks) and a case in `ExecutableBindAnalysisTest` |

Also code, but guarded by the compiler rather than by this list: every exhaustive `when (dialect)`
(`modules/dag` `NodeRunner`, staging, the H2 mappers) goes red on a new enum value — add the branch
the compiler names, never an `else`.

### 15.2 Storage, deployment and demo

| Place | Why |
|---|---|
| `modules/app/src/main/resources/db/migration/` | the `CHECK (dialect IN (…))` constraints on `datasources` and `templates` list the dialects by name (V14, V16) — a NEW migration widens them; never edit a shipped one |
| `deploy/compose.yml` | a demo service + loader if the demo ships data on the new engine; `deploy/sample-data/` bootstrap files and `selftest.sh` |
| `docs/deployment.md` §3.5 | the JDBC driver matrix (what the image ships) |

### 15.3 Docs and the skill

| Place | What changes |
|---|---|
| `docs/datasources.md` §3 (dialect table, properties per dialect), §4 (namespace shape), §7A–§7C tables | the dialect's row in each |
| `docs/type-system.md` §5 | the mapping table |
| `docs/enums.md` | the dialect enum + reserved list |
| `docs/rest-api.md`, `docs/mcp-server.md` §6.2, `docs/metadata-db.md`, `docs/templates.md` | wherever a dialect list is spelled out — grep the enum name |
| `modules/mcp-server/src/main/resources/skill/core.md`, `modules/mcp-server/src/main/resources/skill/templates.md` | the dialect lists the agent reads — the manual is rendered at boot from these narrative resources and the catalogs (#242); the tool reference is generated from the catalog at render, so there is no file to regenerate |
| `.github/ISSUE_TEMPLATE/bug_report.yml` | the bug form's **engine dropdown** lists the eight wire names BY HAND (127) — there is no mechanical guard for a YAML file (the drift test above reaches only Kotlin under `modules/`), so a new dialect adds its wire name there or the form offers a list the API would refuse |

### 15.4 Tests that enumerate dialects

`DialectEnumSchemaTest` (MCP schema), `DialectAdaptersTest`, `DialectRefusalSetsTest`,
`TypeMappersTest`, `MappingTableReachabilityTest`, `FallbackTypeMapperTest`, `TableStatsPlanTest`,
`PoolSettingsTest`, `DatasourcesTemplateRenderTest`, `DatasourceDetailRenderTest` — each iterates
`Dialect.entries` and will exercise the new value; the per-dialect integration suites
(`SchemaIntrospector*Test`, `SqlProbe*Test`, `TableStats*IntegrationTest`, the `DialectProbe`
fixture) get their Testcontainers twin.

## Appendix A: Change Log

| Date | Version | Author | Change |
|---|---|---|---|
| 2026-12-24 | v2.99 | 834 (#834) | §5.3, *Discard*: the Hikari reference names HikariCP 7.0.2, the line Spring Boot 4.1 manages; `HikariDataSource.evictConnection` is unchanged from 6.3.3, so the discard contract is unchanged. |
| 2026-12-22 | v2.98 | #1329 — renumbered at merge after #1022's v2.97 | §8C.10, the egress-proxy bullet: a managed generation's build order as `LakeInstanceInitializer` runs it since #1321 — the adapter's and the plan's extension, catalog and schema setup before `SET http_proxy`, the proxy before the first view, the CA warm-up's strict proxy clear and restore, then the lockdown — and that an engine without the bundled extension directory fetches a missing extension directly, not through the store-only proxy. Text only; no behaviour change. |
| 2026-12-21 | v2.97 | 1022 (#1022) | §5.2 logs `lake.generation_retired` with its closed initiating `trigger` on every actual `LAKE` generation retirement; §5.7 adds optional `cause` to `dp:datasource-invalidated`, bounded comparison for foreign `projection_repair` envelopes, unconditional `peer_invalidation` retirement otherwise, and identity/version-disciplined reconciliation; §8C.10 *Freshness* documents duplicate projection-repair suppression and mandatory fallback even at K. |
| 2026-12-12 | v2.96 | #1264 — renumbered at merge after #1237's v2.95 | §4.2A: the LAKE adapter renders a temporary S3 output secret for the trusted compaction scratch initializer. |
| 2026-12-12 | v2.95 | 1237 (#1237, management member MFA, round 8) | **§7.3, step 5:** under the shipped `env` provider version 1 (`datapipelines.db.encryption-key`) is required at every start and is never removed; only an additional version (2 to 255) is retired, by deleting its `encryption-keys` entry. The retirement checklist names the version being removed, not version 1; the sentence allowing version 1 to be removed goes; a worked removal (version 2 retired in favour of version 3) shows the final configuration. The MFA bullet describes `dp-admin mfa-rewrap` as built: it first closes older-key setups expired more than a minute, waiting for one completing at that moment, then counts every setup still open on an older key. |
| 2026-12-12 | v2.94 | 1237 (#1237, management member MFA, round 7) | **§7.3:** replace the single datasource query with the shared-key retirement checklist across all four stores (`datasources.credential_encrypted`, `api_keys.secret_sealed`, `member_authenticators.secret_sealed`, and `member_mfa_challenges.pending_secret_sealed`) and state the single-replica and multi-replica rolling-restart key-rollout order before retiring an old key. |
| 2026-12-11 | v2.93 | 1236 (#1236) — renumbered at sync after #1255's v2.92 | New **§5.10** (renumbered from §5.9 at sync after #1229's §5.9): a datasource never reaches the metadata database or signs in as one of its logins; `datasource.validation.metadata_target_forbidden` at save (§9) and before every connection. **§8.1:** that refusal is a 400, not a failed `TestResult`. **§6.1:** `metadataTargetConflicts`. **§8A.3 rule 3:** a refused row is never reconciled. |
| 2026-12-11 | v2.92 | #1255 | §8C.9: scanner version 3. A site renders over the deployment's org and platform values (#1245) and a key another node writes takes its sample (#1256), so the boot backfill re-scans what is indexed. No wire change. |
| 2026-12-11 | v2.91 | #1256 | §8C.9 "A site": a key another node of the pipeline writes is rendered from its §12.6 sample (never the deployment's value), so a LAKE node referencing it is indexed and never blocks the release. |
| 2026-12-11 | v2.90 | 1257 (#1257) | **§7D:** the DuckDB / LAKE row now says where the row estimate comes from (the first `~N row` or `~N rows` annotation, the root's when the root carries one) and what `scan` holds without a pruning marker (the plan's first scan node, `SEQ_SCAN`/`READ_PARQUET`/`TABLE_SCAN`/`INDEX_SCAN`, absent when the plan has none). DuckDB 2.0 draws a node's name in the box's top border and the ungrouped aggregate's root carries the estimate, so the summary reads both while keeping the earlier spelling. |
| 2026-12-11 | v2.89 | 1229 (#1229) | **§5.8:** the standing part of the author-SQL guard also refuses statements: `ATTACH`, `IMPORT DATABASE`, and two kinds new in DuckDB 2.0. **§3.2 and §4.2A:** what a lake's `attach` location may be, refused at save and at pool build. **§5.9:** the dated compatibility entry. |
| 2026-12-11 | v2.88 | 1229 (#1229) | **§4.2A and §5.6–§5.8:** lake startup closes implicit cloud credential fallback and custom extension trust. The author-SQL guard has temporary and standing refusals, and the reviewed table-function inventory is checked on each upgrade. |
| 2026-12-10 | v2.87 | 1229 (#1229) | §5.6 loses its fifth, temporary kind: `jdbc_stream_results` is accepted again on DUCKDB and LAKE in both carriers, because the pinned driver (2.0.1.0) now raises an engine error from a streamed cursor (#994 closed). §8C.9: a database file named `main`, `temp` or `system` in any case takes the `_db` suffix, as the 2.0 engine names it. **New §5.9 "DuckDB 2.0 and saved author SQL":** `~`, `!~` and the arrow lambda read differently on 2.0, with the rewrite that means the same on both. |
| 2026-12-09 | v2.86 | #1133 | §6.2 includes dashboard lookups in the any-version delete guard and visible refusal details. |
| 2026-12-06 | v2.85 | 1135 r5 (#1135) | The H2 section gains "H2 never receives a dashboard end user's id": the statement lease refuses every statement that binds it on any H2 datasource, before a connection, and no URL setting enables it (the owner's ruling of 2026-12-06). Behavioural for H2 datasources only. |
| 2026-12-06 | v2.84 | 1135 (#1135) | §15.1 gains the `DialectBindLexer.kt` row: the per-engine quoting and comment rules that decide whether a parameter set's pickers bind `:end_user_id`. A new engine gets only the common rules until it has its own. Additive. |
| 2026-12-04 | v2.83 | #792 the lake question inside Promote | §8C.9 "Who reads it": the sender reads its rows of every planned release before the first push and asks the target about each name as written (rest-api §18.3); a name the target cannot serve refuses the press before anything is sent. |
| 2026-12-01 | v2.82 | #791 promotion lake check | §8C.9 "Who reads it": the receiver also refuses an unresolvable bare name (`unresolved`); the sender reads the index for `lake_references`, and the receiver reports a different resolution as `lake_warnings`. |
| 2026-11-21 | v2.81 | 1036 r2 (#1036) | §15.1 `LocalWriteQualification.kt` row: the matrix also carries the declared key type an insert row was measured with, so an insert is admitted per key type (PostgreSQL `INTEGER`, `BIGINTEGER`, `STRING`) and an unmeasured type is refused before any business statement. Additive. |
| 2026-11-21 | v2.80 | 1036 (#1036) | §15.1 gains the `LocalWriteQualification.kt` row: the per-engine qualification matrix of the single-database transaction, read at run admission. The `LocalWritePlanner.kt` row now says `ELIGIBLE_DIALECTS` derives from it and that admission refuses unqualified targets and operations. The `DmlInsertQualification.kt` row records #1036's MySQL/SQL Server measurement (refused, #1086) and the missing Oracle environment (#1085). Additive. |
| 2026-11-20 | v2.79 | #1034 DML operation results | §15.1 gains the `DmlInsertQualification.kt` row: the exhaustive per-dialect decision whether a DML `insert` may run — qualified only where the pinned driver was measured to return the named key column (PostgreSQL, H2, DuckDB); every other engine is refused `pipeline.node.dml_insert_unqualified` before anything executes until #1036 qualifies it. Additive. |
| 2026-11-18 | v2.78 | #1033 local write transaction | §15.1 gains the `LocalWritePlanner.kt` row: its `ELIGIBLE_DIALECTS` allowlist names the four engines the single-registration transaction family is qualified for; a new dialect is ineligible by absence until #1036's real-driver qualification adds it. Additive. |
| 2026-11-15 | v2.77 | 994 (#994) | §5.6 gains a fifth kind, TEMPORARY: `jdbc_stream_results` is refused on DUCKDB and LAKE in both carriers (`DialectRefusalSets.DUCKDB`), a correctness exception — the pinned driver ends a streamed cursor silently when the engine fails mid-stream — removed with staging's guard (`StreamedResultTripwireTest`); §2 principle 8 unchanged. |
| 2026-11-13 | v2.76 | #881 merge review | Narrow the demo seeder timing claim in §8C.10: the grant is installed during startup before the first freshness tick, not atomically with the demo workspace INSERT. Ordinary workspace creation keeps its separate #823 transaction guarantee. Text only. |
| 2026-11-13 | v2.75 | #941 DuckDB `:memory:` is case-sensitive | §3.3's in-process paragraph: DuckDB's `:memory:` is matched exactly as its driver reads it, case-sensitively (duckdb_jdbc 1.5.5.1, measured in a forked JVM by `DuckDbMemoryFormParityTest`), no longer case-insensitively. A mixed-case variant (`:MEMORY:`, `:Memory:`) is the literal file the driver opens, so it is classified `InProcessFile` and passes the file-roots rule at save and at pool build like any other file form. The super-admin gate is unchanged (both forms are in-process). No wire change. |
| 2026-11-13 | v2.74 | #881 demo workspace and the managed lake at first boot | **Text only, no behaviour change.** §3.3's Visibility paragraph and §8C.10 state, as observed in `DemoWorkspaceManagedLakeGrantE2eTest`, that the shipped `demo` workspace holds the managed lake's grant before the first freshness tick: the registrar's boot pass runs while the beans are created, before the seeder, and the seeder's instance-datasource grant includes the managed row (system actor, no `datasource.granted` row); a `demo` created while the lake was disabled is granted by the boot that enables it. |
| 2026-11-13 | v2.73 | #790 lake reference default catalog | §8C.9 "Resolution": a three-part name is compared with the default catalog of the site's own datasource, derived from its URL (`memory` for the in-memory forms, the database name for a file), no longer with the parse engine's `memory`; an underivable catalog leaves a catalog-qualified name unresolved, never a guess. Scanner version 2, so the boot backfill re-scans what is indexed. No wire change. |
| 2026-11-12 | v2.72 | #463 read-only execution at the connection — renumbered at final sync after dependency-graph | §5.7 layer 3: the read-only paths (dashboard sources, published GET endpoints, their children) add a per-lease read-only mode on every `DQL` node's connection, a property of the path, not of the flag; the pool flag stays advisory and the SELECT-only user stays the guarantee (the normative paragraph says so). §15.1 gains the `ReadOnlyConnectionMode.kt` row. Additive. |
| 2026-11-11 | v2.71 | #896 review F2 | **§3.1 example and v2.70 summary:** `global: false` is accepted on create below super admin; only `true` on create and either value on update require super admin. The example now agrees with §3.3 and `DatasourceWorkspaceRules`. |
| 2026-11-11 | v2.70 | #896 docs: ownership and grants as they are since V23 | **Text only, no wire change.** §3.3's Visibility paragraph says what the repository's `GRANTED_PREDICATE` reads: exactly the datasources GRANTED to the active workspace, nothing by default — not "bound datasources plus all global ones"; owning is not seeing (a workspace-owned registration is granted to its owner, an instance datasource to nobody until a super admin grants it), and a super admin's inventory access is the grants surface. The §3.1 example comments, the §3.2 `workspace` field and the §3.3 `global`/`workspace`/`readonly` rows say what the surviving `global` wire flag means since V23 (an INSTANCE datasource, owned by no workspace) and that setting it true on create, either value on update, and every mutation of an instance datasource are super-admin-only; the same correction in §5.7 (`readonly`), §6.2 (the delete dialog), §8A.1 (`global: true` = `owner_workspace_id` NULL, granted to no workspace; `demo` gets its grants from the seeder), §8C (lake-table registry writes) and §8C.10 (the managed row is an instance datasource). |
| 2026-11-11 | v2.69 | #874 G3 datasource identity | **§3.3 gains the two internal fields `incarnation_id` and `generation`** (V59), never on the wire. **New §11.2 identity across delete and recreation**: the name stays the key everywhere; the incarnation is kept by updates and soft delete and new on a same-name recreation; the generation advances by one inside the guarded section for a definition update, a changed managed re-sync, a credential change, a soft delete and a grant or revoke that changed a row, and never for a connection test; neither enters a wire, a log, promotion or release consent (record erratum (7)); the dependency graph folds both into its internal node fingerprint. The owner's ruling (b) — no restore and no hard delete action — is recorded there. |
| 2026-11-10 | v2.68 | #841 R4 freshness repair budget | §8C.10: the freshness tick's grant repair takes the datasource's writer lock (#841 G0) and its key wait, workspace-row waits and `INSERT` share ONE 5 s budget (busy `55P03` or cancelled `57014`, rolled back, repaired next tick) instead of a full bound each; every statement of the repair carries the 10 s socket bound. No new key; the 5 s bound is unchanged. |
| 2026-11-08 | v2.67 | #867 listing enrichment bounds | §8C.10: the listings' managed enrichment is bounded outside a metadata transaction (5 s statement, 10 s socket, about 15 s against a server that never answers) and keeps the transaction's own connection and policy inside one (release, import, promotion). The generation build's bound, the retire ceiling and the close deadline are unchanged; no new key. |
| 2026-11-08 | v2.66 | #823 managed grant at creation | §8C.10: a new workspace is granted the managed lake in its creation transaction; a revoke of that grant is refused with `datasource.managed` (REST and UI); the tick stays the repair path. Additive. |
| 2026-11-07 | v2.65 | 833 (#833, #824, #840) managed generation bounds | §8C.10: the catalog read a generation build makes carries its own 5 s statement timeout (`MANAGED_BUILD_READ_TIMEOUT_SECONDS`, not a key); under a held catalog lock the build fails `lake.unavailable` within it; the listings' managed enrichment stays unbounded. §5.2: a retired managed generation has its own ceiling, `managed-retire-ceiling-seconds` (default `node-query-timeout-max-seconds` + 30 = 930 s), and §8C.10's boot rule counts it. §5.2: a retired pool's close deadline is its own: its `connectionTimeout` + 3 × 10 + 5 s, plus a managed generation's reader-pin release bound (90 s for a managed generation at the shipped 10 s metadata acquire bound; 65 s, as before, for any other pool on HikariCP's default), and the stuck line carries `deadline_seconds`. |
| 2026-11-07 | v2.64 | #845 managed reads egress proxy | §8C.10: the managed row's `egress_proxy` dialect key and its `SET http_proxy` before the lockdown; what the proxy bounds; the RESYNC on the first boot that sets it. §5.6: the DUCKDB (and so LAKE) refusal set gains `http_proxy`, `http_proxy_username`, `http_proxy_password`. Additive. |
| 2026-11-07 | v2.63 | #818 merge review | §5.2 distinguishes starting physical closes from completing them; pins follow the physical handles through a blocked close. |
| 2026-11-06 | v2.62 | 818e (#818) | §8C.10: reader pins protect live readers independently of termination; the boot inequality bounds staleness. |
| 2026-11-05 | v2.61 | 818d (#818) managed reader lifetime enforced | §5.2: the close interrupts the generation's readers before Hikari's shutdown, and the reaper's pass hands each close to a `dp-pool-close` thread with a 65 s deadline (`datasource.pool_close_stuck`, `datasource.pool_close_failed`). §8C.10: the reaper runs on its own `dp-reaper` thread (reaper delay 7 s, `datasource.reaper_pass_slow`); the LAKE adapter sets and locks the DuckDB HTTP request bounds; the reader termination (92 s, derived from them) joins the bound and the `LakeRules` sum. |
| 2026-11-05 | v2.60 | 818c (#818) managed reader lifetime | §5.2 and §8C.10: the pool reaper retires a managed generation past its age bound when nothing leases from it (`lake.generation_expired trigger=reaper`, `lake.reaper_retired`), with no statement; the reaper delay (260 s, derived from the scheduled jobs' statement bounds, not a key) and the bound age + 2 × reaper delay + retire ceiling, which `LakeRules` enforces. |
| 2026-11-04 | v2.59 | 818b (#818) managed reads corrections | §8C.10: the unavailable-table refusal is judged against the leased generation's snapshot (no CONNECT-time catalog read); one catalog read per build, no projection fallback; the tick's statements carry a 5 s bound and a failed step is `lake.freshness_tick_failed`. |
| 2026-11-04 | v2.58 | 818 (#818) dp-lake P5 managed reads | §5.2: the managed generation's age bound and freshness tick retire its pool. New **§8C.10 the managed lake datasource**: created and re-synced from configuration (`datasource.managed` on edit, `lake.boot.datasource_name_taken` on a held name), its credential order, the grant to every workspace, views that read the catalog row, unavailable tables (`lake.table.unavailable`), the age bound and the tick, freshness stated as the record states it (the committing-server half waits for #799), `lake.unavailable`, and the lockdown with `reads.memory-limit`. |
| 2026-11-04 | v2.57 | 816 merge review | §5.8: distinguish LAKE’s initial external-access setting from its mutable runtime configuration. |
| 2026-11-03 | v2.56 | #816 | **§5.8 (new, TEMPORARY):** the raw-text author-SQL guard on every `DUCKDB` and `LAKE` lease (the staging guard of lane #795, shared from `typesystem`): rule, refusal code (`pipeline.node.query_execution_failed`, never `datasource.table_forbidden`), stated false positives, cost, residuals. **§5.6:** `DUCKDB` connections open with `lock_configuration=true`, refused in `properties.jdbc` / `jdbc_url`; the "toggles remain settable at runtime" sentence restated as history. `LAKE` is not locked (§5.8, measured). Additive. |
| 2026-11-02 | v2.55 | #778 | **§8C.9 (new):** the lake reference index. Each released pipeline and parameter-set version's LAKE sites are scanned in the releasing transaction by the engine's own parser, resolved against the registry (status `exact`, `partial` or `unscannable`), and backfilled at boot. The promotion receiver reads the index to refuse a batch that names an unregistered table. Additive. |
| 2026-10-25 | v2.54 | #709 | **§8C.8:** the scheduler/dashboards bullet was false since #9/#10 shipped — restated as general features over LAKE sources; the v2.20 row stays as history. A correction of prose under the additive-only rule; no field, code or route change. |
| 2026-10-21 | v2.53 | #640 the script-node rename (script-node-rename lane, V50, owner ruling 2026-10-20) | **§ WORKSPACE rules, one sentence**: "A WORKSPACE rule can be implemented by a script" (was "a transform"); the cited design record keeps its filename. A rename only: no behaviour, route, permission or key change beyond the names, and no alias (the ruling). The visualization block's `transform` key, `transform.template` / `transform.inputs` and the CSS/SVG sense keep their word. |
| 2026-10-03 | v2.52 | 405 (#405) a datasource's own timeout tightens the probe | **§7D's clamps paragraph:** `timeout_seconds` clamps to `min(dialect ceiling, the datasource's own query_timeout_seconds)` — a tightening only, never a loosening; v2.51's "not consulted (its `0` means no limit)" was false for a stored datasource, whose value the V1 CHECK and the validator hold at ≥ 1. A datasource set to 20 s gave its nodes 20 s and its probe up to the dialect ceiling; the probe now gets 20 s too, and the payload's `timeout_seconds` reports it. The `tempdb` scratch check (no datasource) keeps the H2 ceiling. Code: `SqlProbe.probe`'s bound (`timeoutBoundFor`); the MCP argument bound (`maxTimeoutSeconds`) is unchanged. |
| 2026-10-02 | v2.51 | 167 (#167) the probe's timeout ceiling | **§7D's clamps paragraph:** `timeout_seconds` clamps to the node's statement timeout for the datasource's dialect (Configuration §3.2's by-dialect value when set, else `node-query-timeout-seconds`), no longer to a static 30; the datasource's own `query_timeout_seconds` is not consulted (its `0` means no limit). The payload and a timeout's `details` report `timeout_seconds`, the timeout the statement ran under. Code: `SqlProbe` takes the executor's two values at all three construction sites (the MCP tool, the release-check runner, the learned-fact recorder); `MAX_TIMEOUT_SECONDS` is gone. |
| 2026-10-02 | v2.50 | lane 204 (#204 L2/L4/L5/L6) | **§4.2A:** the in-process boundaries keep their promises at the pool build — the file-roots rule re-runs on every build with the file itself resolved (a final-component symlink aimed outside every root, a moved file, or a narrowed/removed root refuses the build with the catalogued `datasource.validation.workspace_forbidden`; nothing poisoned — a clean path builds again), and a restricted password rotated outside the pool (a second instance, a restore, a hand edit) is repaired at the next pool-growth failure: H2's `28000` rides the lease failure, the pool is evicted, and the next acquisition rebuilds through the bootstrap, which re-rotates. **§9:** the restricted user bounds one H2 file's author-facing SQL — not the owner credential's own powers, nor another process opening the file; that boundary is the declared roots. Code: `DatasourceFileRoots.underRootRefusal`, `ConnectionPoolManager.buildHikariPool`, `HikariConnectionPool.leaseConnection`, `H2InProcessPool.build`, `DefaultDatasourceRegistry` (the second gate's wiring). |
| 2026-09-30 | v2.49 | lane 336 (#336 D3) | **§7A:** the current-namespace read's three-family classification now covers the OUTER-catalog read on a two-level shape — a capability statement keeps the fallback, any other failure raises (the old `runCatching` read "no catalog" for a failing `getCatalog()`, which is the merge shape 087 measured). Stats (§7C) shares the rule. Code: `CurrentNamespace.currentNamespace`. |
| 2026-09-30 | v2.48 | lane 336 (#336 D2) | **§5.3 gains "The selector lease's cleanup endings":** a close/cancel refusal under a primary failure is `addSuppressed` to it; a refused cancel or close is one WARN (`datasource.lease_cleanup_failed`, class + SQLState — observability §3.4L); a connection whose `close()` failed is DISCARDED, never returned to service. The gate, the classification and the two endings' exclusivity are unchanged. |
| 2026-09-29 | v2.47 | 265 (#265) the probe's parameters judged by the shared coercion | **§7D: `sql_probe`'s named parameters are judged by the ONE strict coercion in `typesystem`** (`ParameterCoercion` through `ParameterLift`), not the datasources-local copy — whose `trim()` (and lowercase booleans) made the probe the last surface accepting padded values. `" 12 "` for an `INTEGER`/`BIGINTEGER`/`DECIMAL`/`BIGDECIMAL` and `"TRUE"` for a `BOOLEAN` are refused now (`-32602`, the static message naming the parameter, never the value); `BIGINTEGER` binds as `BigInteger` and a `TIMESTAMP` binds through the `ReadOnlyStatementLease` jdbc-form rule (an `Instant` binds as UTC `OffsetDateTime` — pgjdbc cannot infer an `Instant`, and a Postgres TIMESTAMP probe parameter failed before this change; reproduced, then green). The §6.3 digit cap (#278) refuses oversized numeric text before any parse. The private conversion copy is deleted; the typed-string parameter shape and every null/refusal rule are unchanged. |
| 2026-09-27 | v2.46 | 194c (#194) parameter engine lane C — discard | **§5.3:** `ConnectionPool.discard(connection)` — a connection that must never return to its pool — implemented on every pool kind through HikariCP's `evictConnection` (a no-op on a shut-down pool, never throws; the interface default closes, correct only for a non-pooling pool); `ReadOnlyStatementLease`, the selector runner's lease: §7D's gate before the lease, the statement timeout clamped to the caller's ceiling, a `LeasedStatement` whose `abandon()` is `cancel()` then `discard` and which never cancels a connection it already returned. Measured: discard closes the client side only — a Postgres backend keeps sleeping until it next writes, so the cancel comes first. **§7D:** the selector runner shares the gate. The block-shaped lease, `SqlRunner` and `SqlProbe` are unchanged. |
| 2026-09-25 | v2.45 | 7e (#7) the semantic link | **§7E:** a WORKSPACE rule can be cited by a transform version's `implements` ([Templates §3.4](templates.md#34-implements-and-drift)); `implemented_by` rides every WORKSPACE fact on `semantics_list` and the listing's `definitions`; retiring a cited rule marks the citing versions `needs_review` on read and never edits them; a cited fact cannot be hard-deleted. No datasource behaviour changed. |
| 2026-09-22 | v2.44 | 186 review M1 (#186) — LAKE joins the in-process gate | **§9:** registering or re-pointing a `LAKE` datasource is a super-admin act like every in-process engine — its embedded DuckDB runs with external access ON and no local-filesystem lock, and the URL form (which classifies it as Server) was the only thing exempting it. Refusal family unchanged (`workspace_forbidden`). A future lake surface decides its own posture; this closes the JDBC-URL path today. |
| 2026-09-22 | v2.43 | 186 review (#186) — guard escape, `AUTO_SERVER`, pool order | **§5.6:** the URL-carrier guard compares the key the DRIVER sees — H2 splits its settings tail with a backslash escape (`I\\NIT=` is read as `INIT=`), so a backslash never survives into a compared key; `AUTO_SERVER` joins the H2 refusal set (an embedded row must not open a TCP listener). **§4.2A:** the pool builder classifies the URL form BEFORE any caller-supplied init SQL can select a plain pool, so an in-process or Unknown form has no admin-credentialed path whatever the caller passed. Review findings M2, L1, L3 of the 186 security pass; no wire change. |
| 2026-09-21 | v2.42 | 186b H2 URL form case-sensitivity (#186) | **The in-process classification now matches the prefixes case-sensitively, exactly as the drivers read them.** H2's `ConnectionInfo.parseName` matches `mem:`/`file:`/`tcp:`/`ssl:` case-sensitively and opens ANY other sub-name as a persistent file named literally — `jdbc:h2:TCP://h/x` creates `./TCP:/h/x.mv.db` under the process's working directory — so a mixed-case prefix is an unknown form, refused at registration for every role (REST and UI partial alike, the validator's call) and backstopped at pool build (`ConnectionPoolManager` refuses to pool an unknown form rather than open it with the registered credential). SQLite is the same shape (xerial opens `:MEMORY:`/`FILE:x` as literal files, so mixed case lands in the roots-vetted file form); DuckDB's `:memory:` stays case-insensitive because its driver matches it so. §4.2A gains the two review LOWs: the operational URL is stripped of EVERY admin-gated setting H2 runs as a session-open `SET` (not only `DB_CLOSE_DELAY` — the bootstrap applies them once, database-scoped, so availability is preserved), and a pool rotation over a pre-existing file database runs `ALTER USER … ADMIN FALSE`, so a squatting `DP_H2_RESTRICTED` with admin rights is de-escalated, not just re-passworded. |
| 2026-09-21 | v2.41 | 186 in-process containment (#186) | **In-process and file-backed datasources are contained, three layers.** §3: registration and update of an in-process engine (H2 `mem:`/`file:`/bare path, DuckDB, SQLite) is **super-admin-only**, whatever `member-datasources-enabled` says — the URL's form is classified (`JdbcUrlForm`), unknown forms (H2's `zip:`/`nio:`/`async:` family, SQLite `:resource:`, DuckDB `md:`) are refused outright, and file-backed paths must sit under the new `datapipelines.datasources.file-roots` (§9, configuration §3.26; default empty = refused for everyone, bootstrap entries included — `app.sh --demo` exports the sample volume's root). §4.2A: an in-process H2 datasource's pool runs de-privileged — the registered credential bootstraps a per-build non-admin user (`DP_H2_RESTRICTED`, staging §9.5's shape shared through `H2RestrictedSession`), so author SQL through nodes or `sql_probe` gets 90040 on the admin surface. §7D: the `tempdb` scratch probe opens the same de-privileged way — it was the one in-process H2 the product opened as admin. |
| 2026-09-17 | v2.40 | 158 (#129) | **§8C.2 — the all-refused registry is refused at the pool build**: the search-path postlude is now emitted only when the single registered namespace has at least one emission-healthy table (the prelude creates no schema for an all-refused namespace; the postlude naming it failed every physical connection — `Too many dots` / `No catalog + schema named …` — the all-tables-down outcome 109 §A removed, arriving through the session init). A registry whose EVERY table is emission-refused no longer builds a pool: each refusal is recorded on its registry row and the build fails with the catalogued `datasource.validation.lake_no_healthy_tables` (400, pipeline-contract §13.8) naming every table and its reason. Partial refusals are unchanged — per-table isolation is exactly that case. |
| 2026-09-17 | v2.39 | 123 §7D probe timeout code (#123) | **§7D's clamps paragraph corrected**: a probe statement timeout is the catalogued `pipeline.node.query_timeout` (since T202 — `SqlProbeTool.probing`, MCP §6.2.34 already agreed), not `pipeline.node.query_execution_failed` with `reason: "timeout"`; the other-driver-refusal sentence keeps `query_execution_failed`. Docs-only; the codes agree across datasources.md, mcp-server.md and the contract. |
| 2026-09-17 | v2.38 | Writable LAKE spill default (#133) | §8C.4: isolated anonymous-engine spill paths under the JVM temporary directory, retained through physical replacement and removed by normal engine shutdown; named/file settings preserved. §5.2 clarifies the existing concurrent-close no-attempt case and its reported residual. |
| 2026-09-17 | v2.37 | 152 R152-8: the retained owner's close contained (#128) | **§5.2**: the retained owner connection's close takes the duplicates' nonfatal-exception policy — one attempt, `SQLException` or `RuntimeException` reported and contained (v2.36 caught only the former, and the escape reached the shared manager's loop and skipped the next retired pool); a refused physical close is reported, never called a closure. |
| 2026-09-17 | v2.36 | 152 R152-5/6/7: the ownership protocol made one critical section (#128) | **§5.2**: the hand-off to an in-flight closer is decided in that closer's own failure transition (v2.35's separate flag could be outrun and left a handle reported in flight with nobody in it); a nonfatal `RuntimeException` from the driver is the same transition as an `SQLException` (v2.35 caught only the latter, stranding the phase and escaping the release); a duplicate refused at registration is registered and owned by its creator (v2.35 discarded its close failure). The attempt bound is stated exactly; the residual is reported as `lake.instance_handle_exhausted`. |
| 2026-09-17 | v2.35 | 152 R152-3/4: ownership until confirmed closure (#128) | **§5.2**: a duplicate leaves the generation's registry only when the driver has CONFIRMED its close (v2.34 unregistered before the driver call, so a first close that threw left a real open handle the release no longer knew about); every registry access takes one monitor (v2.34's release callback bypassed it); a close in flight at release is handed to its closer with one retry; a driver refusing every close is the counted, still-registered residual. No wait, no lock across driver work. |
| 2026-09-17 | v2.34 | 152 R152-2: generation-owned cleanup of every physical duplicate (#128) | **§5.2**: a LAKE generation registers every physical connection it creates and closes, at its own release, the ones HikariCP never accepted (bag refused after the shutdown wait — HikariCP's setup and admission run after the datasource returns, past any retire check) or abandoned at its ceiling; the earlier "closes itself after the retire mark" clause was one window narrowed, not ownership. `lake.instance_handles_closed` counts them. Retire/registration atomic; no lock across driver work. |
| 2026-09-16 | v2.33 | 152 correction: one caller owns the LAKE pool's shutdown (#128) | **§5.2's shutdown rule made exact** after review R152-1: the reaper's close is retire-mark → Hikari shutdown → owner release, run entirely by the FIRST `close()`; a concurrent second `close()` returns at once (the first delivery's once-only guard sat after Hikari's close, so a second caller could release the owner mid-drain). A physical connection whose creation straddles the shutdown is refused and closes itself — the pool's `DataSource` now honours the login timeout Hikari sets from `connectionTimeout`, which bounds Hikari's wait for it. The new LAKE lifecycle log events are catalogued in Observability §3.4C. |
| 2026-09-16 | v2.32 | 152 one DuckDB instance per LAKE pool generation (#128) | **§5.2 gains "A LAKE pool generation owns its engine"**: each pool build opens one retained owner connection, initializes the instance once and hands HikariCP duplicates of it, so routine physical replacement keeps the generation's catalog and external-file cache (until now every physical connection was its own instance and every `maxLifetime` replacement went cold — the #128 timeouts); the ownership rules (one owner per generation, retire keeps it, reap closes it after Hikari, fully-initialized-or-closed, no silent reconnect with SQLSTATE `08003`, the owner is not a borrower) and the named/file-URL scope caveat. **§8C.2** restated: views are built once per generation by `LakeInstanceInitializer` (the renamed 109 §A seam), per-table isolation and transition-only recording unchanged, a failing recorder no longer fails the build, and the retire-and-rebuild generation is the stated refresh boundary. **§8C.4**: the limits are one budget per generation, shared by concurrent queries. **§5.7**: the DuckDB-family access-mode mirror is one value per LAKE generation. Measured on the lane's loopback witness: after a physical replacement the same scan reads 0 file bytes (12.7 MB before). |
| 2026-09-16 | v2.31 | 147 tempdb probe is incomplete validation (#119) | **§7D**: the sentence claiming `tempdb` is refused (stale since 2026-09-11) replaced by the scratch-check contract — `validation_status` `executed`/`incomplete`, `parsed: null` when H2 stopped at a missing staged table and the rest of the statement is unverified — with the pointer to MCP §6.2.34 for the measurement and the next steps. No code change in this module's contract beyond `SqlProbe.probeScratch`'s outcome rename (`Incomplete`). |
| 2026-09-15 | v2.30 | 139 §F min/max are catalog estimates | **§7C**: the per-column `min`/`max` are stated to be the catalog's ESTIMATES, not a scan — the planner's histogram ends from the last `ANALYZE` (parquet footer bounds for a lake) — with the pointer to `sql_probe` for the exact bound. A 2026-09-14 acceptance run read "max 260" as a data oddity when the true max was 265 and zones 261–263 carried 184k rows. The MCP tool description and `references/tools.md` carry the same clause (drift-pinned); no code change. |
| 2026-09-14 | v2.29 | 136 §B a rule may carry no refs | **§7E** gains the pure-rule bullet: a WORKSPACE-scope `definition`/`exclusion`/`preference` may carry no refs (bound to a datasource, names no table, never stale); DATASOURCE kinds unchanged. Pointer to V26 and Pipeline Contract §13.15. |
| 2026-09-13 | v2.28 | 123 §A table resolution | **§7A: the three-state rule for table-addressed reads.** Columns, §7C stats and `datasources_preview_rows` resolve the table first through the module's `TableResolver` (the SAME catalog call the tables listing uses): PRESENT proceeds (zero readable columns / no catalog stats stays a valid empty result), ABSENT is the new **`404 datasource.table_not_found`** — wording per the new per-dialect `introspectionCatalogIsComplete` (complete: "does not exist"; privilege-filtered: "not found — it does not exist, or the credentials cannot see it"), with a "Did you mean …?" line from the nearest listed name (case-fold first, edit distance ≤ 2) — and PRESENT-but-unreadable (a permission SQLSTATE: Postgres 42501, MySQL 1142/1143, MSSQL 229/230, Oracle ORA-01031; ORA-00942 deliberately unclassified) is the new **`403 datasource.table_forbidden`** at the preview/`sql_probe` boundaries. The empty-list rule survives only for unknown schema/namespace FILTERS on the listing operations; the LAKE registry branches are untouched. §7C's "unknown table is empty stats" rule replaced accordingly. |
| 2026-09-13 | v2.27 | 124 §15.1 SitePages row | **§15.1's marketing-site row restated for 124**: the site's engine list now derives from `Dialect.entries` (every dialect has its `EngineFacts` entry and `/mcp-server/{engine}` page — H2 and dp-lake included, eight engines per the owner ruling) and `SiteEngineFactsGuardTest` refuses the build when the page set and the enum disagree, in either direction. |
| 2026-09-13 | v2.26 | adding-a-dialect checklist | **New §15 — the checklist for a new engine**, with its code inventory made MECHANICAL: `DialectChecklistDriftTest` lists every source file naming ≥3 of the six customer engines and fails when one is absent from §15.1, and checks that every path §15 names exists. Written because the places were spread over 084 §B and memory, and 123 adds two more per-dialect facts (catalog completeness, permission SQLSTATEs). Status line re-synced (it said v2.25 above rows that ended at v2.24). |
| 2026-09-10 | v2.24 | 109 §B dialect properties on the wire, the empty refusal, the LISTING probe | **§3.2 gains `properties.dialect` on reads** — non-secret keys only, filtered through the same §5.6 classification that validates `properties.jdbc` — with the per-dialect shown/hidden contract TABLE (the written contract the MCP twin shapes against). **The empty rule**: a declared dialect property with an empty/whitespace/null value is refused at register/update with `datasource.validation.property_empty` (§13.8 of the pipeline contract), never stored as `""`; bootstrap omits a field whose whole value is one `${VAR}` resolving set-but-empty (the shipped `catalog.ref:` placeholder's production posture), so the shipped defaults boot, while a literal `""` fails the boot with the key named. **§8.1's probe LISTS for LAKE**: a metadata version read proves nothing about object storage — the probe now runs one `glob()` LIST over the datasource's registered root (the declared `file://` catalog.ref, else the common directory prefix of the registered tables) through the probe's own connection, so a bucket policy allowing GET but denying `s3:ListBucket` (the T176 shape) FAILS with the engine text plus the one-line grant-ListBucket hint; with no globbable root the metadata read stays the whole proof. §3.3's `properties` row names all three namespaces. |
| 2026-09-04 | v2.19 | 068 key-provider seam | **§7.1 — the stored credential gains a leading KEY-VERSION byte** (`version ‖ nonce ‖ ciphertext ‖ tag`); the pre-versioning layout is refused, never guessed, and a one-off migration prefixed `0x01` onto every shipped row. New **§7.1.1 the key provider seam**: `KeyProvider`/`DataKey`, the three invariants, the shipped `env` provider and a pointer to the new [key-providers.md](key-providers.md) implementation guide. **§7.3 rewritten** — rotation is now lazy-safe (add a version, flip `encryption-key-current`, rows migrate on their next password write) with the one `get_byte` query that says when an old key can be retired, and an explicit statement that no rotation endpoint or CLI ships. §7.2's `password_encrypted` bullet records the layout. |
| 2026-09-04 | v2.18 | two-family demo split | **§8A.5 new** — the DuckDB read-only open mode, probed against the pinned duckdb_jdbc 1.5.5.1: the URL-param form is silently ignored, the connection-Properties form (`properties.jdbc.access_mode: READ_ONLY`) is honored (writes refused, and a read-only open of a missing file fails at connect — so loaders place the file before registration). `access_mode` is not in the DUCKDB §5.6 refusal set. Used by the trade family's `sample-trade-us` bootstrap entry. |
| 2026-09-02 | v2.17 | multi-instance round 2 (050) | **§5.7 gains the cross-instance pool-invalidation mechanism** (R1/M3): registry save/delete publishes the datasource name on Redis channel `dp:datasource-invalidated` after the row commit; every instance subscribes (reconnect-surviving container, subscribed before serving) and evicts, so the next use rebuilds from the row; the 044-F5 known window narrows to out-of-band row writes only. §5.7 also gains the replication sizing sentence (`maximumPoolSize × replicas ≤ the customer DB's connection limit`, echoed by §5.1's pointer). **§3.3 gains the normalize-on-read sentence** (R3, 011 D7/F2 + 020 F1 closed): SERVER_MANAGED keys stripped from `properties.hikari` in `DatasourceRow.toDatasource` — the second instance of the normalize-at-both-boundaries rule. |
| 2026-08-05 | v1.0 | initial draft | Initial datasources spec: entity, dialect adapters, pool config, credential encryption, driver packaging strategy |
| 2026-08-07 | v1.1 | consistency campaign | Applied [SPEC-REVIEW-2026-08 §2.9](SPEC-REVIEW-2026-08.md#29-datasourcesmd): encryption key required + fail-fast, typo fixed, master-key fallback chain deleted (KMS → ROADMAP) [D8]; `properties` becomes `hikari`/`jdbc` passthrough maps validated by a test pool build [D7/D2]; §7.2 DDL replaced by a pointer to metadata-db [D4]; `description` optional; `datasource.driver_not_loaded` renamed + added to §9, `datasource_unreachable` linked to the central catalog [D5]; §7.4 per-lease decrypt/audit corrected to per pool build; `DeleteResult`/`TestResult`/`ValidationResult` field lists; `poolFor()` thread-safety; query-timeout precedence stated once; §11 paths get `/api/v1` + `name` immutability and rename procedure |
| 2026-08-08 | v1.2 | P3 build | §9 name uniqueness made GLOBAL — includes soft-deleted rows; recreating a deleted name is rejected with `datasource.duplicate_name`, never reactivates the old row. (Row recorded retroactively 2026-08-09 — the amendment landed in commit 1b07b49 without its Change Log row.) |
| 2026-08-09 | v1.3 | P3 build (Gate C testing review) | §7.3 v1-scope note: the key-rotation *flow* is deferred to v1.1 (no v1 trigger surface); v1 ships the encryptor primitive and the registered-but-unemitted `datasource.key_rotation` audit event. |
| 2026-08-09 | v1.4 | P3 build (Gate C security + API reviews) | New **§5.6 refused property keys**: the bounded normative exception to §2's passthrough principle — class-loading / file-path / connect-time-SQL / TLS-switch keys refused in BOTH carriers (`properties.jdbc.*` and the `jdbc_url` query segment, same union), credentials refused in the URL outright, per-dialect minimum sets tabled, fail-closed adapter contract; §9 rows updated to reference it. §6.1: `save` gains required `actor` (created_by + §7.4 audit actor — v1.1 signature was unimplementable), `list` gains optional `dialect` filter, `testConnection` returns `null` for unknown names. §7.4: audit events emitted through an injected sink (no-op default), wired by the app. |
| 2026-08-09 | v1.5 | P3 build (Gate C API re-review) | Doc-sync of behavior the fix cycle added: §4.2 `DialectAdapter` gains `refusedPropertyKeys` (DS-API-12); §7.1 records the datasource-`name`-as-GCM-AAD binding and §7.3 rotation recipe now carries it through both halves (DS-API-13 — a literal reading of the old recipe would fail every tag); §7.4 states the `pool_build`/`pool_rebuild` timing + actor/cause rules, enums §15 gloss matched (DS-API-10). |
| 2026-08-09 | v1.9 | P3 build (sqlite ATTACH hardening) | §5.6: `SqliteDialectAdapter.defaultProperties` now sets `limit_attached=0` at connect (closes SQLite `ATTACH DATABASE` filesystem-access vector — an in-process engine must not let author SQL open and query any server file). `enable_load_extension=false` made explicit in `defaultProperties` (was driver-default only). Both keys added to the SQLITE §5.6 refusal set so `properties.jdbc` cannot override. |
| 2026-08-09 | v1.8 | P3 build (round-3 escalation) | §5.6 DuckDB hardening sharpened on empirical evidence: `enable_external_access=false` is the load-bearing, runtime-non-overridable lock (the two `autoload_*` toggles stay runtime-settable but are inert — no load path without external access); the five extension keys are ALSO refused in `properties.jdbc`/`jdbc_url` (properties override defaults §4.2, so an operator could otherwise re-open the RCE — refused, not merely defaulted). |
| 2026-08-09 | v1.7 | P3 build (datasources round-2 finding) | §5.6: **embedded in-process dialects** (DuckDB, SQLite run in the server JVM) must harden extension-loading at the adapter — `DuckdbDialectAdapter.defaultProperties` disables native-extension load + external autoload (`allow_community_extensions`/`autoload_known_extensions` default TRUE, reachable with no `properties.jdbc` at all → in-process RCE), non-overridable by session SQL. The datasource analogue of Staging §9.5. |
| 2026-08-09 | v1.6 | P3 build (Gate C security re-review) | §5.6 hardened: credential refusal now covers a **userinfo authority in any position** (Oracle `thin:user/pw@`, H2 `tcp://user:pw@`, not only `//`-prefixed) (DS-SEC-13); a **secret-valued-property category rule** refuses any `properties.jdbc`/URL key whose value is credential material via a suffix predicate (`*password`/`*passwd`/`*pwd`/`*secret`/`*clientkey` + named dialect secrets) since `properties.jdbc` is plaintext + `read`-visible like `jdbc_url` (DS-SEC-14); MySQL `allowPublicKeyRetrieval` (DS-SEC-16), MSSQL `keyVaultProviderClientKey`/`keyVaultProviderClientId`/`keyStorePrincipalId` (DS-SEC-14/18) added; TLS-switch refusals declared best-effort with the `sslmode` family operator-controlled. §6.3: metadata cache carries a short TTL (60s) for cross-instance coherence, negatives never cached (DS-SEC-15). |
| 2026-08-14 | v2.0 | v1.1 introspection build | New **§7A Schema Introspection**: three read-only `DatabaseMetaData` operations (tables / columns / 200-table-capped snapshot) served through the registry pool with dialect canonical type mapping, `author` scope on every surface, empty-list-for-unknown-filter rule, `datasource.not_found` for unknown names; §14 future-work line removed (shipped). |
| 2026-08-15 | v2.1 | surface restructure (part 1) | §7A: the **Schema snapshot operation is removed** (`datasources_get_schema` / `GET /datasources/{name}/schema`) — bundling columns into a table listing made responses heavy; the tables listing stays lightweight so more tables fit in one response, and columns are read per table. Tables row documents the lightweight rule. |
| 2026-08-15 | v2.2 | surface restructure (part 2) | §7A: new **Schemas operation** — the flow's entry point (`datasources_get_schemas` / `GET /datasources/{name}/schemas`): plain list of driver-reported schema names, system schemas excluded, `getCatalogs()` under MySQL's catalog routing, **empty list valid** on schemaless dialects. Flow declared: schemas → tables → columns; tables row now documents that the unfiltered listing spans schemas (pass each table's schema to columns). |
| 2026-08-15 | v2.3 | semantics via remarks | §7A: tables and columns rows gain `remarks` — the engine-stored comment from JDBC REMARKS, null-omitted on the wire when the driver/database has none. Schemas carry none (`getSchemas()` has no REMARKS). |
| 2026-08-15 | v2.4 | surface restructure (part 3) | §7A: the flow description made explicit — schemas → tables → columns, with `datasources_get_columns` reading only the tables the SQL needs (mirrors mcp-server §8.2's rewritten walkthrough, same commit). |
| 2026-08-15 | v2.5 | R4 hardening | §7A: Oracle's exclusion list corrected — `information_schema` removed (Oracle has no such schema) and the common Oracle-maintained set added (`CTXSYS`, `MDSYS`, `ORDSYS`, `DBSNMP`, `WMSYS`, `AUDSYS`, `OLAPSYS`, `XS$NULL`, `APEX_*` as a prefix entry for the versioned APEX schemas). The per-dialect lists are now marked a **floor, explicitly known-incomplete**. |
| 2026-08-15 | v2.6 | hardening round 3 (005 review fix-cycle) | §7A: post-lease connection-loss family widened (SQLTimeoutException; SQLite's null-SQLState SQLiteException classified by primary result codes BUSY/IOERR/CANTOPEN/NOTADB — never blanket null-SQLState; cause/nextException chains walked, bounded and cycle-safe); a blank CALLER schema filter now means absent (current-schema default / spanning listing, REST==MCP); blank remarks are omitted on the wire (Connector/J reports \"\" for uncommented rows); **unknown current schema + no schema argument fails tables()/columns()** with the reused `pipeline.execution.parameter_required` instead of an unfiltered merge (schemaless SQLite exempt — no schema dimension, nothing to merge; new `DialectAdapter.introspectionSchemaless`); the schemas listing is **capped at 2000 with a `truncated` flag** (`{\"schemas\": [...], \"truncated\": bool}` — was a bare array); MSSQL floor gains the ten built-in fixed-role/special schemas (dbo deliberately kept visible) and DuckDB gains `pg_catalog` — both floors; **new optional `introspection_include_schemas` allowlist** (§3.3) exempts exact lowercase names from the exclusion in all three operations (escape hatch for the `apex_*` over-exclusion; V2 column, patterns rejected at save); §9 `properties_invalid` row extended accordingly. |
| 2026-08-16 | v2.7 | hardening round 4 (007 review fix-cycle) | §3.3/§7A/§9: include-schemas save-time rejection widened from `*` alone to the SQL-LIKE vocabulary — entries carrying `%` are rejected alongside `*` (an `apex_%` entry validated, stored, and never exempted anything); `_` deliberately stays a legal name character (exact-match semantics — the documented use case exempts `APEX_REPORTING` via `apex_reporting`). |
| 2026-08-16 | v2.8 | hardening round 4 (007 review fix-cycle) | §3.3/§7A: the allowlist lowercase invariant moved from the REST bind (one HTTP bind among possible writers) to the **registry save boundary** — the single place every write path crosses — with the **repository read boundary normalizing too**, so a row whose allowlist landed by restore or a manual JSONB edit can never sit silently inert (matching lowercases the reported schema and compares stored entries verbatim). |
| 2026-08-16 | v2.9 | hardening round 4 (007 review fix-cycle) | §7A Tables row: the unknown-current-schema guard is REMOVED from tables() (scoped to columns(), where the cannot-merge hazard is real). A tables listing carries each row own schema and cannot merge; when the current schema IS known the guard passed while the unfiltered listing still spanned every schema/catalog, so it prevented nothing it claimed to prevent and regressed previously-working unfiltered listings on drivers that throw SQLFeatureNotSupportedException from getSchema()/getCatalog(). tables() no longer consults the current schema at all. |
| 2026-08-16 | v2.10 | hardening round 5 (008 review fix-cycle) | §7A: every `SQLException` the current-schema read can produce is classified in ONE place (the lease boundary's own connection-family classifier, extended — no second fork): feature-unsupported (typed exception or SQLState `0A000`) reads as "driver reports none"; connection loss (now including h2's closed-connection codes 90007/90098/90121 and the DuckDB/SQLite closed-connection lifecycle messages — both live-pinned per driver in `EmbeddedDialectBehaviorTest`) is the 502 `datasource_unreachable`; anything left (pgjdbc's `getSchema()` is query-backed — statement cancel `57014`, permission errors) is the catalogued `parameter_required` with the driver exception as cause. Round 4's narrowed catch let all three shapes escape as raw 500 / JSON-RPC -32603. |
| 2026-08-16 | v2.11 | hardening round 5 (008 review fix-cycle) | §3.3/§7A: the ONE allowlist normalization rule completes to trim → lowercase → **drop blank-after-trim entries** → **deduplicate** (first-seen order), at both boundaries. A restored/hand-edited `[" "]` row used to read back as `[""]` — projected to REST and MCP, exempting nothing, and 400ing an unmodified PUT round-trip (the validator rejects blanks); blanks and duplicates are now dropped at normalization, so what a GET projects always survives an unmodified re-save. |
| 2026-08-16 | v2.12 | hardening round 5 (008 review fix-cycle) | §3.3: the ONE rule has ONE implementation and every path crosses it — the REST bind calls the shared `normalizeIncludeSchemas` (its re-inlined trim+lowercase is gone), and the registry's `validate()` (the dry-run path) validates the NORMALIZED form, agreeing with `save()` by construction instead of checking raw input that save never persists. The helper short-circuits empty and already-normalized input (it runs per row on the uncached `list()` read path). |
| 2026-08-16 | v2.13 | hardening round 5 (008 review fix-cycle) | §3.3/§7A/§9: the wildcard DENYLIST (`*` R3, `%` R4) is replaced by an ALLOWLIST of legal schema-identifier characters across the supported dialects — letters, digits, `_`, `$`, `#`, lowercase. The complement of "can match a real schema name" closes the whole inert-entry class at once: `?`, glob ranges `[a-z]`, pasted quoted identifiers, and qualified `db.schema` entries stored and silently exempted nothing before; now they are rejected with the entry named and the accepted alphabet stated. |
| 2026-08-28 | v2.15 | workspaces surfaces slice | §3: the write vocabulary gains `global` (admin-only) / `workspace` (accessible-to-caller, default ACTIVE) / `readonly`; the response gains additive `workspace` + `readonly`. **Visibility (§5.3-of-design) made normative here**: listing/by-name see ACTIVE-bound + global, enforced in repository SQL (`findAllVisible`/`findVisibleByName`), other-workspace rows are not-found, names stay a flat global namespace (cross-workspace create collisions are `duplicate_name`, by design). §5.7's flag is now writable through the D8-gated registry save path (pool rebuilt on every flag write); the "row-level state in this slice" note is history. |
| 2026-08-27 | v2.14 | workspaces readonly slice | New **§5.7 Readonly datasources** (workspaces design 2026-08-16 §6, D6/D10): the `is_readonly` V4 column's semantics — the three forbidden write shapes, the save-time code (`pipeline.validation.datasource_readonly`, contract §12.5), the live-registry executor backstop (`pipeline.node.datasource_readonly`, contract §13.4, past the §6.3 cache), the Hikari `readOnly` pool flag as defense in depth, and the normative SELECT-only-user deployment guidance. §5.6: `readOnly` joins the server-managed refusal set — refused in BOTH directions and both carriers. Flag writes/payload fields explicitly deferred to the surfaces slice. |
| 2026-08-28 | v2.15 | sample data, slice A | **§8A new:** bootstrap registration — the `datapipelines.bootstrap.datasources-file` mechanism (§8A.1 file shape incl. the required-and-true `global` flag and `readonly`, §8A.2 `${ENV_VAR}` resolution against the process environment, §8A.3 create-if-absent / never-update / full-§9-validation-per-entry / fail-fast, §8A.4 the xerial `open_mode: "1"` read-only key verified against pinned 3.49.1.0). `is_readonly` is now written on INSERT (from the entity, which the REST bind still never sets — flag writes over the API remain deferred to the surfaces slice); UPDATE still never touches it |
| 2026-09-02 | v2.16 | 020 fix-cycle (044) — the backstop goes fail-closed | §5.7: the executor backstop's **null semantics made normative** — no live row refuses as `pipeline.node.datasource_not_found` (the D10 soft-delete channel), a metadata-DB failure during the live read refuses as `pipeline.execution.aborted` naming the METADATA database (never the healthy target), both replacing 020's "null = no signal" fail-open. **Layer 1 reads live** (`getVisibleLive`/`getLive`, past the §6.3 cache — 020 F4's both-directions stale-save window closed); **layer 2's read is flag-only** (`isReadonlyLive`, one indexed `SELECT is_readonly` — no ciphertext, no properties parse; 020 F7) and a readonly write-back target is refused at CONNECT, before the source query (020 F9); **layer 3's pool-staleness window documented** (no TTL; row-level flips leave the pre-flip pool — M3's within-one-JVM twin, fix deferred to M3's owner decision; 020 F5). §6.1: the interface sketch gains the three live reads; `getLive`/`isReadonlyLive` are abstract (020 F6 — a cached default was the hole). §6.1's registry KDoc wiring example corrected to the `describe`/`DatasourceFacts` SAM (020 F10 — the old `dialectOf` example no longer compiled, verified). |
| 2026-09-03 | v2.17 | 061 — datasource credentials and references | **§8A.3 gains rule 3** (T84): a bootstrap entry whose FILE credential differs from the STORED one is reconciled by connection-testing both — stored-works keeps the row byte-untouched (rule 1 intact), stored-fails-and-file-works replaces the credential ALONE with a WARN, neither-works and undecryptable both leave the row and log ERROR naming the env key / the encryption key, and a soft-deleted row is never touched. Startup never fails on it. **New §8.1B** (T84): the last connection test's outcome is stored (`last_test_at`/`last_test_ok`/`last_test_message`, V9) and surfaced as the additive `last_test` field (§3.2) and a datasources-screen column — because listing never connects, and on 2026-09-02 the screen said "fine" while every execution failed at CONNECT. That write touches the three columns only and does NOT move `updated_at` (the one documented exception to metadata-db §2), which is what keeps rule 1's byte-untouched guarantee checkable. **§6.2 rewritten** (T79): the delete guard reads the ANY-VERSION reference scan, not the current-version one — a released v1 pinning a datasource that v2 dropped is a live reference (immutable, executable by explicit version) and used to be invisible, so the delete succeeded and v1's next execution failed at connect; the 409 now carries the referencing nodes with their pipeline versions, the way `template.in_use` does. |
| 2026-09-07 | v2.18 | 087 connector seams | **New §3.4 credential kinds** — `credential: {kind, username?, secret?}` with `kind ∈ password \| token \| private_key \| service_account_json \| none`; the legacy top-level `username`/`password` pair stays accepted and means `kind: password` (§12.1), and a payload carrying both is refused. Which kinds a dialect accepts is its adapter's declaration (`supportedCredentialKinds`), enforced fail-closed; `private_key`/`service_account_json` are catalogued for the reference targets and refused by every shipped adapter. §3.1/§3.2/§3.3 updated; `password_set` is now DERIVED from the kind (V13's CHECK makes `kind = 'none'` ⟺ no stored ciphertext); §8A.1's dummy SQLite password is gone. **§4.2 gains `NamespaceShape`** (`labels`, `levels`, `innermostArrivesInCatalog`) replacing the boolean `schemaArrivesInCatalog`, with the four reference targets' shapes written in as the contract; §7A's listings and filters speak NAMESPACES — `entries: [{namespace, label}]` beside the legacy `schemas`, `namespace` beside `schema` on every table row and filter, dotted `introspection_include_schemas` entries. The catalog argument reaching `getTables`/`getColumns` closes a MEASURED merge (two ATTACHed DuckDB catalogs' same-named schemas listed as one, and an unqualified `getColumns` returned both tables' columns). **New §4.2A**: `connectionInit` wired to HikariCP's previously-unreferenced `connectionInitSql`, and a third reserved `properties` namespace `dialect.*` — TYPED and adapter-validated, refused wholesale by default. `connectionInitSql` joins the §5.6 server-managed set (DS-SEC-22); §5.6 also gains named secret-valued keys the suffix predicate cannot catch (`OAuthPvtKey`, `Auth_AccessToken`, …) and the one-line credential-carrier rule. **New `LAKE` dialect** (§4.1): object storage read in place, DuckDB underneath, without the embedded adapter's `enable_external_access` lock — a distinct dialect, not a mode, because a mode would make the §5.6 refusal set a function of row data. §7B: write-back identifiers quote in the TARGET dialect's vocabulary. |
| 2026-09-11 | v2.25 | 118 learned semantic layer | New **§7E** — a pointer to the learned-semantic-layer design record: facts recorded beside introspection, validated against §7A at record time, evidence through the §7D probe, drift detected at read, served inline by the §7A operations. |
| 2026-09-10 | v2.23 | 109 §A lake view isolation | **§8C.2 rewritten for per-table isolation**: a LAKE pool's views no longer ride one joined `connectionInitSql` — the driver DataSource is wrapped (`LakeViewApplyingDataSource`), the adapter init and shared prelude stay strict, and each table's view is applied independently: a failing view is recorded on its registry row (`lake_tables.last_error` / `last_error_at`, V22) and skipped, so one broken table no longer takes every table down; emission-boundary refusals (3+-segment namespaces, bad locations) are captured per table instead of failing the pool build. Recording is transition-only; a success clears the row. A node referencing a broken table fails at CONNECT with `datasource.lake.table_unavailable` (502, `details.table` + `details.last_error`); the detail tree and `GET …/lake-tables` show the recorded error. **§8C.1 gains the registration pre-flight**: `register` and `importTables` prove a candidate table readable on a scratch connection (view + one-row scan) before storing, refusing with `datasource.validation.lake_table_unreadable` (400, bounded engine text); import pre-flights only not-yet-registered triples, keeping bootstrap re-runs free. |
| 2026-09-08 | v2.21 | 094 pool settings, delete, retirement | **§5 gains the eight tunable pool keys** with units, effective defaults, the layer each default comes from (`dialect` → `server` → HikariCP's own, read from a fresh `HikariConfig` rather than transcribed) and their FLOORS — refused at save with `datasource.validation.properties_invalid`, because `HikariConfig.validateNumerics()` enforces almost all of them by logging a WARN and OVERWRITING, so the row and the screen would otherwise show numbers the pool never uses. Passthrough is unchanged: the eight are what a PERSON is offered, not an allowlist. A field left at its default is not persisted. `GET /datasources/{name}` and `datasources_get` gain a `pool` object (value + unit + source per key). **§5.2 replaces close-at-once with RETIRE-then-close**: a save or delete removes the pool from the map and soft-evicts it (`minimumIdle = 0`, then `softEvictConnections()` — idle close now, in-use close on return, never mid-statement), and a per-instance reaper closes it once drained or at `datapipelines.datasources.retire-ceiling-seconds` ([Configuration §3.26](configuration.md#326-datasource-pools), default = the node query timeout + 30 s) with one WARN and `datapipelines.datasource.pool.hard_closed`. Retiring pools live in a queue, not a name-keyed map. **Reconcile on (re)subscribe** replaces any notion of a retry queue for missed §5.7 invalidation messages: each instance compares its live pools' row versions against the rows whenever the channel (re)subscribes. **§6.2**: the delete guard's scan is now what the UI's Delete dialog ASKS FIRST — in-use renders the referencing nodes and offers no button; unused gets a confirm that names the datasource; the POST re-runs the guard regardless. |
| 2026-09-08 | v2.20 | 089 dp-lake (§G docs) | **New §8C dp-lake** — the shipped lake, documented to the tree: **§8C.1 dp-catalog** (the `lake_tables` registry; `datasource_id` holds the datasource NAME; the 1–9-segment namespace grammar, the `s3://`/`file://`-only total location refusal, the REST surface of rest-api §9.8 and the three `lake_tables_*` MCP tools, the read-only detail tree, pool eviction + the §5.7 invalidation on every write), **§8C.2 the per-table views on connect** (the catalog/schema mapping for one- and two-segment namespaces, the refusal of deeper ones, unconditional `hive_partitioning = true` for Parquet, and the **search-path rule**: `SET search_path` only when ALL tables share exactly ONE namespace — the demo's bare-name choice, documented here and in the SKILL), **§8C.3 registry-backed introspection** (namespaces as schemas, registry rows reported as VIEW with format in remarks, columns as a zero-row select over the view through the DuckDB mapper, nested → STRING + warning, 60 s cache), **§8C.4 the engine limits** (`dialect.memory_limit` defaulting to 25 % of container memory clamped to 64 MiB – 4 GiB, `dialect.threads`, `dialect.temp_directory`, always-on `preserve_insertion_order = false`), **§8C.5 the image-bundled extensions** (`httpfs`/`aws`/`iceberg`/`avro` at `/opt/duckdb/extensions`; LOAD-only with the directory present — no egress — INSTALL+LOAD without it; the iceberg extension loads whenever the registry holds an iceberg table, under any catalog kind), **§8C.6 credentials and addressing** (`none` = `credential_chain`, `password` = KEY_ID/SECRET; `region`/`endpoint`/`url_style`), **§8C.7 the measured Iceberg location rule** (DuckDB 1.5.5.1 cannot `iceberg_scan` a pyiceberg table by its ROOT — register the current metadata FILE; this contradicts the design record, and the tree won), and **§8C.8 the not-in-this-round list** (external catalogs as a registry source, writes, scheduler, dashboards, nested types, Athena). §8A.1 documents the LAKE bootstrap seed (`tables:` / `import_manifest:` / `namespace:` / `only_tables:` and the four parse-time refusals); §4.1's LAKE row gains the §8C pointer and its typed-config reference corrected to §4.2A; §4.2's adapter list gains `LakeDialectAdapter`; §14's LAKE bullet rewritten as shipped. |
| 2026-09-09 | v2.22 | 107 agent probes | **New §7C catalog table statistics** (`datasources_get_table_stats`, MCP-only) — one table's row estimate, indexes and per-column bounds always from the engine's OWN catalog, never a scan: the per-dialect `TableStatsPlan` recipes tabled (`pg_class`+`pg_stats`, `information_schema`, `duckdb_tables()`+`duckdb_constraints()`/`duckdb_indexes()`, post-ANALYZE `sqlite_stat1`, `all_tables`, `sys.partitions`, LAKE `parquet_metadata` footer reads with numeric-aware min/max), `stats_source` naming the catalog or `none`; the statement timeout clamps to 10 s; an unknown table is empty stats, an unknown datasource `datasource.not_found`; a lake partition column reports as the `{kind: "partition"}` pseudo-index and Iceberg reports `none` (documented gap). **New §7D the SQL probe** (`sql_probe`, MCP-only) — ONE classified SELECT/WITH (the conservative denylist; false positives err toward refusal, and the side-effecting-function gap is documented), EXPLAIN captured BEFORE the query so the plan survives the timeout it explains (per-dialect plan table; ORACLE/MSSQL plan-less; DuckDB's `Scanning Files: x/y` → `partitions_scanned`/`partitions_total`, an absent marker an honest null, never y/y), named typed parameters through the pipeline's own binder, `tempdb` refused, the `sql` argument audited as `sql_sha256` + `sql_length`, never verbatim. §7A's "read-only by construction" rule amended to scope itself to the three metadata operations — the new siblings execute statements but never write. |
