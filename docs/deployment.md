# Deployment & Packaging Specification

**Status:** v1.114
**Owner:** datapipelines.co core
**Depends on:** all other specs
**Last updated:** 2026-12-29

---

## 1. Purpose

This spec defines **how datapipelines.co is packaged, distributed, and deployed** in self-hosted environments. The product is open-source and self-hosted; this document covers the artifacts we produce and the deployment patterns we support.

This is **lighter than the core specs** — most operational concerns are the operator's responsibility (we ship the artifact, they run it). We document our artifacts, required infrastructure, configuration surface, and recommended deployment patterns.

---


#### Activity window on first start

Before the first startup with managed settings, check `DATAPIPELINES_UI_ACTIVELY_DEVELOPED_DAYS`
on the importing instance. Supply an integer from 1 to 36500 or keep the default of 14. The first
successful import records the value and its source as the reset baseline. A bad initial value refuses
the import. Correct it and retry. After import, even a malformed deployment override is ignored on
restart. Change the window in **Admin → Configuration**. Only settings with an installed consumer,
a supported control and an editable catalog definition are eligible.

## 2. Design Principles

1. **One artifact, many deployments.** A single Docker image runs in dev, staging, prod. Configuration via env vars + mounted files; no build-time decisions.
2. **Stateless app, externalized state.** The app has no local persistent state. Metadata DB (Postgres) and Redis (result store, idempotency keys, cancellation flags, post-completion event log) are external. H2 staging is per-execution in-memory.
3. **Container-first.** Primary distribution is a Docker image. JVM-only deployments (no container) are supported but secondary.
4. **k8s-native but not k8s-required.** Kubernetes is the recommended target. Docker Compose works for small / single-node deployments. Bare JVM works for development.
5. **Configurable without forking.** Every deployment-relevant knob is an env var or config-file value. Operators do not edit source code to deploy.
6. **Open-source distribution.** The image and JARs are published to public registries / Maven Central. No proprietary distribution channel.

---

## 3. Build Artifacts

### 3.1 Docker image

**Distribution.** This repository does not publish the image to a registry: its workflows are read-only and no script pushes. Build it from a checkout (`./app.sh --start`, or `./gradlew :modules:app:bootJar` and `docker build -t datapipelines:local .`) and point `deploy/compose.local-build.yml` (`IMAGE_TAG`) or the chart's `image.repository` and `image.tag` at it. The reference `deploy/compose.yml` and the chart default to `ghcr.io/datapipelines/datapipelines:1.0.0`, a name nothing in this repository produces.

- **Base image**: `eclipse-temurin:21-jre` (the Ubuntu glibc JRE 21 image, chosen over a smaller alpine base because argon2-jvm loads its native library through JNA, which ships glibc binaries).
- **Layers**: single stage: the boot jar is built on the host (`./gradlew :modules:app:bootJar`) and copied in; the image adds the DuckDB extension bundle, the GraalJS isolate with its pre-installed resource cache, and the third-party notices file.
- **Bundled DuckDB extensions (dp-lake)**: `httpfs`, `aws`, `iceberg` and `avro` for DuckDB core v2.0.1, pre-populated under `/opt/duckdb/extensions/v2.0.1/<platform>/` (`<platform>` = `linux_amd64` or `linux_arm64`, following the build's `TARGETARCH`) and activated by the image's `ENV DATAPIPELINES_DUCKDB_EXTENSION_DIRECTORY` — a LAKE datasource `LOAD`s them from disk and never `INSTALL`s at runtime, so no egress to `extensions.duckdb.org` is needed ([Configuration §3.25](configuration.md)). Adds ~161 MB uncompressed (~52 MB downloaded at build). The eight decompressed binaries (four per platform) are pinned in `deploy/duckdb-extensions.sha256`; the extension build layer runs `sha256sum -c --ignore-missing --strict` before `USER` and refuses a mismatch. `/app/THIRD-PARTY-NOTICES` includes the extensions at their footer commits, their copyrights and licences, and their pinned linked closure: direct and transitive vcpkg ports, the DuckDB core `third_party` components, and code bundled inside ports (the committed closure files and re-pin procedure are described below).
- **Size target**: < 250 MB compressed.
- **User**: non-root `datapipelines`, a system account with fixed ids: UID 999, GID 999 (`groupadd --system --gid 999`, `useradd --system --uid 999`, Dockerfile); the reference chart's application Deployment pins `runAsUser`/`runAsGroup`/`fsGroup` to 999 (`ImageUserPinSpecDriftTest` holds the three equal), and a pod that runs the application under its own numeric user names 999; Compose sets no `user:` and inherits the image account (the egress renderer's no-override rule, §4.3, is unchanged); the chart's `egress-config-render` init container is the one deliberate exception — it runs this image as 65532 with an `fsGroup`-backed `emptyDir`.
- **Entrypoint**: `["java", "-Dpolyglot.engine.userResourceCache=/opt/graaljs/resources", "-jar", "/app/datapipelines.jar"]` (exec form). The image defines no JVM-flags hook: a JVM option variable (`JAVA_TOOL_OPTIONS` and friends) would reach the JVM without one, which is why the shipped deploy files refuse those names (§6.4, §9).

**Bumping DuckDB (the runbook, #781).** The version catalog's `duckdb-jdbc`
(`gradle/libs.versions.toml`) declares the bundled driver version. The runtime token
reads the resolved version; build checks and the drift guard cover the related pins
and detected statements described below. A bump follows these steps in order:

1. **Catalog.** Edit `duckdb-jdbc`. Dependency locking is strict, but a stale lock does not
   always refuse the edit (DEVELOPMENT.md §6.2, #566: a lowered request can resolve to the
   locked higher version). For a raised version, the check that refuses it is the first task
   that resolves the configuration, a compile or test task. Measured 2026-11-13 (#936) with the
   catalog at 1.5.6.0 and one lockfile left at 1.5.5.1, `:modules:lake:test` failed with "Cannot
   find a version of 'org.duckdb:duckdb_jdbc' that satisfies the version constraints …
   {strictly 1.5.5.1} … Dependency version enforced by Dependency Locking", while
   `:modules:lake:dependencies` on the same configuration exited 0 and only marked the line
   `FAILED`. Either way, read the lock diff of step 2.
2. **Locks and verification metadata.** Regenerate every `gradle.lockfile` and
   `gradle/verification-metadata.xml` from a cold `GRADLE_USER_HOME` with CI's cold
   command, as DEVELOPMENT.md §6.2 and §6.3 describe, and review the added checksums.
   What the jar states about the driver follows the resolution with no edit: the
   datasources jar's generated `duckdb-version.properties`, the site's version token and
   `DuckDbVersionTest`'s `PRAGMA version` oracle. **Run the cold command after steps 3–5,
   not before:** it builds `:modules:app:bootJar`, whose `generateThirdPartyNotices` task
   refuses a catalog core that is not the Dockerfile `ARG` ("DUCKDB_CORE_VERSION <old> is
   not the core of the catalog's duckdb-jdbc <new>"), so a run made between the catalog
   edit and step 3 fails there, part-way through writing locks and metadata (#936: its
   output was discarded). The order that works is step 1, steps 3–5, then one complete
   cold run from a new cold home. The metadata writer adds the new driver's jar and pom
   but keeps the old version's `<component>` block: remove that block by hand, so the
   metadata diff is the old component out and the new one in.
3. **Core ARG and checksums.** Set the Dockerfile's `DUCKDB_CORE_VERSION` to the catalog
   version's first three components: the core the driver reports as `PRAGMA version`
   (`v<core>`), which keys the extension repository (the JDBC patch version 404s there).
   In a temporary directory, for each of `linux_amd64` and `linux_arm64` and each of
   `httpfs`, `aws`, `iceberg`, `avro`, fetch
   `https://extensions.duckdb.org/v<core>/<platform>/<name>.duckdb_extension.gz`,
   decompress with `gunzip`, and run `sha256sum` on the **decompressed** file. Write
   sorted `sha256sum -c` lines relative to `/opt/duckdb/extensions` into
   `deploy/duckdb-extensions.sha256`; inspect each binary's final 512 bytes
   (`tail -c 512 <file> | strings`) for its extension repository commit, core and
   platform, and write the four `# <name> commit=<hash>` annotations. Both platforms
   must report the same commit per extension.
4. **Closures.** Refresh each extension's linked closure,
   `deploy/duckdb-extension-ports/<name>.tsv`, at those commits and the core version, as
   DEVELOPMENT.md's third-party notices section describes (#692, #747): the vcpkg port
   closure, direct and transitive, plus the DuckDB core `third_party` code and
   port-vendored code that both binaries' symbols witness.
5. **`CORE` review.** `CORE` in `buildSrc/src/main/kotlin/DuckDbExtensionLicenses.kt` is
   the core tag the inventory's licences were reviewed at, and stays hand-declared: a
   derived tag would claim a review nobody did. Review every new component's `LICENSE`,
   update its licence and the tag, and vendor any new SPDX text from the snapshot named
   in the allowlist. The notices build refuses an ARG that is not the catalog version's
   core, a reviewed core tag other than `v<ARG>`, and a `duckdb` or `duckdb/*` closure
   row naming another core (DEVELOPMENT.md's message list).
6. **The guard's lists and inventory.** On the new driver, run the table-function review in `DuckDbVersionTest`
   with the four verified extensions. Classify each new table function before refreshing other
   catalog expectations. Add a standing refusal for any new function whose access cannot be
   established under the existing lease rules. Run `DriverVersionSpecDriftTest` — it tracks all three driver rows (DuckDB, H2, SQLite), one procedure each. Its red list
   contains detected, non-allowlisted literals that name an old version without dated
   provenance: move each to the new version, or re-word it when the old version was
   the point. Its re-probe list names detected provenance notes and source locations
   that render the version token: rerun each probe on the new version and record the
   result with its new date, or leave the note describing the version it measured.
   Review the tracked-file literal inventory as well: the guard skips binary files
   and files of 4 MB or more, and cannot discover a bare obsolete version unless a
   non-allowlisted DuckDB context names that version somewhere in the tree. Review
   its reasoned ownership exclusions, including generated files, frozen snapshots,
   and the sample-data CLI pins and manifests; those have separate update procedures.
   The guard's bump rehearsal derives its hypothetical from the catalog (the third
   component raised by one, the fourth set to 0), so no bump edits it (#936). Two places
   the red list does not name move too: `ThirdPartyNoticesTest`'s fixtures (the four
   `<name>:v<core>+<commit>` coordinates from step 3's annotations, and the fixture
   literals that copy the committed closures' core, commits and "another version" cases),
   and the agent docs golden under `modules/mcp-server/src/test/resources/docs-golden/`,
   which holds the rendered core version: regenerate it with DEVELOPMENT.md §10.1a's
   command and read the diff — only the version token moves. Re-measure the
   extension-loaded function catalog too, whatever `DuckDbCarrierCatalogTest` says (its
   catalog excludes extension functions): with `httpfs`, `aws`, `avro` and `iceberg`
   loaded from the bundled files at the step 3 commits, list the distinct function names
   with that test's filter and compare them with the previous bump's list; an added name
   that can carry or run SQL is an author-SQL guard change, not a bump.
7. **Posture evidence.** Rerun the dp-lake read-posture evidence harness (spike E9,
   #775) against the new driver and extensions. A changed result is a finding to resolve
   before the bump lands. The harness is not in this tree: it lives with the project's
   private evidence, has its own Gradle build, and is hard-wired to lane 775's container
   names, env file, Gradle home, build directory, ports and scratch paths. Run a COPY,
   never the original: first isolation edits only (those names, paths and ports, so
   nothing of the original run is read or written), then the pin (the driver, and the
   core where it pins extensions), each saved as its own diff. Compare the copy's `CASE`
   lines with the committed transcript: the identities and verdicts match line for line,
   and paths, ports, ids and timings inside a line are volatile.
8. **Prove it.** Run `:modules:app:generateThirdPartyNotices`, the buildSrc licence
   fixtures, `DockerfileDuckDbExtensionPinTest` and `DriverVersionSpecDriftTest`, rebuild
   the jar, and prove one bad sum refuses the image build before building the restored
   pins successfully.

#### 3.1.1 Upgrading a deployment across DuckDB 2.0

For an operator whose running version bundles DuckDB 1.5 and whose next one bundles 2.0. Two things need an answer before the new version serves: what saved SQL does, and what happens to database files. Scratch (tempdb) files are disposable and need nothing.

**Before: saved SQL.**

1. List the pipelines and templates whose SQL runs on DuckDB (a `DUCKDB` or `LAKE` datasource, or a DuckDB tempdb) and that use `~`, `!~` or an arrow lambda (`x -> …`). [Datasources §5.9](datasources.md#59-duckdb-20-and-saved-author-sql) states what each means on 2.0.
2. Run each one, with representative parameter values, on an isolated copy of the deployment under both versions. Compare the rows, not only the status: `~` and `!~` succeed with other rows.
3. Release the rewrite, or the author's confirmation that the new result is the intended one, before the pipeline's next scheduled run.
4. Search the saved SQL of the same pipelines and templates for the word `attach` and the words `import database`, in any case, comments and strings included. A node that runs either statement fails after the upgrade, and so does one whose text merely holds the bare word `attach` ([Datasources §5.8](datasources.md#58-the-author-sql-guard-on-duckdb-and-lake-leases)). Rewrite it before you upgrade.
5. Check each lake's `attach` setting: a location of the form `word:rest` no longer opens ([Datasources §4.2A](datasources.md#42a-connect-time-setup-and-typed-dialect-configuration)).

**Before: database files.** A file written by 2.0 may not open on 1.5:

| File | After 2.0 writes it | On the last 1.5 release |
|---|---|---|
| created by 1.5 | keeps the 1.5 storage format | opens, with 2.0's writes |
| created by 2.0 | storage version 69 | refused: `Trying to read a database file with version number 69, but we can only read versions between 64 and 68` |

1. List every persistent DuckDB file a datasource names, and **every process that opens each one**: each app instance, and any script, notebook or command-line tool outside DP.
2. Stop the writers, run `CHECKPOINT` on each file, close it, and take a backup. Open the backup and read from it before you rely on it.
3. During a rolling upgrade, keep the 1.5 processes off any file 2.0 has created.

**Rolling back.** Restoring the pre-upgrade backup alone loses everything written since.

1. Stop the writers again and **keep a copy of the current files**.
2. A file 1.5 created: open a copy on 1.5.6 and check the rows written after the upgrade are there.
3. A file 2.0 created: with 2.0, `EXPORT DATABASE '<fresh private directory>' (FORMAT parquet)` from the stopped file; with 1.5.6, `IMPORT DATABASE '<that directory>'` into a new, empty file.
4. Compare the two databases: schemas, tables, columns, constraints, indexes, views, sequences, macros, types and every row, the updates and inserts made on 2.0 included. Measured 2026-12-10, all of these survive an export and import. **Comments (`COMMENT ON …`) do not**: the export leaves them out, so apply them again.
5. Point the datasource at the new file only after the comparison. If any object or row did not survive, keep the current file and stay on 2.0.

**`-Duser.timezone=UTC` is normative, not a suggestion.** The type system assumes a UTC JVM: ingest normalizes timezone-aware source values to UTC and treats naive source timestamps as already-UTC ([Type System §8.4](type-system.md#84-timestamp-timezone-normalization)), and every internal `TIMESTAMPTZ` is stored and rendered in UTC. A container whose JVM default zone is anything else silently shifts rendered timestamps. No image entrypoint sets it: every deployment — container, bare JVM or JAR (§3.2, §6.5) — MUST pass `-Duser.timezone=UTC` itself.

Heap and container-memory sizing: §6.6.

**Native thread stacks.** The image sets `GLIBC_TUNABLES=glibc.pthread.stack_cache_size=0` before its build-time
and application JVMs start (#685). This disables reuse of native thread-stack mappings when the JVM hosts the
script isolate. An operator-supplied `GLIBC_TUNABLES` replaces the image value: retain
`glibc.pthread.stack_cache_size=0` when adding other colon-separated tunables. `DockerfileGraalJsPinTest` pins
the declaration and its position before the JVM launches.

### 3.1A Pages store operator image

**Distribution.** `modules/pages-store/Dockerfile` builds the standalone operator and WAL-custodian image from `:modules:pages-store:installDist` (`docker build -f modules/pages-store/Dockerfile -t datapipelines-pages-store:local .`). It never loads `:modules:app` or `:modules:application` classes and never ships on the serving Web classpath.

- **Base image**: `eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70` (Alpine JRE 21 pinned by digest, with native PostgreSQL 16 client tools `postgresql16-client`: `psql`, `pg_basebackup`, `pg_receivewal`, `pg_verifybackup`).
- **User**: non-root `datapipelines`, a system account with fixed ids: UID 999, GID 999 (`groupadd --system --gid 999`, `useradd --system --uid 999`, `modules/pages-store/Dockerfile`); the chart's enrolled `pages-wal-custodian` StatefulSet (`deploy/helm/datapipelines/templates/pages-wal-custodian.yaml`) pins `runAsUser`/`runAsGroup`/`fsGroup` to 999 with `runAsNonRoot: true`.
- **Entrypoint**: `["/opt/dp-pages-store/bin/dp-pages-store"]` (exec form). The image also packages `/opt/dp-pages-store/bin/dp-pages-permit-helper`, the checksummed SQL packs (`write-settlement/v1`, `content-store/v1`, `witness/custody-v1`), and `/opt/dp-pages-store/THIRD-PARTY-NOTICES` generated by `:modules:pages-store:generateThirdPartyNotices`. The image sets no `LOADER_PATH` and no `JAVA_OPTS`. Neither the Compose overlay (`deploy/compose.pages-store.yml`) nor the chart passes `DP_PAGES_STORE_JVM_TMPDIR`: it exists for the host wrapper scripts, and a container already has its own writable `/tmp`.

### 3.2 JAR distribution

- Published to Maven Central: `co.datapipelines:datapipelines-app:{version}`.
- Executable Spring Boot fat JAR (`./gradlew bootJar`).
- Runnable directly: `java -jar datapipelines-app.jar`.

### 3.3 Module artifacts (for embedding)

- Each module published to Maven Central: `co.datapipelines:typesystem`, `co.datapipelines:dag`, etc.
- Allows third parties to embed parts of datapipelines.co in their own products (e.g., use our type system, or our MCP server in a different application).
- Marked "experimental API" until v1.1 stabilizes module boundaries.

### 3.4 Source distribution

- GitHub release per version, with signed tag.
- Source tarball attached to the release.
- Reproducible builds (Gradle lockfile committed, exact JDK pinned via toolchain).

### 3.5 JDBC driver matrix (what ships in the image)

Which drivers are present is a **packaging** property of the artifact, not a configuration one. The licensing rationale and the driver-class lookup live in [Datasources §10](datasources.md#10-jdbc-driver-packaging); this table is the operator's view of the published image.

| Dialect | In the published image? | How to get it otherwise |
|---|---|---|
| `POSTGRES` | Yes (bundled) | — |
| `MSSQL` | Yes (bundled) | — |
| `H2` | Yes (bundled — also the staging engine) | — |
| `DUCKDB` | Yes (bundled) | — |
| `SQLITE` | Yes (bundled) | — |
| `LAKE` | Yes (bundled — the same `duckdb_jdbc` jar as `DUCKDB`) | — |
| `ORACLE` | **No** (OTN license) | Rebuild with `./gradlew -Poracle bootJar`, **or** drop `ojdbc11.jar` into `lib/` |
| `MYSQL` | **No** (GPL-2.0 + FOSS exception, redistribution unverified) | Rebuild with `./gradlew -Pmysql bootJar`, **or** drop `mysql-connector-j.jar` into `lib/` |

**The `lib/` drop-in.** Spring Boot's `PropertiesLauncher` adds every jar in `loader.path` to the application classpath ([Module Structure §5.4.1](module-structure.md)). For the container, mount the DRIVER jar read-only into `/app/lib/`: the image ships that directory empty, `root:root` mode `0555`, and sets `ENV LOADER_PATH=/app/lib,/opt/graaljs` itself: the drop-in directory, then the directory holding the image's JavaScript isolate jar, as one list because a `-Dloader.path` would override the variable, and each entry absolute because a relative entry resolves against the working directory and the image sets no `WORKDIR`. Neither `deploy/compose.yml` nor the Helm chart sets `LOADER_PATH`. For bare JVM, place it in a `lib/` directory beside `datapipelines-app.jar` and start with `-Dloader.path=lib` (relative to the working directory) or an absolute path. This is the no-rebuild path — the operator accepts the driver's license by supplying it.

Registering a datasource whose dialect has no driver on the classpath fails at save time with `datasource.driver_not_loaded` ([Datasources §9](datasources.md#9-validation-rules)) — a deployment/packaging error, not a bad payload. The same payload succeeds after the driver is supplied.

---

## 4. Required Infrastructure

### 4.1 Postgres (metadata DB)

- **Version**: 14+ recommended.
- **Purpose**: persistent storage for pipelines, templates, datasources, executions, audit log.
- **Provisioning**: operator-managed. We support connecting to an existing Postgres instance.
- **Database size**: small (a typical deployment has < 1 GB metadata).

Connection keys (URL, credentials, Hikari pool size) are defined in [Configuration §2 / §3.13](configuration.md#2-required-configuration).

Business V5 is the first Datapipelines migration to install a PostgreSQL extension. The server must make `btree_gist`
available to the database-owning migration login. V5 installs it in `business_auth` if absent and verifies its namespace
and GiST operator classes. A missing extension or an installation in another schema stops the Business upgrade.
Drain and exclude all earlier Business writers before starting the migration. Standalone installations skip Business V5.
[PostgreSQL 16 documentation for btree_gist](https://www.postgresql.org/docs/16/btree-gist.html)

Before upgrading Business to V6, drain and exclude earlier Business processes and verify a compatible checkpoint.
Fence replacement primaries before traffic whenever continuity is unknown. An announced restore keeps applicable
assignment scopes closed until an independent verifier attests the lost history and the current projection. That verifier
and the pre-traffic admission fence are deployment prerequisites for using restored scopes. Continue to use the checkpoint
and downgrade procedure for a fenced rollback. [Metadata DB §7.20](metadata-db.md#720-business-v6-assignment-restore-obligations-and-downgrade)

#### 4.1.1 The metadata database's logins

The database is used through **three logins, and the application is given two of them** (#1236):

| Login | Shipped name | Settings | Who signs in with it |
|---|---|---|---|
| runtime | `dp_runtime` | `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | the application. It reads and writes rows and owns nothing |
| migration | `dp_migrator` | `SPRING_FLYWAY_USER`, `SPRING_FLYWAY_PASSWORD` | the application's startup migrations, and nothing after them. It owns the database |
| administrator | `datapipelines` | `POSTGRES_USER`, `POSTGRES_PASSWORD` | you, and the provisioning step below. **Never given to the application** |

Give each its own password. What each may do, and what startup checks about them, is [Metadata DB §7.9](metadata-db.md#79-the-privilege-split-v70-1236).

**The provisioning step** (`deploy/postgres/provision-roles.sh`) makes the first two logins exist with the passwords you give it and makes the second the owner of the database and everything in it. It touches no row, drops nothing, and is safe to run again: the second run changes nothing. Run it before the first start, after changing either password, and once when upgrading an installation from before the split (§8.3).

- **Compose** runs it for you: the `postgres-roles` service runs before every application start, on a new volume and an old one alike. To run it on its own:
  ```bash
  docker compose -f deploy/compose.yml \
    --env-file deploy/env/defaults.env --env-file deploy/secrets.env run --rm postgres-roles
  ```
- **A database you host** (Kubernetes, systemd, a managed service): run it once, from anywhere that has `psql` 14 or newer and reaches the database, signed in as an administrator:
  ```bash
  PGHOST=<host> PGPORT=5432 PGDATABASE=datapipelines PGUSER=<administrator> PGPASSWORD=<…> \
  SPRING_DATASOURCE_USERNAME=dp_runtime SPRING_DATASOURCE_PASSWORD=<…> \
  SPRING_FLYWAY_USER=dp_migrator SPRING_FLYWAY_PASSWORD=<…> \
    deploy/postgres/provision-roles.sh
  ```
  The administrator does not have to be a superuser. It must own the database and its objects, or be able to give them away, and be able to create roles.

Where the operator's own practice is to create roles another way, do that instead: what matters is the state, and the application refuses to start, naming what is wrong, when it is not the one [Metadata DB §7.9](metadata-db.md#79-the-privilege-split-v70-1236) lists.

**Pages datasource custodian (#1352).** Distinct from both the application runtime login (`dp_runtime`, `SELECT`-only on `public.pages_source_certifications`) and the migration login (`dp_migrator`), the installation designates a datasource custodian through its database access procedure to verify effective read-only authority on customer targets (including ambient principal or enforced read-only mount checks for `credential_kind = 'none'`) and separately authorizes certification in metadata. The deployment role administrator creates or designates a separate restricted custodian metadata login; after migration V85, an authorized provisioning session acting as the configured migration owner grants that login only database `CONNECT`, `USAGE` on schema `public`, `SELECT` and `DELETE` on `public.pages_source_certifications`, column-level `INSERT (incarnation_id, generation, evidence_ref)` on `public.pages_source_certifications`, and column-level `SELECT (name, incarnation_id, generation, is_deleted)` on `public.datasources`. Verify effective privileges including inherited grants, keep login secrets out of change records, and follow [Metadata DB §7.9](metadata-db.md#79-the-privilege-split-v70-1236) for issuance, attribution, cleanup, and widening drains.

**Pages enrollment reader.** After metadata migration V83, run `deploy/postgres/provision-roles.sh pages-enrollment-reader` on the custodian host before first enrollment. Use the installed operator distribution in `DP_PAGES_STORE_HOME`, an absolute `DP_PAGES_STORE_PROFILE` and the administrator's `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER` and `PGPASSWORD`. Set the runtime and migration names from the sample loader instructions below. The administrator must be able to set session authorization and inspect cluster and role identities. Protect the registry directory from other accounts.

Keep the metadata primary on a trusted network. The stock check, provisioning command and enrollment reader use the PostgreSQL JDBC default (`sslmode=prefer`). They can connect without TLS on the shipped Compose network and do not authenticate the server certificate when TLS is available.

Choose a distinct `DP_PAGES_ENROLLMENT_READER_USER` for each database on the server (default `dp_pages_enrollment_reader`). Set that same name independently on the one-shot reader. Mount its JSON login under `/run/secrets/dp-pages/metadata-reader/<reader_credential_ref>`. Compose uses the same `APP_COMPOSE_PROJECT` as the launcher. For Helm set `DP_PAGES_CUSTODY_LOCK_FILE` to the absolute installation lock in the operator-only release directory. Use the same override on every host entry if configured.

To rotate, replace the protected login file, run the same step under exclusion and distribute the new reader mount. Rerun after a metadata restore. Preserve the adjacent `.metadata-reader.json` ownership record outside the restore. A pending creation with an existing role requires operator reconciliation before retry. Check the recorded target and administrator audit history before any manual recovery. Stock deployments skip this command.

**One-shot requirements scan.** Hold host custody through admission. After migration and writer drain, supply `DP_PAGES_INSTALLATION_ID`, a separately pinned `DP_PAGES_ENROLLMENT_READER_USER` and `DP_PAGES_ENROLLMENT_COORDINATES` as closed JSON with host, port, database, public schema and `reader_credential_ref`. Give the reader only the file named by that last reference. Feed a single attempt request over stdin. Send stdout directly to the protected exchange and discard failures.

- Compose uses `docker compose run --rm --no-deps -T pages-enrollment-reader` with the selected project and serving file set. Set `DP_PAGES_ENROLLMENT_READER_MOUNT` to a private directory containing that reference alone. For serving, layer `deploy/compose.pages-enrolled.yml` on the serving files and set `DP_PAGES_RUNTIME_REGISTRY` and `DP_PAGES_RUNTIME_FLEET` to the verified peer copies. Both bind mounts require preexisting sources.
- Helm renders only `templates/pages-enrollment-reader.yaml` with the protected pages.enrollmentReader values. Pin the release to one immutable build with `image.digest` (`sha256:` and 64 lower-case hex digits; the chart then renders `repository:tag@digest`). The launcher refuses a tag-only reference, because a tag can resolve to a different build after enrollment, and requires the first `PAGES_SERVING_IMAGES` entry to equal that repository and digest. Check the Pod UID, actual image ID and the one projected reader key before the private exec. Remove the disposable Pod after the exchange. For serving, set `pages.enrollmentConfigMap` to an immutable generation containing `enrollment.json` and `enrollment.json.admission` and `pages.enrollmentFile` to the peer path. Replace replicas and verify every mounted copy before permitting joins. A running subPath mount retains the previous bytes.

**Enrollment under custody.** From the fenced release checkout run
`deploy/pages/enroll --installation "$DP_PAGES_INSTALLATION_ID"` as the designated
custodian. Keep every join and writer excluded until distribution and readback
finish. Use Bash, Linux, Python 3.11+ at `/usr/bin/python3`, system PyYAML for the
chart, and a Java 21 `JAVA_HOME`. Set `PAGES_STORE_HOME` to the absolute canonical
installDist directory containing `bin/dp-pages-store`. Set `DP_PAGES_STORE_PROFILE`
to the protected operator profile. Keep the profile, lock settings, cluster
credentials and image approvals under the custodian's exclusive control.
Set `DP_PAGES_FLEET_CAPABILITIES_FILE` to the absolute read-only candidate
inventory and set `DP_PAGES_FLEET_CAPABILITIES_SHA256` independently. Pin the
complete proposed serving set in `PAGES_SERVING_IMAGES` as a JSON array, with
the build selected for the reader first. The host obtains each inventory from
that build's packaged reader in inventory mode. The operator uses its own
strict decoder to check the proposed intersection before releasing a request.

- Set `PAGES_DEPLOYMENT=compose` for the local Docker socket and pin
  `APP_COMPOSE_PROJECT`, `IMAGE_TAG` and the corresponding immutable local image IDs
  (`sha256:` plus 64 lowercase hex digits). Use the app launcher's project and
  defaults and secrets files. Verify the resolved image again before admitting
  the pinned serving container. Place only the credential file in the dedicated
  mount directory. Grant the reader group read access to that file.
- Set `PAGES_DEPLOYMENT=helm` for a fenced release. Pin the same absolute
  `PAGES_RELEASE_LOCK` and `DP_PAGES_CUSTODY_LOCK_FILE` for this cluster, namespace
  and release. Provide the absolute `PAGES_KUBECTL` and private `KUBECONFIG`,
  `PAGES_CONTEXT`, `PAGES_NAMESPACE`, `PAGES_NAMESPACE_UID` and `PAGES_READER_SECRET`.
  Point `PAGES_RENDERED_READER` and `PAGES_RENDERED_DEPLOYMENT` at separate single
  YAML documents from the same chart render. Use verified platform references
  of the form `repository@sha256:<digest>` in the protected serving set. Keep
  the image staging record through peer admission. The cluster must report
  the same immutable reference for the running reader. Fence Pod replacement
  and service changes throughout the exchange.

**The demo's sample loader has a login of its own,** `SAMPLE_PG_PROVISION_USER` (`dp_sample_loader`) and `SAMPLE_PG_PROVISION_PASSWORD`. It may create databases and roles, because it restores the sample database and its read-only login, and it has no rights in the metadata database. The service `sample-data-roles` runs `deploy/postgres/provision-roles.sh sample` before the load, and hands it a sample database loaded before the split. Running `provision-roles.sh sample` by hand requires the administrator `PG*` variables, both metadata login names (`SPRING_DATASOURCE_USERNAME` and `SPRING_FLYWAY_USER` — names only, never their passwords), `SAMPLE_PG_PROVISION_USER`, `SAMPLE_PG_PROVISION_PASSWORD`, `SAMPLE_PG_DB` and `SAMPLE_DB_USER`. Before changing any role, membership or owner, the step refuses if either metadata login name is missing, if the loader or the reader matches `SPRING_DATASOURCE_USERNAME`, `SPRING_FLYWAY_USER` or `PGUSER` or matches each other, if `SAMPLE_PG_DB` is `PGDATABASE` or is owned by a metadata login, if an existing loader or reader is a member (directly or transitively) of any of those three protected identities, or if an existing reader holds `SUPERUSER`, `CREATEDB`, `CREATEROLE`, `REPLICATION` or `BYPASSRLS`; a sample database owned by the administrator stays accepted for pre-split hand-over. It relies on PostgreSQL 16, where a login that may create roles may not change roles it did not create; on an older server, do not run the demo beside a metadata database you care about.

A datasource may not reach this database or use the first two logins ([Datasources §5.10](datasources.md#510-the-metadata-database-is-never-a-datasource)). If the database's host answers to more than one name, list the others in `DATAPIPELINES_DATASOURCES_METADATA_HOST_ALIASES`.

#### Peer registry verification

After reading back the durable active generation, publish the exact checked bytes on each serving peer. The independently controlled adjacent file uses the enrollment filename with `.admission` appended. Project both files read-only. Pin `format` 1, the registry’s positive `generation` and lower-case SHA-256 `digest`, the installation and witness UUID strings as `installation_id` and `witness_id`, credential-free `witness_target`, current `epoch` and the original compatibility seed’s `admission` generation. Verify the independent digest before distribution. Use a fresh immutable publication on each generation. Keep ingress drained while coordinates, checksums or peer readbacks differ.

For the dedicated primary set `serving_role` in the protected operator authority, distinct from the witness operator login. The operator emits `role` (the serving login), `system_identifier` and the distinct `participant_primaries` array of protected decimal system identifiers. Determine these from the independent primaries before issuing the file. The runtime reference resolves only inside `/run/secrets/dp-pages/witness`. Mount the named JSON login and the serving process’s trusted TLS roots. The primary probe checks role, storage identity, privileges, durability, head, hash chain and the enrolled requirements. For the single-operator directory, expose the authorized serving view outside the deployment participant restore paths. Admission uses the shared locked read. Keep unmediated custody writes outside serving authority.

For Compose set `DP_PAGES_ADMISSION_MODE=enrolled` independently and use
`DP_PAGES_RUNTIME_REGISTRY` for the protected local peer copy. The launcher
uses the registry and its adjacent receipt, the exact protected fleet and one
serving-only projection. Use `DP_PAGES_RUNTIME_DIRECTORY` for the read-only
journal with its host-owned ordinary socket, or `DP_PAGES_RUNTIME_WITNESS` for
the PostgreSQL login directory. Grant no runtime access to the operator profile,
the authoritative registry or the custody credentials. Keep this selection in
the same deployment records for start, status and stop. Verify both the read-only
mounts and actual serving image ID before restoring ingress.

For Helm on the independent primary set `pages.servingWitnessSecret` to a
deployment-owned immutable Secret containing only `runtime.json` and `root.crt`.
The chart projects the former under the nonsecret `credential_ref` of the
runtime target, which must identify the restricted ordinary role. Keep the
certificate for this exact host separate from metadata restore inputs. Change
enrollment generation or rotate either file only under exclusion. Replace the
projections for all peers and recheck the peer copy and live primary before joins.


#### Before placing a Pages recovery hold

**A shared restore permanently closes ordinary private design access for each affected workspace without a site on this installation.** Inventory every affected workspace first. Include workspaces that never joined and those that joined by saving a private design but have never had a site. Tell their owners before starting. Both stay held across restart. Ordinary design reads and otherwise eligible saves return HTTP 409 `page.recovery_hold`. Reconciliation needs a recovered site in that same workspace. Evidence alone cannot release it, a site in a different workspace cannot release it and the hold prevents creating the first site. This installation has no supported release procedure for either site-less case.

Fence traffic, stop joins and drain participating leases and writers. Keep the same custodian lock through the protected operation. Issue `dp-pages-store hold --workspace <uuid>` for each affected workspace. Verify the hold generation from another peer before taking any restore action. Preserve outstanding operation IDs and the original evidence outside all participant backups. An interrupted or refused command requires continued fencing. Never remove continuity rows or invent a membership to regain access.

#### An interrupted first use, a hold and a disagreement

The first Pages write of a workspace changes the metadata database and the independent witness in turn. A process can stop
between any two of those steps. An enrolled installation answers in one of three ways:

| What a request sees | What happened | What to do |
|---|---|---|
| 503 `page.unavailable` for a short time | A first use or a reservation was interrupted. The metadata record, the witness and the receipts still explain each other | Nothing. Every peer starts over this state. The recovery sweep revisits a workspace it has seen unchanged for its minimum age, finishes or cancels the original operation and logs `event=pages.recovery.tick` |
| 409 `page.recovery_hold` after `dp-pages-store hold` | A deliberate hold, also one placed during a first use. The sweep leaves it idle and writes nothing | Reconcile the workspace. The rules for a workspace without a site above are unchanged |
| 409 `page.recovery_hold` with no hold placed, or a peer that refuses to start | The metadata database and the witness disagree. Typical causes are a restore of one of them alone, a changed row or a receipt of another installation | Fence the installation and follow the restore procedure. The sweep never writes over a disagreement |

If a 503 persists across many ticks, check that every peer can read the witness. Look for `event=pages.recovery.deferred`
for the affected workspace and `event=pages.recovery.tick_failed` for a failed sweep.

**What a restore may leave.** A metadata backup can predate the witness. If it brings back the record of a first use that
the witness has already settled, the workspace answers 409 and the peers refuse to start. The same holds for a confirmed
marker that the witness never saw. Neither is repaired automatically, because the missing effect cannot be told from a
withdrawn one. Place the hold before the restore, as described above. A hold placed while a first use is pending keeps that
operation in the witness, and it stays closed to the sweep. Never edit `first_use_fence`, `first_use_operation_id` or a
marker by hand.

#### Changing between V83 and V84

**V83 and V84 binaries never serve together.** A V83 binary cannot tell the record of a first use from a confirmed marker,
and it refuses to start while the witness holds a pending reservation. This is an exclusive cutover in both directions.

To move to V84:

1. Fence ingress. Drain every V83 reader, writer and scheduled job, and stop every V83 instance.
2. Start V84. It migrates the database. Reopen ingress once every replica has passed its own startup admission.

To return to V83, keep ingress fenced from the first step to the last:

1. Stop new writes and leave V84 running until its sweep has finished every first use and every pending reservation. No row
   of `site_continuity` may have a first-use pair, and no member may be pending in the witness.
2. Check the target before stopping V84:
   - The V83 admission mode and its enrollment pins match this installation.
   - For a stock target, independent deployment records show that the installation was never enrolled and never served a
     mixed fleet, and every Pages operational table is empty. Empty tables alone prove nothing.
   - `DP_PAGES_FLEET_CAPABILITIES_FILE` and `DP_PAGES_FLEET_CAPABILITIES_SHA256` of the V83 fleet cover every retained and
     every staged design.
   - There is no design draft if the target's effective `datapipelines.deployment.authoring-enabled` is `false`. That is
     also the default under `DATAPIPELINES_POSTURE=hardened`.
3. Stop every V84 instance. Take a backup and run the guarded block of
   [Metadata DB §4.108](metadata-db.md#4108-pages-deployment-state-1349-v83) as `dp_migrator`.
4. Start the V83 replicas behind the fence. Reopen ingress only after every one of them has passed its own startup admission.

If a V83 replica refuses to start, keep the fence and start V84 again. Its migration restores the two columns, and the
receipts and effects of every operation are still there. Settle what is pending, then begin again at step 1.

#### Boot maintenance deferred by a Pages hold

On an installation enrolled for Pages, a boot or scheduled datasource write that touches a workspace under a recovery hold, or one whose continuity is pending or unverifiable, is deferred rather than failing the boot. Independent work continues. Each deferral logs one line per pass:

- `event=datasource.bootstrap_deferred` names the bootstrap entries deferred whole, each with its credential resync and lake seed.
- `event=auth.workspace.demo_deferred` means the demo workspace was not created. Its grants, content seed and published endpoints were not created either, so the demo is not advertised. This also happens when a bootstrap entry was deferred.
- `event=lake.managed_sync_deferred` means the managed lake's definition write was deferred, together with its registry backfill and the bulk grant repair. A new workspace still receives the stored managed datasource.
- `event=lake.managed_grant_deferred` lists the Pages members whose missing managed grant waits for a later freshness tick.

To retry, reconcile or recover the affected workspaces first (see the sections around this one). Then restart every replica: the restart reruns the full lake sync, the bootstrap entries and the deferred demo creation. The freshness tick retries missing managed grants only.

#### Pages retirement and journal reconstruction

Keep the authoritative registry and custody history outside every restore domain. Preserve replica copies as independent files. The deployment isolation controller alone publishes the protected operator readback for retirement. The operator command checks the readback against the exact closing registry digest, generation, installation, admission generation, fence and complete peer and binding inventories. Keep the ingress block, revoked writer access and metadata quarantine in force. The controller must verify actual isolation independently before issuing its evidence reference. A failure leaves admission closed. Reissue `dp-pages-store retire --installation <uuid>` with the original operator and target. Retain the permanent receipt, including the original witness coordinates and all reserved participant coordinates in the same generation. Never reuse the retired UUID or a quarantined target.

For loss of derived indexes, use `dp-pages-store restore-witness --installation <uuid>` under a newer custody fence only after isolation and drainage. An interrupted rebuild retains its original held generation. Keep serving peers excluded until their registry copies and journal agree with custody. Successful reconstruction leaves workspaces held. See the independent readback below before any human reconciliation.

#### Pages witness readback for a fenced restore

Run this check as the deployment custodian on the protected operator host. Keep ingress,
joins and writers fenced. Obtain the expected installation, witness and storage identities
from custody outside both participant restore domains. A successful read tells you which
head the configured witness currently selects. Only the independent custody comparison
can establish whether that head predates a restore.

Use the operator distribution built with `:modules:pages-store:installDist`. Mount the
profile and pins read-only. The separate JVM entry below has no enrollment or repair
operation. Its sole argument is an absolute path to the protected pin file. Substitute
the independently recorded values in this directory example.

```json
{
  "installation_id": "525896d1-be94-401e-bfd4-519bc88a010a",
  "witness_id": "cb46736d-0014-401d-b941-1967d82c098f",
  "witness_target": {"kind": "directory", "path": "/srv/witness"}
}
```

On the original custodian host, keep the real path identical to the protected operator
profile. Give the probe read access to the permanent `writer.lock`, `head`, and the
digest-named records in that directory. It takes a shared lock, checks the selected
record’s SHA-256 and both identities, and ignores orphan records. Keep other principals out of that directory
except for the read-only runtime projection below.

**Single-host transition service.** The witness must live outside the participant
restore domains. Use a separate Linux writer account and a distinct serving account.
Use a local filesystem supporting advisory locks, atomic rename and directory fsync.
Provision a writer-owned setgid directory (2750) with a dedicated serving group,
writer-owned permanent `writer.lock` and umask 0027 on all custody commands. Grant
the serving group read-only access to the records and search on that directory.
Give Web a read-only bind of the same canonical path. Keep the rollback fence,
operator profile, custody login and mutation rights outside the serving account.
The runtime uses the protected shared lock for readback and a Unix socket for
ordinary membership, reservation and settlement only. A socket alone confers no
custody rights. Under this model every serving process belongs to the same host.

Compare the selected committed head against the independently protected head
before opening the writer. In the protected copy of the five-field probe output
add `witness_target` from the operator profile. Pass that absolute file name and the
serving principal's host login name to the deployment supervisor. Run as the
witness owner with umask 0177 for startup only if the publisher inherits an ACL
granting the reader access to new regular files. Otherwise use umask 0027.
Keep both the directory and its parent protected from rename by serving users.

```bash
umask 0027
"$JAVA_HOME/bin/java" -cp "$PAGES_STORE_HOME/lib/*" \
  co.datapipelines.pages.store.DirectoryWriter "$checked_head" "$runtime_user"
```

The service replays the protected prefix and checks both UUIDs, sequence, epoch
and digest before binding `ordinary.sock`. Grant only the designated serving
group socket write permission. The service checks Linux peer credentials on each
connection and accepts a single bounded successor with the exact predecessor
and fence. A lost acknowledgement requires independent readback. After an unclean
shutdown, exclude all access, verify the writer has stopped, remove only its
stale socket under custody and repeat the independent history comparison.
Keep the verified installation closed if prefix, epoch, primary or lock identity
is in doubt. Enable no traffic until both ordinary access and denied operator
access have been proven as the actual serving account.


For PostgreSQL, use a separate control database on a primary with independent durable
storage. The schema owner installs the versioned bootstrap from the operator archive
(`witness/v1/bootstrap.sql`) once after verifying role separation, target identity,
schema ownership and server durability. It is outside platform Flyway. Use a
dedicated custody login, the protected profile’s witness credential reference and a
server certificate valid for the configured witness host. Never pass a password
on the command line. Both the operator and serving process use `sslmode=verify-full`.
Install the same witness CA in the custodian account’s `~/.postgresql/root.crt`
and in the serving process’s read-only witness mount as `root.crt`.
Use the actual schema and primary control-system IDs. The participant list includes
metadata and all content servers. The credential reference belongs only in the
deployment profile. The probe opens a read-only transaction and joins the committed
selector and its journal row in one query.

```json
{
  "installation_id": "525896d1-be94-401e-bfd4-519bc88a010a",
  "witness_id": "cb46736d-0014-401d-b941-1967d82c098f",
  "witness_target": {
    "kind": "postgres",
    "host": "primary.example.invalid",
    "port": 5432,
    "database": "witness",
    "schema": "authority"
  },
  "role": "pages_custodian",
  "system_identifier": "135544000001",
  "participant_primaries": ["135544000002", "135544000003"]
}
```

Use the same protected process entry for either backend. Set the first path to the
actual installation directory containing the operator's `lib/` directory.

```bash
export DP_PAGES_STORE_PROFILE=/etc/dp-pages/operator.json
java -cp '/opt/dp-pages-store/lib/*' co.datapipelines.pages.store.WitnessReadback /etc/dp-pages/authority-pin.json
```

An exit of 0 reports one JSON record with `installation_id`, `witness_id`, `fence`,
`sequence` and lowercase `digest`. Compare the entire record against the independently
retained latest head before proceeding. Keep the deployment fenced if any value differs,
the selector or its committed record is missing, the command fails or current history
cannot be proven. An error returns exit 1 with `page.unavailable` on stderr and no
head on stdout. The check has no power to release a hold or reopen ingress.

### 4.2 Redis (result store and coordination)

- **Version**: 6+ recommended.
- **Provisioning**: operator-managed.
- **Purpose** — four distinct workloads share one store:
  1. **Caller results.** Every completed execution's caller result is materialized to Redis and read through the cursor ([REST API §7](rest-api.md#7-result-delivery)). There is no inline-vs-large split.
  2. **Idempotency keys** (`Idempotency-Key` records, retained per `datapipelines.idempotency.ttl-seconds`).
  3. **Cancellation flags** (`dp:cancel:{execution_id}`) — how `DELETE /executions/{id}` reaches the executing instance ([DAG Executor §8.3.1](dag-executor.md#831-the-registry)).
  4. **Post-completion event log**, 1 hour, backing SSE replay ([REST API §10.3](rest-api.md#103-replay-sse-stream)).

Connection keys are defined in [Configuration §2 / §3.1](configuration.md#2-required-configuration); TTL and size limits in [Configuration §3.5](configuration.md#35-results).

#### 4.2.1 Required Redis configuration

**`maxmemory-policy noeviction`.** This is not tuning advice — it is a correctness requirement. Any LRU/LFU eviction policy lets Redis silently discard keys under memory pressure, and every key class above is load-bearing:

- an evicted **result** turns a completed execution into a spurious "expired" 404 before its TTL;
- an evicted **idempotency key** lets a client retry execute the pipeline a second time;
- an evicted **cancellation flag** makes `DELETE /executions/{id}` a no-op, leaving the execution running;
- an evicted **event-log entry** silently truncates SSE replay.

Every key the app writes carries an explicit TTL, so `noeviction` does not leak: the store drains on its own schedule. Under genuine memory exhaustion the app fails loudly (`result.storage_unavailable` on the write path) rather than corrupting semantics quietly.

**Where the password lives (#189, #196).** In the reference compose files the Redis password has one home inside the container: the service's **environment** (`REDISCLI_AUTH`). The healthcheck's `redis-cli` reads it from there, and the server reads its `requirepass` from the same variable through **stdin** — `redis-server -` takes its configuration from standard input, and a `sh -c` wrapper feeds it a heredoc, then `exec`s so `redis-server` stays PID 1. Nothing carries the value on a command line (`docker inspect … {{.Config.Cmd}}` and `ps` inside the container show the variable's NAME only), and nothing writes it to a file. `--maxmemory` and `--maxmemory-policy noeviction` stay on argv; options after `-` are read after stdin and win. The wrapper is `sh`, so the service declares `user: redis` — the image's entrypoint drops privileges only when argv[0] is `redis-server`. Operators: the next `app.sh --start` (or `docker compose up -d`) after this change **recreates** the Redis container; what that loses is exactly what any Redis restart loses (§7: unexpired results, idempotency records, cancellation flags, the event log — all volatile by design).

#### 4.2.2 Sizing

Budget for the peak sum of all four workloads:

```
peak ≈ (datapipelines.result.max-size-bytes × concurrent recent executions)   ← dominant term
     + idempotency keys (small, × datapipelines.idempotency.ttl-seconds window)
     + 1h of post-completion event logs (small, proportional to nodes × executions)
     + cancellation flags (negligible)
```

The result term dominates and is the only one worth arithmetic. Results live for their TTL (`datapipelines.result.ttl-default-seconds`, clamped between ttl-min/ttl-max — [Configuration §3.5](configuration.md#35-results)), so "concurrent recent executions" means executions completed within one TTL window, not executions running right now. Worst case with defaults (100 MB cap, 300 s TTL) is dominated by how many callers actually pull 100 MB results; the practical lever is lowering `result.max-size-bytes` and pointing bulk workloads at `output.target: datasource` instead — the [explicit NOT-goal](rest-api.md#7-result-delivery) of result delivery is bulk data transfer.

512 MB is a reasonable starting point for small deployments; raise it before raising `result.max-size-bytes`.

### 4.3 Network egress

The app must reach:
- Configured datasources (PG, Oracle, MSSQL, MySQL, DuckDB files, SQLite files).
- The metadata Postgres.
- Redis.
- (Optional) OTLP collector, Sentry, KMS — if those features are configured.
- **The managed lake's egress proxy (#845)**, when the lake is enabled and `datapipelines.lake.reads.egress-proxy` is
  set: the managed lake datasource's object-store requests leave through it (DuckDB's `http_proxy`), and the PROXY,
  not the app, reaches the store for them. The app's own S3 client (the boot check's HEADs and PUTs, the writer)
  still reaches the store directly. The reference compose file and Helm chart ship the proxy ON: an Envoy container
  that resets every object-store stream at `datapipelines.lake.reads.egress-max-age-seconds`, so a store that
  trickles cannot hold a reader forever ([Lake §9](lake.md#9-reads); keys in
  [Configuration §3.36](configuration.md#336-managed-lake-dp-lake-785)). Since #862 the shipped proxy's config is
  an ALLOWLIST, not just a cap: it forwards only to ONE store authority — the exact `host[:port]` DuckDB puts on
  the wire for the five non-secret lake values the app reads (`EgressStoreTarget`, the same derivation the managed
  datasource's engine settings and the boot probe use). In virtual-host style the bucket prefixes the host (a
  dotted bucket included); an `https://` store is `host:443` (the CONNECT line always carries the port); a
  declared default port is dropped as the engine drops it (`http://minio:80` is the bare `minio`); a blank endpoint
  is the regional `s3.<region>.<partition DNS suffix>` of the aws, aws-cn (`amazonaws.com.cn`) or aws-us-gov
  partition, and any other region is refused rather than guessed. Every other authority — another host, a
  suffix or prefix of the store's name, the store's host on another port, an IP literal, a trailing dot, a
  leading-zero port, CONNECT or absolute-form GET alike — gets the proxy's own 403, stamped
  `x-dp-egress-refused: store-allowlist`, before any DNS lookup or connect (a form Envoy's HTTP parser refuses
  outright — a port past 65535, a percent-encoded host, CONNECT without a port or with userinfo — gets a 400
  instead, equally unforwarded); the proxy strips that header from every store answer, so the app's boot check
  tells the two 403s apart. `ManagedLakeEgressAllowlistE2eTest` runs this matrix against the shipped image with
  recording destinations: no forbidden destination accepts a connection. The absolute-form URL decides the
  destination: a conflicting or duplicated `Host` header or a destination-override header (`X-Forwarded-Host`,
  `Forwarded`, `x-envoy-original-dst-host`) cannot redirect a request, a store's redirect is passed back to the client, never
  followed, and the `/dp-egress` declaration is answered by the proxy itself on any authority, never forwarded.
  Two forms reach the SAME store and are therefore admitted: a different letter case of the store's name, and
  userinfo on the store's own authority (Envoy drops it). Both compose and the chart render that config with one
  deterministic JVM main (`EgressProxyConfigMain`) reading exactly those five `DATAPIPELINES_LAKE_*` env names plus
  the max-age — the renderer refuses to emit a config on a missing or invalid input (fail-closed), and with the
  lake disabled it renders a deny-only config. The chart's app deployment refuses the four
  `DATAPIPELINES_LAKE_STORAGE_*` alias names while the proxy is enabled: one spelling, one reader. Mechanics: §6.3
  (compose) and §6.4 (chart). An allowlist names a HOST, not an address: the proxy resolves the store's name
  itself, so it trusts the DNS answer for that one name — restrict the proxy pod's sockets with the chart's
  `storeEgress` (§6.4) or your own network policy; the allowlist does not replace it. The proxy writes no access
  log (a request's SigV4 headers never land in one). It publishes no port and holds no
  credential: S3 signing stays in DuckDB. For an `https://` store it sees `CONNECT host:443`; for a plain-`http://`
  endpoint (a MinIO inside your network) it sees the signed requests in clear, which is acceptable only inside the
  deployment's network. Boot refuses with `lake.boot.egress_proxy` when the proxy does not answer, declares another
  max-age, cannot reach the store, or refuses the store itself (its stamped 403: the proxy's allowlist names another
  authority than the app's — a lake value changed on one side only). A temporary accommodation until
  [duckdb-httpfs#519](https://github.com/duckdb/duckdb-httpfs/issues/519) lands.
- **DuckDB's extension repository, for a runtime without the bundled extensions (#1329)**: with
  `datapipelines.duckdb.extension-directory` unset and an extension missing locally (`httpfs`, `aws`, `avro`,
  `iceberg`), the app downloads it directly from `extensions.duckdb.org` when a lake engine is set up — a managed or
  external LAKE datasource, or the append and compaction storage setup. The managed lake's egress proxy does not carry
  this call: the proxy forwards only to the configured store, so it leaves the app directly. The shipped image makes
  none: it bundles the four extensions at build time, and the reference compose file and the default Helm chart use
  those files, with no runtime extension download
  ([Configuration §3.25](configuration.md#325-duckdb-extension-directory-dp-lake)).

The app **does not** require inbound network access beyond the HTTP/MCP ports it serves.

---

## 5. Configuration

**[configuration.md](configuration.md) is the single authority for every configuration key** — YAML path, env var name, default, and description. This spec deliberately does **not** restate key names or defaults: a duplicated default is a default that drifts. What follows is only the operator's startup checklist and the file-mounting mechanics.

Use the exact environment placeholders in [Configuration §5](configuration.md#5-full-applicationyml-template). Most names use upper snake case, but provider, bootstrap, promotion and dashboard settings have explicit exceptions; deriving a name from the YAML path can leave a setting unchanged.

**Before any of this, two variables:** `DATAPIPELINES_ENV` is your organisation's name for this deployment and `DATAPIPELINES_POSTURE` is `development` or `hardened`. A named environment with no posture does not start. [Environments](environments.md) is the page for that decision; [Configuration §3.23](configuration.md#323-environment-and-posture) is the key reference.

### 5.1 What the app requires to start

The app **fail-fasts** on startup if any of the following is missing. Full definitions: [Configuration §2](configuration.md#2-required-configuration).

1. Metadata Postgres: `spring.datasource.url`, `spring.datasource.username`, `spring.datasource.password`, and the login its migrations run as, `spring.flyway.user` and `spring.flyway.password`. Both logins must already exist in the database (§4.1.1).
2. Redis: `datapipelines.redis.host`.
3. `datapipelines.jwt.secret` — internal JWT signing secret.
4. `datapipelines.db.encryption-key` — AES-256 master key for datasource credentials. **There is no fallback source**: no KMS lookup, no auto-generated key file. Lose it and every stored datasource credential is unrecoverable, so it belongs in a secret manager and in the operator's backup plan. (KMS sourcing is a [ROADMAP §2](ROADMAP.md#2-v11-candidates) item.)
5. **At least one authentication method**: a fully-configured OIDC provider under `datapipelines.auth.oidc.providers` (each with `client-id`, `client-secret`, and `issuer-uri`), **or** local password accounts (`datapipelines.auth.local.enabled=true`, [Auth §5A](auth.md#5a-local-password-accounts-optional)). The first admin comes from `datapipelines.auth.bootstrap-admin-email` either way ([Auth §4.4](auth.md#44-bootstrap-admin)). A provider entry whose `client-id` is empty is ignored with a WARN, not counted. The client-id/secret env var names are chosen by the deployment (`GOOGLE_CLIENT_ID`, `OKTA_CLIENT_ID`, …) — they are the one deliberate exception to the derivation rule above.

   **The operator's first-admin story with local accounts** (no IdP): set `datapipelines.auth.bootstrap-admin-email` to the admin address, enable `datapipelines.auth.local.enabled`, and seed the one-time credential — preferably as a pre-computed hash from `./gradlew :modules:auth:hashPassword` into `datapipelines.auth.local.bootstrap-password-hash` (the plaintext form exists for demos). Hand the password to the admin out-of-band; the app forces a change at first login ([Auth §5A.2](auth.md#5a2-seeding-the-first-admin)), and a deployment still running the seeded credential announces itself with a startup WARN. Every account after the first is created by an admin on the user-administration screen — there is no self-registration and no self-service email reset: a forgotten password means an admin resets it there, which issues a new one-time credential under the same forced-change rule. **With outbound mail configured** (`DATAPIPELINES_MAIL_HOST` + `DATAPIPELINES_MAIL_FROM` — any SMTP server, Postmark's included; the nine variables are [Configuration §3.27](configuration.md#327-mail) and `deploy/secrets.env.example` names them) that credential is **emailed to the user** and sys-ops (`DATAPIPELINES_MAIL_OPS_TO`) hears about each new local account or a social member's first verified sign-in ([Auth §5A.8](auth.md#5a8-mail-the-welcome-mail-and-the-new-user-notice)); the admin screen then shows where the password went, not what it was. Mail is on exactly when those two are set — there is no flag — and it then also requires `DATAPIPELINES_AUTH_BASE_URL` (the login URL in the mail).

   **Sign-in without an authenticator is for local development only (#1417).** When `DATAPIPELINES_ENV` is `local`, the posture is `development` and `DATAPIPELINES_AUTH_BASE_URL` names a loopback host, sign-in does not ask for an authenticator and the app says so in one WARN line at startup ([Auth §5B](auth.md#5b-management-authenticator-mfa-1237)). Every other deployment requires one, and `DATAPIPELINES_AUTH_MFA_REQUIRED=false` there refuses startup.

   **Accepted risk: the decision trusts configuration, not the network.** An app that is configured this way but can be reached from other machines serves them without MFA. The shipped `./app.sh --start` is such a case: a bare `APP_HOST_PORT` (the default `8080`) gives a `localhost` base URL while Compose publishes the port on every interface of the host. On a machine that others can reach, do one of these:
   - bind the port to loopback: `APP_HOST_PORT=127.0.0.1:8080`;
   - require the authenticator: `DATAPIPELINES_AUTH_MFA_REQUIRED=true` in `deploy/secrets.env`.

   **Management MFA bootstrap and last-admin recovery (#1237):** outside that local case every management sign-in (local password or OIDC) requires an enrolled TOTP authenticator app ([Auth §5B](auth.md#5b-management-authenticator-mfa-1237)). First-time enrollment and recovery require a single-use 15-minute enrollment authorization token:
   - **First admin (local password):** after the seeded bootstrap admin starts and changes their temporary password at `/auth/mfa/password`, issue the token from the host using the existing app service and `/usr/local/bin/dp-admin`: `docker compose -f deploy/compose.yml exec -T datapipelines dp-admin mfa-bootstrap --bootstrap-admin` (stdout emits only the single-use token; diagnostics go to stderr). Issuing the token ends every open sign-in for that member. Sign in again and enter the token on the new `/auth/mfa/enroll` page within 15 minutes.
   - **First admin (OIDC-only):** sign in once through the configured IdP so the bootstrap admin row is materialized and lands on `/auth/mfa/enroll`, then run `dp-admin mfa-bootstrap --bootstrap-admin` (or `--member <uuid>` for any eligible active human member) on the host. `dp-admin` runs under the existing restricted runtime database login and never creates or elevates users. Issuing the token ends every open sign-in for that member. Sign in again and enter the token on the new `/auth/mfa/enroll` page within 15 minutes.
   - **Subsequent members & assisted recovery:** any enrolled super admin calls `POST /api/v1/auth/mfa/members/{id}/recovery` to reset a member's factor (immediately invalidating all active sessions across replicas) and obtain a 15-minute single-use enrollment token (`Cache-Control: no-store`). If the last super admin loses their authenticator, recover them on the host with `dp-admin mfa-bootstrap --bootstrap-admin` or `dp-admin mfa-bootstrap --member <uuid>`. Issuing the token ends every open sign-in for that member. Sign in again and enter the token on the new `/auth/mfa/enroll` page within 15 minutes.
   - **Encryption key rotation rewrap:** after every replica is running with the new key version as current (for multi-replica rolling restarts, configure the new key everywhere before switching `datapipelines.db.encryption-key-current`), run `dp-admin mfa-rewrap --batch-size 100` until one run exits `0` with stdout `rewrapped=<n> remaining=0 pending=0 current_key_version=<v>`. On exit `0`, stdout prints `rewrapped=<n> remaining=<n> pending=<n> current_key_version=<v>`: `remaining` counts active authenticators still on an older key (run `dp-admin mfa-rewrap` again to rewrap them), and `pending` counts every setup in progress (enrollment or replacement) still open on an older key. Each run first closes the setups on an older key that expired more than a minute ago, waiting for one that is completing at that moment, so a setup leaves `pending` only by completing (its seed is then counted in `remaining`) or by being closed (`pending` above `0` with no failed row is exit `0` — wait until those setups finish or expire, then run `dp-admin mfa-rewrap` again after the minute has passed). Each member's seed is rewrapped in its own transaction. A seed that cannot be opened, resealed or verified is left as it was and passed over; the run then exits `1` with nothing on stdout, and stderr names each such member (`dp-admin: rewrap failed member=<uuid> failure=<class>`) and ends with `dp-admin: rewrap incomplete rewrapped=<n> failed=<n> remaining=<n> pending=<n> current_key_version=<v>`. Seeds rewrapped in that run stay rewrapped. A failed seed keeps `remaining` above `0`, so the old key cannot be retired yet: reset that member's factor with assisted recovery or `dp-admin mfa-bootstrap --member <uuid>` (an inactive factor is no longer counted), then run the rewrap again. Remove an additional version (by deleting its entry from `datapipelines.db.encryption-keys`) only after every replica runs with a newer version as current, one `dp-admin mfa-rewrap` run prints `remaining=0 pending=0`, and every other store in the [shared-key retirement checklist](datasources.md#73-key-rotation) is clear of that version. Version 1 (`datapipelines.db.encryption-key`) stays configured: the shipped `env` provider refuses to start without it.
   - **Exit codes and stdout:** `dp-admin` writes its one stdout line (the token, the rewrap summary, the configuration report, or the JSON object of `config-export`, `config-reset` and `config-rotate-generation`) as its last step. Every command except `config-preflight` writes it only on exit `0`. For those commands a nonzero exit means no usable output was delivered: discard anything that reached stdout and run the command again (a second `mfa-bootstrap` revokes the first authorization; a `config-reset` or `config-rotate-generation` repeated with the same arguments returns the receipt of the change it already made, [§8.2](#82-database-migrations)). `config-preflight` also writes its report on exit `1` when the upgrade would be refused, so read that report ([§8.2](#82-database-migrations)). Exit `1` with an empty stdout means it could not produce a report, and stderr says why. Exit `2` is a usage error. A failure while the command shuts down after its result is one stderr line and does not change the exit code.
   - **Optional Business metadata bootstrap and recovery (#1292):** gated on `DATAPIPELINES_BUSINESS_ENABLED=true` (exits `1` when disabled). `dp-admin` exposes three internal host commands using the restricted runtime database login:
     - `dp-admin business-bootstrap --target <uuid> --operator <id> --evidence <ref> --reason <code> --revision <positive-int>` — valid only while setup is incomplete and no usable administrator exists (an active person with an active, currently valid "business.admin" grant at Business scope); persists only the SHA-256 digest of a 256-bit 10-minute one-time proof, supersedes prior pending bootstrap proofs, and writes only the token to stdout on exit `0`.
     - `dp-admin business-recover --target <uuid> --operator <id> --reviewer <id> --evidence <ref> --reason <code> --revision <positive-int>` — break-glass recovery valid only after prior setup and total administrator loss (zero usable administrators), requiring a reviewer distinct from both operator and target; writes only the 10-minute one-time token to stdout on exit `0`.
     - `dp-admin business-confirm --target <uuid> --revision <positive-int>` — reads the one-time proof token from protected **stdin** only (passing `--proof` or `--token` on argv is refused with exit `2`), rechecks digest/expiry/binding/revision/epoch/administrator predicates under singleton lock, inserts the human principal if absent (identity linking stays separately gated), grants "business.admin" at explicit Business scope, consumes the proof once, and writes `OK` to stdout on exit `0`. A target that is not a person, is disabled or revoked, or already holds an overlapping "business.admin" grant is refused when the proof is issued and again here; a disabled person is never reactivated.
     - **Shared identity provider registry (#1293, V77):** startup imports `datapipelines.auth.oidc.providers` into `public.auth_providers` once (`auth_registry_state.initialized = TRUE`); later restarts never overwrite or resurrect disabled/revoked providers and record startup configuration drift in `auth_registry_state` and `auth_registry_audit`. Keep local management recovery (`datapipelines.auth.local.enabled=true` with an active local super admin) available when disabling or revoking the last active System provider. Disabling or revoking a provider, turning `system_enabled` off, and every Business registry change that ends or restores an authority needs the transition runtime: this build declares none, so those commands answer `503` `transition_runtime_unavailable` and change nothing until a later release registers it (#1293 round 2).
     - **Application entries (#1338, V79 + Business V4):** V79 runs after V78 and Business V4 after Business V3 in the same start-up, with no step or hold of their own. Stop every instance of an earlier version before the first V79 instance starts; its repeatable barrier then refuses them. Every legacy client, redirect and provider binding is kept with zero approvals and zero entries, so after the upgrade an interactive client admits nobody until a System super admin approves its exact origin and return and a Business client manager binds it ([Auth §5.7](auth.md#57-application-entries-1338)); plan that review before the upgrade. Rollback: [Metadata DB §7.18](metadata-db.md#718-rolling-back-v79-publicauth_entry_approvals-auth_system_entries-and-business-v4-1338), refused once any entry closure is recorded.
     - **OAuth grants (#1239, V81 + Business V7):** V81 runs after V80 and Business V7 after Business V6 in the same start-up, with no step or hold of their own. Stop every instance of an earlier version before the first V81 instance starts; its repeatable barrier then refuses them. Both create empty tables only: no client, key or grant exists afterwards and the OAuth routes stay closed. Rollback: [Metadata DB §7.22](metadata-db.md#722-rolling-back-v81-publicoauth_-and-business-v7-1239), refused once an OAuth registration, issuer key, protocol session or closure is recorded.
     - **Upgrade order with Business enabled (#1293 round 5, #1337 V78 + Business V3):** one start-up runs the public migration (V77–V78, committing `public.auth_directory_readiness.phase = 'HELD'`), then the one-time provider configuration import (committed in BOTH standalone and Business-enabled modes, populating `public.auth_provider_namespaces`), then the optional Business migration (V1–V3, binding `business_auth.identity_links` to configured OIDC providers and backfilling legacy Business links individually into `QUARANTINED` email-less bindings in `public.auth_identity_bindings`), and finally privileged reconciliation (`V78__shared_login_directory_reconcile.sql` on the migration login) which verifies bidirectional System/Business inventory counts before releasing `HELD` -> `READY`. Before enabling Business on an installation with legacy links, configure a provider in `datapipelines.auth.oidc.providers` for every issuer those links name: a link with no matching provider stops start-up at V2 while `public.auth_directory_readiness` stays `HELD` for every replica. With Business off, start-up runs V78, the provider import, and reconciliation on proven empty Business inventory; enabling Business later holds readiness during V1–V3 and re-runs reconciliation against the already-imported providers without re-importing. Offline reruns of `V78__shared_login_directory_reconcile.sql` MUST run only under the migration login with all System and Business writers drained/excluded. Stop every instance of an earlier version before the first V78 instance starts and keep it stopped; the hold reasons and repairs are in [Metadata DB §7.17](metadata-db.md#717-rolling-back-v78-publicauth_-shared-login-directory-and-business-v3-1337).
     - Every refused command leaves one `business_auth.audit_events` row with the operator, the reviewer when given, the target and the reason, and never the proof or its digest.

Everything else has a default and is optional. One optional key adds a startup requirement of its own: `datapipelines.scheduler.notifications.enabled=true` (scheduler notification mail, off by default — [Scheduler §2.3](scheduler.md#23-notification-settings-442), #442b) refuses to start, naming the keys, unless the shared mail transport (`datapipelines.mail.host` and `.from`, [Configuration §3.27](configuration.md#327-mail)) and `datapipelines.auth.base-url` (the link every notice carries) are set; under the `development` posture it also sends nothing until `datapipelines.scheduler.notifications.recipient-domains` lists a domain.

### 5.2 Everything else

Optional keys — executor concurrency, staging memory, result TTLs and caps, SSE heartbeat and disconnect grace, rate limits, idempotency TTL, template cache, UI theme, retention windows, observability — are cataloged with their defaults in [Configuration §3](configuration.md#3-optional-configuration-with-defaults). Resolution precedence (env > profile YAML > base YAML, plus the two per-entity runtime overrides) is [Configuration §4](configuration.md#4-precedence).

The keys an operator most often changes at deploy time are `datapipelines.result.max-size-bytes` (Redis sizing, §4.2.2), `datapipelines.executor.max-concurrent-executions-per-instance` and `datapipelines.staging.h2.max-memory-mb` (heap sizing, §6.6), and `datapipelines.executor.execution-timeout-seconds` (the wall clock that bounds any single execution).

#### Log output format — turning JSON on (#337)

`DATAPIPELINES_OBSERVABILITY_LOGGING_FORMAT` decides what stdout carries ([Configuration §3.15](configuration.md#315-observability), [Observability §3.1](observability.md#31-format)): `json` — one structured JSON object per line, the machine-parsed format a log collector wants — or `console`, the human-readable development format. The value is resolved before logging initialises; the set is closed, and a mistyped value **refuses startup** with the offending value named rather than silently falling back. Redaction ([Observability §9.2](observability.md#92-redaction--normative)) runs under both values — there is no format that bypasses it.

What each deploy path resolves **today**, with nothing set beyond what the repo ships:

| Path | Resolves | Because |
|---|---|---|
| `app.sh` deploy, the VPS included | `console` | `deploy/env/defaults.env` sets it; unchanged until the operator moves it. Turn JSON on by setting `DATAPIPELINES_OBSERVABILITY_LOGGING_FORMAT=json` in `deploy/secrets.env` (or the environment the compose stack reads) and redeploying. |
| Raw `docker compose` run | `json` | `deploy/compose.yml` passes `${DATAPIPELINES_OBSERVABILITY_LOGGING_FORMAT:-json}` through. |
| Bare jar (`java -jar`) | `json` | The shipped `application.yml` default. |

A container deployment that turns JSON on changes nothing else: the container runtime already collects stdout, and the JSON line carries `correlation_id`/`execution_id` at the root — the fields an operator quotes in an incident ([Observability §3.3](observability.md#33-correlation-id-propagation)). Log **levels** stay Spring Boot's own `logging.level.*` ([Observability §9.1](observability.md#91-configuration-keys)).

### 5.3 Full config file

Every setting is an environment variable, and `deploy/env/defaults.env` lists all the non-secret ones with their shipped values (`deploy/secrets.env.example` names the rest) — [Environments](environments.md) is the operator's page for what to set and where. Operators who prefer a YAML file can mount `application.yml` at `/etc/datapipelines/application.yml` (configurable via `SPRING_CONFIG_ADDITIONAL_LOCATION`); this is the supported route for **more than one OIDC provider**, whose nested list is awkward as variables. Every key is expressible either as YAML or as its derived env var; the OIDC provider list is a nested structure and is normally supplied as YAML with `${...}` placeholders for the secrets. A complete annotated template is in [Configuration §5](configuration.md#5-full-applicationyml-template).

---

## 6. Deployment Patterns

### 6.1 Single-instance (dev / small team)

One instance handles everything — UI, API, MCP, pipeline execution. Docker Compose or bare JVM.

Suitable for: dev, evaluation, small teams (< 20 users).

### 6.2 Multi-instance horizontal scaling (production)

The application is **stateless** for all CRUD operations, UI, MCP, and auth. Multiple instances run behind a load balancer and serve requests interchangeably.

```
                    ┌─────────────┐
                    │ Load Balancer│
                    └──┬───┬───┬──┘
                       │   │   │
              ┌────────┘   │   └────────┐
              ↓            ↓            ↓
        ┌──────────┐ ┌──────────┐ ┌──────────┐
        │Instance A│ │Instance B│ │Instance C│   ← stateless web/API/MCP/UI
        └────┬─────┘ └────┬─────┘ └────┬─────┘
             │            │            │
             └────────────┴────────────┘
                      │     │
              ┌───────┘     └────────┐
              ↓                      ↓
        ┌──────────┐           ┌──────────┐
        │ Postgres │           │  Redis   │
        │ (shared) │           │ (shared) │
        └──────────┘           └──────────┘
```

**No sticky sessions required.** Each request is independent.

**Client addresses behind the load balancer (`datapipelines.auth.trusted-proxies`).**
Every instance sees the LB's address as `remoteAddr`, so anything keyed or recorded on
it — the per-IP login rate limiter, every audit `source_ip` — collapses to one
deployment-wide value: without configuration, the login budget (default 10/min) is a
single shared bucket any client can exhaust for everyone. Set the key to the CIDRs of
proxies you control (a bare IP is a host CIDR):

```yaml
datapipelines:
  auth:
    trusted-proxies: 10.0.0.0/8   # the LB's network
```

The resolution is spoof-safe: when the direct peer is NOT in the list, the
`X-Forwarded-For` header is ignored entirely — an untrusted peer cannot forge its way
past the limiter by setting it. When the peer IS trusted, the client is the rightmost
header entry that is not itself trusted. Each entry must parse as a CIDR or startup is
refused ([Configuration §3.4/§7](configuration.md#34-auth)) — a typo'd range must not
silently widen proxy trust. The shipped default is EMPTY: a deployment with no proxy
in front behaves exactly as before, and the header stays ignored.

#### What the edge sets, and what it must not touch (188, #188)

The app states its own security posture on **every** response — HTML, JSON, SSE and the
`/mcp` refusal alike — and pins it with tests (`SecurityHeadersTest`, the wire-level case
in `AuthHttpBoundaryTest`, `ApplicationSmokeTest`). What it sends:

| Header | Value | Why |
|---|---|---|
| `Content-Security-Policy` | `default-src 'self'; script-src 'self'; style-src 'self' 'sha256-pgvDUBa4IjFA2yuSJ2cqcyxmNYJMborsd0ORcRv9vw8='; img-src 'self' data:; font-src 'self'; connect-src 'self'; frame-ancestors 'self'; base-uri 'self'; form-action 'self'; object-src 'none'` | Enforced, no `'unsafe-inline'`, no nonce, and — since #195 — no `'unsafe-eval'` on ANY route: every script and stylesheet is a file the app serves. `img-src` names no external host (#197): the OIDC profile picture is fetched server-side by `GET /avatar` from an operator-allowlisted host (`datapipelines.auth.oidc.providers[*].picture-hosts`, [Configuration §3.4](configuration.md#34-auth)), and the page's `<img>` points at the proxy — the provider's picture URL never reaches the browser. **The one exception 188 shipped** (`GET /pipelines/{id}/editor` carried `script-src 'self' 'unsafe-eval'` for Alpine's standard build, owner ruling 2026-09-21) **is retired (#195)**: the editor's page runs Alpine's CSP build (the same 3.14.1, same path — the vendor manifest records the npm tarball), its expressions are pure property paths, and the editor-only policy is deleted; `SecurityHeadersTest` pins the directive's absence on the editor route, and the browser suite's zero-violation collector is the live proof the page needs no eval. `style-src` carries one SHA-256 hash — the exact `<style>` element Cytoscape injects on the editor page at init (`'sha256-pgvDUBa4IjFA2yuSJ2cqcyxmNYJMborsd0ORcRv9vw8='`, printed in full here; it is DERIVED, not typed: `SecurityHeadersTest` computes it from the vendored sheet `SecurityHeaders.CYTOSCAPE_STYLESHEET` carries verbatim, so a Cytoscape bump that changes the sheet goes red rather than silently unblocked); a hash names that sheet and nothing else, so on routes that never load Cytoscape it permits a style element that never occurs, which is what keeps ONE policy for every policed route. `/sitemap.xml` carries no policy (an XML data document; the browser's own viewer is the only style it ever has). |
| `X-Frame-Options` | `SAMEORIGIN` | The product's intent — embedded dashboards on its own origin are on the roadmap; nothing is meant for a foreign frame. `frame-ancestors 'self'` says the same in CSP terms. |
| `X-Content-Type-Options` | `nosniff` | |
| `Referrer-Policy` | `strict-origin-when-cross-origin` | |
| `Permissions-Policy` | `camera=(), microphone=(), geolocation=()` | The product uses none of these. |
| `X-XSS-Protection` | `0` | The legacy filter off, as every current guide recommends; the CSP is the control. |
| `Cache-Control` | `no-cache, no-store, max-age=0, must-revalidate` on authenticated responses; the public site and docs set their own public windows; font files under `/vendor/fonts/`: `max-age=31536000, public, immutable` (kept a year, never re-checked inside it); every other file under `/css/`, `/js/` and `/vendor/`: `no-cache` with an `ETag` that is the SHA-256 of the file's bytes (kept, re-checked on every use, answered `304` when unchanged) | #1023. **A font upgrade gets a new file name**: a browser that holds a font never asks for it again within the year, so new bytes under an old name would not reach it. Add the new file's line to `modules/web/src/test/resources/fonts/font-path-ledger.txt` and never edit or delete a line; `FontPathLedgerTest` fails otherwise, and it needs the repository's git history to do so (a shallow checkout fails it, so CI's `gate` job checks out with `fetch-depth: 0`). **The security chain's own cache headers are not written on a font file** (`SecurityHeaders.cacheControlWriter`): everywhere else, the other static files included, it still writes `no-cache, no-store, max-age=0, must-revalidate` (or the answer's own rule replaces it) with `Pragma: no-cache` and `Expires: 0`, but Chromium reads that `Pragma` as `no-cache` and re-checked every font on every page load, so a font file answers with its one-year `Cache-Control` alone. An error the application answers under `/vendor/fonts/` (a missing name or a family directory: `404`; a `Range` a font file cannot satisfy: `416`; a dot-segment path the security firewall refuses: `400`) is not storable all the same: it carries `no-cache, no-store, max-age=0, must-revalidate`, `Pragma: no-cache` and `Expires: 0`, never the font rule (`FontErrorCacheFilter`). **Stream answers** — every `text/event-stream` route — carry `Cache-Control: no-store, no-transform` and add `X-Accel-Buffering: no` (the framework's `Pragma: no-cache` and `Expires: 0` still ride along); see §6.2B. |
| `Access-Control-Allow-Origin` | `*` on a successful answer (200, 206, 304) of a font file under `/vendor/fonts/` only, beside its year-long `Cache-Control`; never on an answer of 400 or above, never with `Access-Control-Allow-Credentials` | Since #1064: a page of another origin that loads the datapipelines-dashboard client's stylesheet (`/css/datapipelines.css`) fetches its fonts in CORS mode, and without this header the browser refuses every face. The bytes are public and identical for every visitor and any cache keeps the answer a year, so the star is right and an echoed origin would be wrong for the next site. The API's CORS rule is unchanged. An edge must pass the header through and must not add one elsewhere. |

**The app deliberately sends no `Strict-Transport-Security`.** It cannot know it is
behind TLS — it sees plain HTTP from the edge — and an HSTS header on a plain-HTTP
deployment locks a browser out of it. The edge (the reverse proxy / load balancer that
terminates TLS: Caddy, nginx, an ALB) owns it. What the product EXPECTS of any edge in
front of it:

- **HSTS, one year, subdomains included, no `preload`:**
  `Strict-Transport-Security: max-age=31536000; includeSubDomains`. Preload is a
  registry submission the operator makes deliberately for their own domain, not a header
  the product should imply on their behalf.
- **Pass the app's headers through untouched.** An edge MUST NOT weaken
  `Content-Security-Policy` (no rewriting to add `'unsafe-inline'`, no stripping) and
  MUST NOT relax `X-Frame-Options` beyond `SAMEORIGIN` or drop `frame-ancestors`. An
  edge that sets its own `Referrer-Policy` should set the same value, not a looser one.
- **TLS termination and redirect:** HTTP → HTTPS redirect at the edge; the app is reached
  over the private network only. The app never needs to know the public scheme for its own
  redirects: every `Location` it sends is RELATIVE (`/dashboard`, `/login?error=…` —
  `server.tomcat.use-relative-redirects`, #207) and resolves against the origin the browser
  used, so no `X-Forwarded-Proto` handling is required for redirects, and an edge that
  forwards it changes nothing. (Before #207 the container built absolute `http://` Locations
  behind the edge, and the browser refused to follow them: `form-action 'self'` for plain
  forms, mixed content for htmx requests.)
- Forward the client address (`X-Forwarded-For`) and declare the edge in
  `datapipelines.auth.trusted-proxies` — the paragraph above.
- **Pass `Host` through unchanged, and either declare the edge or set the public origin
  (#1237).** Every sign-in step under `/auth/mfa/*` (and the recovery API) refuses a request
  whose `Origin` (or, without one, `Referer`) is not the app's own. Behind the edge the app
  sees `http` while the browser sends `Origin: https://<host>`, so the app needs one of two
  things to recognise its own page:
  - the edge's address in `datapipelines.auth.trusted-proxies` — then, for a request whose
    direct peer is that edge, `https://<the request's own Host>` counts as the app's origin
    (with the port only when `Host` carries a non-default one). The app reads the peer from
    the connection and the host from `Host`; it reads no `X-Forwarded-Proto` or
    `X-Forwarded-Host` for this; or
  - `datapipelines.auth.base-url` set to the public `https` origin.

  **With neither, nobody can complete sign-in**: every MFA step answers 403
  `auth.csrf.invalid`. Each refusal logs one INFO line from `SameOriginGuard` such as
  `CSRF rejected reason=origin_mismatch method=POST path=/auth/mfa/challenge client=203.0.113.7`
  (the reason, method, path and resolved client; never the `Origin` value). An edge that
  rewrites `Host` to an internal name needs `base-url`, because the request's own host is then
  not the one the browser sees.

The reference edge for datapipelines.co lives in its own repository by design; this
section is the contract it implements, not its configuration.

#### How the instances follow the installed settings (#1363)

The settings that PostgreSQL manages are applied by every instance on its own. Each reads them again after a change saved
on it, on a Redis message from another instance, when its Redis subscription returns, and once per
[reconciliation period](configuration.md#338-configuration-refresh-1363). Redis only shortens the wait: with Redis down, a
change arrives within one period. The new values and the revision they belong to change together, so work that starts
during a change sees either the old set or the new one, and never a mixture.

`/ready` also depends on this. `/health` does not, and its three components stay the same.

| Condition | `/ready` | New work | What ends it |
|---|---|---|---|
| Starting: the first read, readback and report are not done | 503 | Not open yet | The first complete round. |
| Degraded: PostgreSQL did not answer, or a value could not be applied or read back | 503 | Scheduled runs that need a managed setting wait and are tried again. Running work goes on with the values it started with. Changes to the settings are refused. | A read, a readback and a stored report that all succeed. The instance keeps trying. |
| Latched: PostgreSQL holds a history this process must not go on with, such as another generation, a lower revision, an altered entry or a release that needs a newer build | 503 | No scheduled run starts from that moment. The scheduler stops for good on this instance and its running executions are cancelled, as in a shutdown | A restart of a compatible build. Repairing the database does not reopen the running process. |

An installation that a newer build has already upgraded in a compatible way does not take the older instances out of
service. They keep running, report the entries they do not know as unknown, and refuse to preview or save a change.

One read, one report, one cleanup and one status answer each take at most 5 seconds of database work, and the wait for a
connection counts. An instance therefore keeps up to 3 connections of its own for them, besides those of
`SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE`: with the default of 10, plan 13 connections per instance under the runtime
login. They use the same address, login and settings as the metadata pool, wait at most 4 seconds for a free connection (less
if the metadata pool waits less), and leave the wait of the metadata pool as it is configured. An instance whose metadata pool
is busy can still confirm its settings.

A reading that disagrees with the installed value is a failed attempt, not a new status: the instance is degraded, and the time
and the deadlines of its last good reading stay.

A crash or a lost network leaves the last status of an instance in place until it expires; then it reads as unknown, and it
is no longer listed after the retention time. An orderly stop removes it at once.

#### What's stateless (any instance serves any request)

- REST API (all CRUD, list, detail, execute endpoints)
- MCP server
- UI (all screens — Thymeleaf server-rendered)
- Auth (JWT sessions, API key validation — both backed by Postgres)
- Template rendering (reads from Postgres, per-instance LRU cache)
- Pipeline validation (reads from Postgres)

#### What's instance-local (tied to the instance that started it)

- **In-flight pipeline executions.** When `POST /pipelines/{id}/execute` hits Instance A, the execution runs on Instance A's JVM (coroutines + per-execution H2 staging). The SSE stream is a direct connection from Instance A to the client.
- **Implication:** if the SSE connection drops mid-execution, there is **no reconnection or resumption path**. Instance A starts a grace timer (`datapipelines.sse.disconnect-grace-seconds`, default 30) and, if the execution has not reached a terminal event by the time it elapses, cancels it — the execution ends `ABORTED` ([REST API §6.8](rest-api.md#68-client-disconnect)). A client that loses its stream should assume the abort and re-execute. This is deliberate: an execution nobody is waiting for must not keep holding source-database connections and staging memory.
- **Cross-instance cancel works anyway.** `DELETE /api/v1/executions/{id}` may land on Instance B, which has never heard of the execution. Instance B writes a Redis cancellation flag; Instance A honors it on its next heartbeat tick or node boundary — worst-case latency ≈ one heartbeat interval ([REST API §10.4](rest-api.md#104-cancel-execution), [DAG Executor §8.3.1](dag-executor.md#831-the-registry)). No sticky sessions are needed for cancellation to be reliable.
- **Completed executions are not instance-local at all.** Results live in Redis for their TTL and are readable from any instance via the cursor ([REST API §7](rest-api.md#7-result-delivery)); execution metadata is in Postgres; the 1-hour event log is in Redis. Only the *running* execution is pinned to one JVM.
- **Instance crash:** loses only that instance's in-flight executions (H2 staging is in-memory and non-recoverable). Their rows are swept to `ABORTED` by the stale-execution sweep (marked `pipeline.execution.instance_lost` once they are older than `datapipelines.executions.stale-timeout-minutes`; every replica runs the idempotent sweep, so no surviving-instance coordination is needed). Completed results and history are unaffected; the lost work must be re-executed.

#### Multi-instance checklist

| Requirement | How |
|---|---|
| Shared Postgres | All instances connect to the same external Postgres. |
| Shared Redis | All instances connect to the same Redis (results, idempotency keys, cancellation flags, event log, datasource pool invalidation, the configuration change message) with `maxmemory-policy noeviction` — §4.2.1. A per-instance Redis breaks cross-instance cancel, result reads and pool invalidation. |
| Identical image | Same Docker image on every instance — design system CSS, JS, templates baked in. |
| DB migrations | Flyway uses Postgres advisory locks — concurrent startup is safe (one runs, others wait). |
| SSE heartbeat | Server sends `: heartbeat` comments every 15s to prevent LB idle-timeout kills. See [REST API §6.6](rest-api.md#66-heartbeat-keepalive) and this section's §6.2B for the hop's own settings. |
| LB idle timeout | Silence limit 60 s or more (the heartbeat is every 15 s), and the total request limit above the longest refresh; see §6.2B. |
| Health checks | `/health` and `/ready` work independently per instance. `/ready` is also 503 while the instance cannot confirm the settings it runs (above). |
| Size per-instance limits by replica count | The execution-slot ceiling `datapipelines.executor.max-concurrent-executions-per-instance` (default 100) is **per instance** (050/R2): N replicas admit **N × the setting** in total against the source databases, and the tempdb heap multiplier of [Configuration §3.2](configuration.md#32-executor) applies per box the same way. Raise replicas with that multiplication in mind, not just the per-instance number. |

### 6.2A Vendored browser assets — provenance and the rebuild recipe (#10 L3a)

Every third-party file under `static/vendor/` is recorded in
`static/vendor/design-system/vendor-manifest.json` — per file: version, sha256, source, licence — and
pinned by the audit tests (`VendoredAlpineAuditTest`, `VendoredHtmxAuditTest`,
`VendoredFontsAuditTest`, …): a served byte that stops matching its recorded hash is a red build,
and so is a manifest entry nobody serves. The manifest also carries the FIRST-PARTY client runtime and
its adapters (`js/datapipelines-dashboard*.js`, the same sha256 discipline — a hand edit must move the
manifest in the same commit).
`generateVendoredAssetNotices` (`:modules:web:generateVendoredAssetNotices`) generates the offline
licence inventory and full texts served at `/vendor/THIRD-PARTY-NOTICES.txt` and copied beside the website export assets.

The vendored set is the design system, Cytoscape with its two extensions and dagre, the Lucide icon sprite, htmx,
Alpine.js and four font families — one manifest block each. No chart library is vendored: the dashboards draw their
charts with the product's own engine (`modules/js-rendered`), first-party code built from this repository (#988).

### 6.2B Streams through a reverse proxy or load balancer

Dashboard refreshes, pipeline executions and the two execution replays are **Server-Sent Events**: one HTTP
answer, produced over seconds or minutes, that a person watches as it happens. Every hop between the application
and the browser can break that — hold the frames to compress them, or cut the connection at a fixed time. The
application cannot see those hops. This section is what each of them must be set to; a host that puts its own
relay in front has one more hop to set the same way.

#### The two headers every stream answer carries

The first byte of every stream answer of the application — `POST /api/v1/pipelines/{id}/execute`, the dashboard
runtime's refresh (`POST /api/v1/dashboards/{id}/runtime/visualizations`), the observed parameter-set evaluation
(`POST /api/v1/parameter-sets/{id}/evaluations`) and the replay (`GET /api/v1/executions/{id}/events`) — carries:

| Header | Value | What it asks a hop to do |
|---|---|---|
| `Cache-Control` | `no-store, no-transform` | `no-store`: no shared or private cache may keep a stream. `no-transform`: no hop may compress or otherwise rewrite it. |
| `X-Accel-Buffering` | `no` | nginx's own signal: flush each frame as it arrives, do not buffer the answer. nginx consumes it; it never reaches the browser. |

The headers are sent on every stream answer, not only on the live ones, and they are not configurable: a stream a
hop holds is broken for every deployment, so a switch to turn them off could only break it. A **pre-stream refusal**
(a 429 before the refresh opens, a 404, a malformed body) is an ordinary JSON envelope on the same route and keeps
the framework's cache headers instead; it carries neither of the two above.

#### What every hop must be set to

| # | Rule | Why |
|---|---|---|
| H1 | No hop may hold the stream answer to pass it on in larger pieces. | A held stream shows nothing until the refresh is over. |
| H2 | No hop may compress the stream. `no-transform` asks for that; a hop that ignores it must be set by hand. | Compression fills its window before it emits anything. |
| H3 | Every hop's limit on **silence** must be 60 s or more, in both directions. | The application sends a heartbeat every 15 s ([REST API §6.6](rest-api.md#66-heartbeat-keepalive)); a shorter limit cuts every quiet refresh. |
| H4 | Every hop's limit on the **whole request** must be above the dashboard's refresh limit (600 s by default, 900 s at most), or the dashboard's `timeouts.refresh_seconds` must be set below the hop's limit. | A platform that ends every request at 30, 60 or 300 s cuts long refreshes at that mark. |
| H5 | The browser must reach the relay (or the application) over HTTP/2 or HTTP/3. | Over HTTP/1.1 a browser opens six connections to one origin; each running refresh holds one. |
| H6 | A platform that cannot pass an answer on as it is produced, or cannot meet H3 or H4, cannot host streams. | The classes and their settings are named in "What to set, hop by hop" below. |
| H7 | H1 to H4 hold on the hop from a relay to the application too. | The same failures, one hop further in. |

#### Measured on 2026-11-23

Measured against a stub upstream that writes 2 KiB first and then one small frame every 200 ms — a shape that
exercises a compression hop's buffer, which a stream with a tiny first write does not. Caddy 2.10.2 and nginx
1.30.7, both run on a workstation; nothing here ran against a cloud load balancer, a content delivery network, an
API gateway or HTTP/2 to the browser, so nothing is claimed about them. The settings below name those two measured
products' directives; their EFFECT on a stream is the measurement, and the directive names come from each vendor's
current documentation, read 2026-11-25.

| Hop in front | The answer carries | Decoded response bytes arrive promptly? |
|---|---|---|
| Caddy 2.10.2, `encode gzip`, with or without `flush_interval -1` | nothing | yes, compressed; bytes arrived throughout |
| the same | `Cache-Control: no-transform` | yes, not compressed |
| nginx 1.30.7 defaults, `gzip on; gzip_types text/event-stream; gzip_min_length 0` | nothing | **no decoded bytes in 4 s** |
| the same | `X-Accel-Buffering: no` | yes, compressed; bytes arrived throughout |
| nginx 1.30.7 defaults, no compression | nothing | yes |

Both proxies closed their upstream request when the client left (6 of 6 runs each). nginx removed `X-Accel-Buffering`
from the answer it passed on, and it still compressed under `no-transform` — the buffering header, not the
`no-transform`, is what nginx reads.

#### What to set, hop by hop

The two measured products (Caddy 2.10.2, nginx 1.30.7) are stated as measurements. Their directive names are from
the vendor's current documentation, read 2026-11-25, with the link; a setting whose effect was not measured is marked
"not confirmed".

**nginx** — the application sends `X-Accel-Buffering: no`, and nginx honours it: the proxy module documents that
buffering is disabled when the upstream passes `no` in `X-Accel-Buffering`, and that `proxy_buffering off` is the
same switch ([ngx_http_proxy_module, `proxy_buffering`](https://nginx.org/en/docs/http/ngx_http_proxy_module.html#proxy_buffering),
read 2026-11-25). A default nginx therefore delivers a stream as it is produced — nothing to change. nginx compresses
a stream only when the operator adds `text/event-stream` to `gzip_types` (the default is `text/html` only), and its
gzip filter does not read `Cache-Control: no-transform` ([ngx_http_gzip_module](https://nginx.org/en/docs/http/ngx_http_gzip_module.html),
read 2026-11-25) — so the application's `no-transform` does not stop nginx from compressing, and a hop that both
compresses and buffers an event stream is the measured "no decoded bytes in 4 s". If a hop in front of nginx strips
the header, or its effect is switched off with `proxy_ignore_headers X-Accel-Buffering`, set BOTH of H1 and H2 on the
stream location — buffering off AND compression off. H2 forbids compressing a stream whether or not it is buffered,
so `proxy_buffering off` alone is not enough once `gzip` would compress the path; the `gzip` directive is a valid
`on`/`off` switch in `http`, `server` and `location` scope (read 2026-11-26), and a `location` carrying `gzip off`
keeps a `server`-level `gzip on` from compressing that path:

```nginx
location /api/v1/pipelines {   # the execute stream path (and every other stream path you serve)
    proxy_buffering off;       # H1 — flush each frame as it arrives, never buffer
    gzip off;                  # H2 — never compress the stream, whatever the server level says
}
```

Exclude the stream from every other configured encoder too — a second compression module, or a CDN in front, is a hop
that must be told the same thing, and a hop you cannot stop from compressing a stream cannot be in front of one (H2).
The deliberately-compressed nginx rows in the measurement table below are the experiment that shows why H2 exists, not
a configuration to copy.

**Caddy** — Caddy streams a `text/event-stream` body as it is written instead of holding it for its
`minimum_length`, and it does not encode a response whose `Cache-Control` carries `no-transform`
([encode directive](https://caddyserver.com/docs/caddyfile/directives/encode), read 2026-11-25). The application's
`no-transform` therefore stops Caddy from compressing a stream, and even when it does compress one it streams the
frames — nothing to change. (`flush_interval` is the
[reverse_proxy](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy#streaming) directive's streaming
option, documented there, read 2026-11-26: a negative value, typically `-1`, is "low-latency mode" that disables
response buffering and flushes after each write, and it is ignored for `text/event-stream`, which Caddy flushes
immediately regardless. The measurement ran with and without it.)

**Anything else** is one of these classes. Each must hold H1–H7, or it cannot be the hop in front of a stream:

| Class | The failure it is known for | How to tell | What to set |
|---|---|---|---|
| Reverse proxy (nginx, Caddy, HAProxy, Envoy, Traefik, …) | Buffering or compression (H1/H2) | No progress, then everything at once | nginx and Caddy above. For the others, disable response buffering and compression for the stream path — not confirmed, consult the vendor's current documentation. |
| Cloud load balancer (AWS ALB/NLB, GCP, Azure, …) | A fixed silence or whole-request limit (H3/H4) | A cut at a round number of seconds | AWS ALB's idle timeout defaults to 60 s and is raised with the `idle_timeout.timeout_seconds` attribute ([Application Load Balancers, load balancer attributes](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/application-load-balancers.html#load-balancer-attributes), read 2026-11-25). The others — not confirmed. |
| Content delivery network (CloudFront, Cloudflare, …) | Buffering, compression (H1/H2) or a fixed whole-request limit (H4) | The same two shapes | Not confirmed — consult the vendor's current documentation. |
| API gateway (AWS API Gateway, Kong, Azure APIM, …) | A fixed integration limit below the refresh limit (H4) | A cut at the gateway's integration limit | Not confirmed — consult the vendor's current documentation. |
| An HTTP/1.1-only edge | Connection exhaustion (H5) | A sixth running refresh will not open | Reach the relay (or the application) over HTTP/2 or HTTP/3. |

#### What a held stream looks like in the product

- **No progress, then everything at once.** The cards stay empty while the refresh runs and fill only when it
  ends — the classic shape of a compression hop filling its window.
- **A cut at a round number of seconds.** The stream dies at 30, 60 or 300 s and the cards go stale. A round number
  is a clue that a hop's whole-request limit (H4) or silence limit (H3) fired — the application's own deadlines are
  a per-dashboard refresh limit and the 15 s heartbeat, neither of which lands on those marks by itself. It is a
  clue, not proof: a hop and a slow query can both cut at the same round mark. The check below separates them.

Either shape points at a hop in front, but on its own it does not exonerate the application — run the check below to
see the frames leave the application as they are produced, which is the one fact the two symptoms do not decide.

#### Check the hop in front in ten seconds

This bounded observation reads a **live** execution's stream and prints only the HTTP status, the MIME type, elapsed
seconds and the count of **complete frames** (a frame ends at a blank line), so a hop that passes frames on is told
apart from one that holds them. It never prints a header, a credential or a payload, and it asks for gzip and lets the
client decompress, so a compression hop is exercised too. It must be a live stream: a completed execution's replay
serves the stored events in one burst and proves nothing about delivery. Make a small pipeline that runs several
seconds and emits progress frames throughout — a chain of a few sequential Postgres nodes, each
`SELECT g AS n FROM generate_series(1, 1) g, LATERAL (SELECT pg_sleep(1)) s`, does — and copy the `Cookie` and
`DP-CSRF-Token` request headers from that pipeline's execute request in your browser's network panel (the execute
route is a POST, so it needs the CSRF double-submit).

```bash
DP=https://your-datapipelines.example
PIPELINE=<id-of-the-small-long-running-pipeline>
COOKIE='dp_session=…; dp_csrf=…'   # the Cookie of the execute request in the network panel
CSRF='…'                           # the DP-CSRF-Token of the same request

curl -sS --max-time 10 --no-buffer -N --compressed \
  -w '%{stderr}status=%{http_code} content_type=%{content_type}\n' \
  -H 'Accept: text/event-stream' \
  -H "Cookie: $COOKIE" \
  -H "DP-CSRF-Token: $CSRF" \
  -H 'Content-Type: application/json' \
  -d '{"parameters": {}}' \
  "$DP/api/v1/pipelines/$PIPELINE/execute" \
| python3 -c '
import sys, time
start = time.time(); buffered = ""; frames = 0
for line in sys.stdin:
    if line.strip() == "":
        if buffered:
            frames += 1
            print(f"{time.time() - start:6.2f}s  frame {frames}")
            buffered = ""
    else:
        buffered += line
print(f"{time.time() - start:6.2f}s  {frames} complete frame(s)")
'
```

The `status=`/`content_type=` line goes to stderr; the frame lines go to stdout. `--max-time 10` is curl's own bound,
not an external `timeout`, so curl writes the status line even when the stream is still open at the ten-second mark —
the one case where a plain `timeout 10 curl` would kill curl before its write-out and lose the status line, while the
pipeline still exits 0 on the Python side. A `curl: (28)` line on stderr ahead of the status line just means the stream
was still open when the bound fired; a `curl: (7)` line means the connection never opened. Read the `status=` line
FIRST, then the frames:

- A hop that passes frames on as they are produced prints `status=200 content_type=text/event-stream` and frames
  throughout the ten seconds, a batch around each node boundary; a `(28)` line ahead of the status means the stream
  outlived the ten-second bound, which is the healthy shape.
- A hop that holds the answer shows one of two shapes. A buffering-only hop sends the status line immediately and
  holds the body: `status=200` and nothing until the buffer fills or the execution ends, then every frame at once. A
  compression hop — the measured nginx-with-gzip shape — holds even the status line: `status=000` (no HTTP answer at
  all, a `(28)` line with zero bytes received) for the whole window, then `status=200` and every frame at once when
  the execution ends and the buffer flushes.
- **Anything else is INCONCLUSIVE, not buffering.** `status=4xx content_type=application/json` is a refused execution
  (a bad pipeline id, a malformed body, an anti-forgery refusal) — check the pipeline id and the two copied headers,
  and read it as a refusal, never as a held stream. `status=000` with a `(7)` line (connection refused) is a transport
  failure, but `status=000` is also the compression hop's shape above — the probe below tells them apart. No `status=`
  line at all is a command that was cut before curl could report (the old `timeout` shape) — fix the command, not the
  hop. A `status=200 content_type=text/event-stream` with zero complete frames is EITHER a held body OR an inactive
  fixture. A short burst of frames that ends with the stream closing on its own (a pipeline that finished in well
  under a second, for example) is insufficient activity, not delivery: it never ran long enough to exercise a hop
  that holds.

To separate a held hop from an inactive fixture, and a transport failure from a compression hop, establish the
source's activity with a bounded probe that does not go through the hop: run the SAME command with `$DP` pointed
straight at the application's own listener (its host address, or `http://127.0.0.1:8080` on the box). Frames there
prove the application is emitting and the hop is the one holding; no frames there either is an inactive fixture or a
transport failure, and the hop test stays INCONCLUSIVE until the source is proven active. The frame count is of
**complete frames** for the same reason: a line read on its own does not establish latency, because a
held answer can trickle bytes that never end a frame — so this waits for each frame's terminating blank line. What it
does not do is separate the hop's buffering from the network between that client and the deployment; a browser and a
second host are still the final word.

### 6.3 Docker Compose (dev / evaluation)

Reference compose file provided in `deploy/compose.yml`. Single instance + Postgres + Redis.

Compose is **one loader of the environment-variable contract**, not the contract itself ([Environments §3](environments.md#3-the-variable-contract)): the same settings drive a bare JAR, systemd, Kubernetes, ECS and Nomad. It reads TWO env files, in this order: `deploy/env/defaults.env`, which is tracked and carries every non-secret default, then `deploy/secrets.env`, which is git-ignored and holds every credential plus this deployment's own overrides (`DATAPIPELINES_POSTURE=hardened`, `DATAPIPELINES_ENV=prod`, the real database URL, the OIDC client).

```bash
docker compose -f deploy/compose.yml \
  --env-file deploy/env/defaults.env \
  --env-file deploy/secrets.env up -d
```

The app service passes **every** `DATAPIPELINES_*` variable the app binds, each with
the same default `application.yml` ships — so a key that works against a host-run app
(by exporting the variable) reaches the container too, and leaving it unset yields the
shipped default. `scripts/compose-env-audit.sh` diffs the compose block against
`application.yml`'s placeholders — and the two tracked env files — and fails on a missing
pass-through, a diverged default, a variable declared in both tracked files or in neither,
or a posture-dependent key passed with a default instead of in the valueless form. It runs
on **every `./gradlew build`**, not when someone remembers to run it.
It also inventories every app-container environment name, refuses JVM code-loading names,
and requires a reasoned allowlist for names outside `DATAPIPELINES_*`, rejecting stale entries.

The compose file also runs `egress-proxy` (#845, §4.3): Envoy pinned by digest, its image's non-root user, all
capabilities dropped, no privilege escalation, no published port, root filesystem read-only. Since #862 its config
is not shipped as text: an `egress-config` RENDERER service — the same app image, started through the same
`PropertiesLauncher` main as the chart's renderer — runs once, reads the six `x-lake-render-env` names (the five
non-secret `DATAPIPELINES_LAKE_*` store keys plus `DATAPIPELINES_LAKE_READS_EGRESS_MAX_AGE_SECONDS`, passed
through with the same defaults the app receives — the audit's check 10 refuses a diverged default and check 11
pins the renderer's inputs to exactly those six), writes `/dp-egress-config/envoy.yaml` into a shared
`egress-config` volume and exits; a missing or invalid input leaves the file unwritten and the renderer failing.
The renderer runs as the app image's own non-root user (no `user:` override; the audit's check 12 refuses one, and
requires the renderer's image to be the app's in both `compose.yml` and `compose.local-build.yml`): the image ships
`/dp-egress-config` owned by that user, so a FRESH volume takes that ownership when the renderer first mounts it.
`egress-proxy` mounts the volume read-only at `/etc/envoy` with `nocopy: true` (check 11 pins the long form) —
without it, a proxy that happened to mount the empty volume first would copy its image's own root-owned
`envoy.yaml` into it and the renderer could not overwrite it. A renderer that cannot write its file refuses with
one `egress_config: cannot write /dp-egress-config/envoy.yaml (...)` line and exit 1; the volume was created by
something else (a pre-release build that rendered as root, or a proxy mount without `nocopy`), and the recovery is to
drop it — it holds nothing but the rendered file: `docker compose down`, `docker volume rm <project>_egress-config`,
`docker compose up -d`. `egress-proxy` is gated
`depends_on: service_completed_successfully`, so a failed render never reaches a running proxy. `helm-check.sh` pins the renderer wiring on both sides. The proxy
still publishes no port and holds no credential, and the app is pointed at it
with the literal `egress-proxy:3128`. The app waits for it to START, not to be healthy: the distroless image has no
shell or HTTP client to run a healthcheck with, so the app's boot check is the readiness gate.

### 6.3A Promotion: a receiver deployment (055)

A second deployment that receives released content from the first ([Versioning §10](versioning.md#10-promotion-ui-driven-separate-use-case)). Both sides are the same image in different postures — there is no separate build.

**On the RECEIVER (e.g. uat):**

```bash
DATAPIPELINES_ENV=uat
DATAPIPELINES_POSTURE=hardened                            # authoring defaults OFF here
DATAPIPELINES_DEPLOYMENT_PROMOTION_SERVER_KEY=<the shared secret>
```

**On the SENDER (e.g. dev):**

```bash
DATAPIPELINES_ENV=dev
DATAPIPELINES_POSTURE=development                         # this is where content is built
DATAPIPELINES_DEPLOYMENT_PROMOTION_TARGET_URL=https://uat.example.com
DATAPIPELINES_DEPLOYMENT_PROMOTION_TARGET_KEY=<the same shared secret>
```

`DATAPIPELINES_ENV` is **your** name for each deployment and nothing branches on it; the receiver records the sender's label as the `source_env` of what it received. `DATAPIPELINES_POSTURE` is what actually changes behaviour — `hardened` defaults `authoring-enabled` to `false`, which is the receiver's whole configuration. A hardened box does not author: setting `DATAPIPELINES_DEPLOYMENT_AUTHORING_ENABLED=true` there **refuses startup** ([Configuration §3.23](configuration.md#323-environment-and-posture)), so a box that must author runs the `development` posture ([Environments §2](environments.md#a-hardened-deployment-does-not-author-786)).

Generate the secret the way every other one here is generated — `openssl rand -base64 32` — and set the identical value on both sides. It is a **bearer credential**: it belongs in `deploy/secrets.env` with the rest of the secrets, never inline in a compose file or a chart's values.

What each setting buys, and what goes wrong without it:

| Setting | Consequence if wrong |
|---|---|
| `posture: hardened` (or an explicit `authoring-enabled: false`) on the receiver | With it `true`, promotion into it is **refused** (`pipeline.promotion.target_is_authoring`) — deliberately, because drafts belong in the authoring environment. Startup also REFUSES on a receiver that already holds drafts, naming them ([Configuration §7](configuration.md#7-config-validation)) |
| A promotion credential on the receiver | **Nothing configured means promotion is refused, always.** Fail closed. Since 091 the credential is a `server`-kind API key an `admin` mints on the receiver's API screen ([Auth §7.7](auth.md#77-key-kinds-and-published-endpoint-bindings)); the older `server-key` config value still works for one release and WARNs at boot |
| `target.base-url` + `target.server-key` on the sender | A base-url without a key **refuses startup**, naming both. A key that does not match the receiver's gets `401 auth.promotion.key_invalid` at push time |
| Matching workspace NAMES on both | Promotion addresses workspaces by name (names are a global namespace; ids are not). A workspace that does not exist on the receiver is `404 workspace.not_found` — create it there first |
| The datasources the promoted pipelines reference, registered on the receiver | Pre-validated before the first step is pushed; a missing one refuses the whole press with `pipeline.promotion.missing_datasources` and leaves the receiver untouched. **Register them with the receiver's own credentials** — a pipeline body never carries environment-specific connection details |
| The RECEIVER's request-body cap, `datapipelines.web.max-request-bytes` (default 2 MiB, at most 64 MiB — [Configuration §3.31](configuration.md#331-web-request-limits)) | Since #523 each STEP of a promotion is one push body (`POST /api/v1/promotion/push`) — one object's releases, or one group's; a step over the receiver's cap is refused `413 request.body_too_large` (`details.limit_bytes`) before anything of it applies, the steps saved before it stay, and the sender's result shows the bytes sent and the limit. Measured 2026-09-28 (#291): the product's whole shipped example content — 40 templates and pipelines across the nyc, trade and lake families — is 73 KiB, 3.6% of the default; its largest document is 5.6 KiB. A single template may hold up to 256K characters (`datapipelines.templates.max-body-chars`), so a step of several near-maximum releases of one template can pass 2 MiB: raise the RECEIVER's key (the sender's cap is not involved). |

**Upgrade order (#523).** The two servers may be upgraded in either order: a sender of this version refuses an older target before the first push with `pipeline.promotion.steps_unsupported` and the upgrade sentence, and a target of this version refuses an older sender's batch whole with `pipeline.promotion.sender_outdated`. Nothing is half-sent either way; promotion resumes when both run this version. An API travels only to a target that reports promotion level 2; a sender lists no API against a level-1 target.

**Minting the receiver's key** (091; the page is `/api-keys` since 179): on the RECEIVER, sign in as a super admin → the avatar menu's **API keys** → New API key → kind **Server** → name it after the sender (`dev → uat`) → copy the plaintext, shown once. Paste it into the SENDER's `DATAPIPELINES_DEPLOYMENT_PROMOTION_TARGET_KEY`. **Rotation:** mint a second `server` key on the receiver, set it in the sender configuration, restart the sender to bind the new credential, then revoke the first key. The receiver does not need a restart for stored-key issuance or revocation. (With the deprecated config value instead: set the new value on both sides and restart both.) The stored credential authenticates as its key identity rather than a human account; offboarding a human does not revoke that promotion credential.

**Direction is one-way by construction.** The receiver validates; it never calls the sender. A compromised receiver cannot reach back into the authoring environment.

**Running two stacks on one machine** (a rehearsal, or CI): `APP_COMPOSE_PROJECT` gives `./app.sh` a second isolated compose project with its own image tag, volumes and containers, and `APP_HOST_PORT` moves its published port off the first one's 8080 (the container port never moves). Both are lane knobs, not app config — that is why neither carries the `DATAPIPELINES_` prefix.

```bash
./app.sh --start                                             # dev, the sender, on :8080
APP_COMPOSE_PROJECT=uat APP_HOST_PORT=8081 ./app.sh --start  # uat, the receiver, on :8081
```

The sender reaches the receiver from INSIDE its container, so `target.base-url` is not the `localhost` URL your browser uses: on Docker Desktop it is `http://host.docker.internal:8081`, and on Linux it is the host's address on the docker bridge. Two compose projects are two networks; a service name from one does not resolve in the other.

### 6.4 Kubernetes (recommended for production)

Reference Helm chart in `deploy/helm/`. Includes:
- `Deployment` (N+ replicas, behind a `Service`; `terminationGracePeriodSeconds: 60` — #251, #277, #266: the `preStop` sleep (5 s) plus the scheduler's admission wait (up to 15 s) plus the drain's flush (up to 20 s) plus Tomcat's graceful shutdown (10 s) plus the persistence drain (up to 10 s) must complete before the pod is killed; the shipped `deploy/compose.yml` sets the matching `stop_grace_period: 60s` — §8.3.2 has the arithmetic).
- Externalized Postgres (managed recommended).
- Externalized Redis (managed recommended).
- `HorizontalPodAutoscaler` (scales on CPU).
- `PodDisruptionBudget` (availability during node drains).
- Management port exposure, all of it OFF by default (the render is unchanged
  until you opt in — [Configuration §3.14](configuration.md#314-framework-wiring-keys)):
  `management.expose` adds the management `containerPort` (from `management.port`, default 9090)
  and pins both `MANAGEMENT_SERVER_*` env entries — including the address opt-open `0.0.0.0` —
  and a headless `Service` (`clusterIP: None`: the scraper targets pod IPs, not a cluster VIP);
  `management.networkPolicy.enabled` adds the chart's one ingress `NetworkPolicy` for the app
  pods — the scraper peers on the management port AND your declared peers on the app port
  (below); `management.serviceMonitor.enabled` adds a `ServiceMonitor` for the headless
  `Service`. Any `extraEnv.MANAGEMENT_SERVER_ADDRESS` / `_PORT` double mapping is refused
  (Kubernetes honours the last duplicate env name silently).
- The managed lake reads' egress proxy (#845, §4.3), ON by default (`lake.egressProxy.enabled`):
  a `Deployment` and `Service` named `<release>-datapipelines-egress-proxy`, with
  their own `app.kubernetes.io/name` (`datapipelines-egress-proxy`), so no selector of the app's
  selects a proxy pod and none of the proxy's selects an app pod; and its own `NetworkPolicy`
  (below). The image is `lake.egressProxy.image` (repository, tag and a required `sha256:`
  digest, the compose file's). Since #862 the pod renders its own config: an init container
  (`egress-config-render`) — the same app image, run once through `PropertiesLauncher` with
  `-Dloader.main=...EgressProxyConfigMain` — writes the Envoy config into a shared `emptyDir`
  volume, and the Envoy container mounts it read-only at `/etc/envoy`. The renderer's inputs are
  `lake.egressProxy.maxAgeSeconds` and the five `DATAPIPELINES_LAKE_*` names, resolved the way the
  app's own environment resolves them: each name is taken from `extraEnv` when set there, else
  from the key of the same name in `existingSecret` (one optional `secretKeyRef` per name — never
  the whole Secret, so no credential reaches the renderer), else left unset (the renderer's
  default or refusal). The app reads `existingSecret` through `envFrom` and `extraEnv` as `env`,
  which wins, so both pods see the same five values; `helm-check.sh` simulates that resolution
  for a Secret-only, an override, a partial and an empty case and, given the renderer jar, runs
  the real renderer on both sides. Exact names only: the four `DATAPIPELINES_LAKE_STORAGE_*`
  aliases and the two egress env names are refused in `extraEnv` while the proxy is enabled; an
  alias held in the Secret reaches only the app, whose boot check then refuses the mismatch. A
  changed render VALUE rolls BOTH pods: the proxy pod template carries a
  `checksum/egress-render-inputs` annotation over the same values the app Deployment reads,
  `existingSecret`'s NAME included. Helm cannot see a Secret's CONTENT: after changing a lake key
  in the Secret, restart both (`kubectl rollout restart deployment/<release>-datapipelines
  deployment/<release>-datapipelines-egress-proxy`). A missing or invalid input fails the init container with a named
  cause (`egress_config: ...` in its log), so the pod never starts Envoy on a partial config —
  fail-closed. With the lake disabled the renderer emits a deny-only config (the proxy still
  caps and refuses everything else), and the app's two env entries
  (`DATAPIPELINES_LAKE_READS_EGRESS_PROXY` = the Service's `name:3128`,
  `DATAPIPELINES_LAKE_READS_EGRESS_MAX_AGE_SECONDS`) come from the same values. While enabled,
  both egress names are refused in `extraEnv`;
  disabled, nothing renders and `extraEnv` may point the app at your own proxy. The proxy pod is
  ready once `GET /dp-egress` (with the `x-dp-egress-check` header) answers. With the lake
  enabled, an app pod that boots before the proxy is ready is refused (`lake.boot.egress_proxy`)
  and restarted by Kubernetes until it is.

**The management `NetworkPolicy` is a complete ingress policy for the app pods** (#712). A
NetworkPolicy that selects a pod isolates that pod for **every** ingress, not only for the ports
its rules name, and the allow rules of all policies selecting the pod are unioned
([Kubernetes: Network Policies](https://kubernetes.io/docs/concepts/services-networking/network-policies/#the-two-sorts-of-pod-isolation)).
A policy that admitted only the scraper would therefore cut the app port off — so the chart's
policy, rendered only with both `management.expose` and `management.networkPolicy.enabled`,
carries two rules, and the render refuses to enable it without either:

1. **Scraper → management port:** one peer per non-empty scraper selector
   (`scraperNamespaceSelector`, `scraperPodSelector`). The two are separate peers, OR'd: a pod in a
   matching namespace OR a matching pod in the app's own namespace. (One peer carrying both a
   `namespaceSelector` and a `podSelector` would be their AND — the Kubernetes rule.) Both empty
   is refused: an empty `from:` admits every source.
2. **Declared peers → app port (8080):** `appIngress.from`, a list of `NetworkPolicyPeer` objects
   (`namespaceSelector` / `podSelector` / `ipBlock`) copied verbatim — typically your ingress
   controller's namespace. Instead of a list, `appIngress.allowAll: true` is the explicit
   acknowledgement that every source may reach the app port; it renders the rule without a
   `from` and prints the acknowledgement as a comment in the rendered policy. Neither set is
   refused; both set is refused as a contradiction. An `ipBlock` of `0.0.0.0/0` is allow-all
   by another name.

Every selector is a full `LabelSelector` object (`matchLabels` / `matchExpressions`), copied
verbatim. A bare label map is refused at render time: it is not a selector, the API schema
rejects it, and an apply path that drops unknown fields would leave an empty selector, which
selects every namespace.

```yaml
management:
  expose: true
  networkPolicy:
    enabled: true
    scraperNamespaceSelector:
      matchLabels:
        kubernetes.io/metadata.name: monitoring
    appIngress:
      from:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: ingress-nginx
```

**With policies you already own.** Policies are additive. If your own policies already select
these pods, they keep every allowance they grant, and the chart's policy adds exactly its
declared peers to that union. It never narrows your policy, and it widens it by precisely
what you declare. To leave an existing stricter app-port policy unwidened, declare no peer it
does not already admit. `allowAll: true` widens the app port to every source. Egress is not
touched (`policyTypes: [Ingress]`): §9's egress policy stays yours. With
`management.networkPolicy.enabled` off (the default) the chart renders no policy for the app
pods; the egress proxy's own policy, below, is a separate object.

**The egress proxy's `NetworkPolicy`** (#845, `lake.egressProxy.networkPolicy.enabled`, ON by
default) selects only the proxy pods and leaves the app's policies untouched. Ingress: only the
app pods (the app `Deployment`'s selector), only on TCP 3128 — the proxy holds no credential,
so this rule is what limits who can use it. Since #862 the config itself is an allowlist — the
proxy 403s every authority but the one derived store authority before contacting any upstream —
so this policy is the second layer on the same premise: the config decides which authorities
are answered at all, and the policy decides which sockets the proxy may open. Declare the
store here too: `storeEgress.to` (a list of `NetworkPolicyPeer` objects, typically an `ipBlock` for the
object store's CIDR) and/or `storeEgress.ports` (a list of `NetworkPolicyPort` objects, e.g.
TCP 443), copied verbatim; the policy then also admits DNS (UDP and TCP 53, to `dnsTo`, empty =
any destination), because the proxy resolves each store host itself. With neither declared,
the proxy's egress is the cluster's (`policyTypes: [Ingress]`). Either way, the app's boot
probe through the proxy to the store proves the path. Peers are refused at render time the way
the management policy's are (a bare label map, an unknown key, an empty peer, a non-list). If
your own egress policy selects the app pods, it must admit TCP 3128 to the proxy pods.

```yaml
lake:
  egressProxy:
    networkPolicy:
      storeEgress:
        to:
          - ipBlock:
              cidr: 10.20.0.0/16
        ports:
          - protocol: TCP
            port: 443
```

**The egress proxy's availability** (#863, `lake.egressProxy.podDisruptionBudget` and
`lake.egressProxy.topologySpreadConstraints`, both OFF by default). The one-replica default renders
exactly what a chart without them renders; raising availability is an operator decision for a
multi-node cluster. Both settings touch only the proxy's pods — the app's own
`podDisruptionBudget` (above) and its pod template are untouched, and the render refuses nothing
about the app.

`podDisruptionBudget.enabled: true` renders one `policy/v1` `PodDisruptionBudget` selecting only the
proxy pods — its selector is the proxy Deployment's own labels, never a value you supply, so it
cannot count or protect an app pod. A budget governs **voluntary evictions through the Eviction
API** (`kubectl drain`, node upgrades), never an involuntary node failure or direct pod deletion.
Deployment rolling updates use the Deployment's update strategy rather than the PDB.
`minAvailable` must be a whole number
at least 1 and **strictly below** `lake.egressProxy.replicaCount`; the render refuses anything else.
The strictness is the deadlock guard: a budget that demands every replica stay up can never be
honoured during the very disruption it exists for, so an enabled `minAvailable: 1` budget on the
one-replica default would refuse every drain of the only node — exactly the single-node upgrade you
least want deadlocked. With two replicas, `minAvailable: 1` keeps one proxy serving through each
drain (§8.3 states what a replaced pod costs a managed read).

`topologySpreadConstraints.enabled: true` adds one constraint to the proxy pod template: across the
`topologyKey` domain (`kubernetes.io/hostname` = one node). With `DoNotSchedule`, `maxSkew` limits
the new pod's domain count relative to the least-populated eligible domain; with `ScheduleAnyway`,
it influences placement preference rather than imposing a hard limit. The constraint's
`labelSelector` is always the proxy's own selector — an
operator-supplied selector is not a chart value, and one naming the app's labels would spread the
wrong workload. `whenUnsatisfiable` decides a cluster too small to satisfy the spread:
`ScheduleAnyway` (the example's choice) places pods anyway — capacity wins over skew;
`DoNotSchedule` leaves the pod Pending when placement would violate the skew. This chart does not
set `minDomains`: one eligible node can hold both replicas even with `DoNotSchedule`. Two pods on
one node provide no node-failure tolerance either way; spread does not require two eligible nodes.
`replicaCount` and `maxSkew` must not exceed 2147483647, their Kubernetes signed 32-bit limit.

```yaml
lake:
  egressProxy:
    replicaCount: 2
    podDisruptionBudget:
      enabled: true
      minAvailable: 1
    topologySpreadConstraints:
      enabled: true
      maxSkew: 1
      whenUnsatisfiable: ScheduleAnyway
      topologyKey: kubernetes.io/hostname
```

Both blocks are render-validated only while enabled: a disabled budget or spread with nonsense
fields renders nothing and is inert, the way the chart's other flags behave. `replicaCount` itself
is validated whenever the proxy is enabled (a whole number of replicas greater than 0, unquoted).

The pod keeps its root filesystem read-only and mounts a disk-backed `emptyDir` at `/tmp`.
This supports JVM native libraries and the default LAKE spill directories. Set
`temporaryStorage.sizeLimit` to bound the volume (empty by default), and set ephemeral-storage
requests/limits through `resources` for the workload. Do not use a memory-backed volume for
large LAKE spills: that would consume the memory budget spilling is intended to relieve.
Each pod has its own volume; Kubernetes removes it with the pod. Size it for concurrent
queries and see [Configuration §3.24](configuration.md#324-lake-datasource-engine-limits-dp-lake)
for explicit paths and cleanup after a process crash. Docker Compose uses the image's writable
`/tmp`; custom read-only deployments must mount a writable temporary directory too.

JavaScript (#8 lane 8b) uses `/opt/graaljs/js-isolate.jar` in the image, selected for the image
platform and checksum-verified at build. `DATAPIPELINES_SCRIPT_JS_ISOLATE_DIR=/opt/graaljs`
must name one directory in the launcher's effective `loader.path` system property or, when
unset, `LOADER_PATH` environment list (the image: `/app/lib,/opt/graaljs`). Startup refuses a
configured directory outside that list or without `js-isolate.jar`; the check never adds a
class-path entry. A bare jar without the isolate starts with JavaScript disabled, said once
at INFO; a JavaScript save/evaluate refuses `script.js.unavailable`, while JSONata works.

The nine JavaScript runtime keys (configuration.md §3.28) are named chart values under
`script.js`: `isolateDir`, `maxHeapMb`, `isolateMemoryMb`, `maxStatements`, `maxAstDepth`,
`maxStackFrames`, `maxOutputBytes`, `maxResultMb`, `maxInputMb` (env
`DATAPIPELINES_SCRIPT_JS_*`, the mechanical camelCase map). All nine default to empty, and an
empty or null value renders NO env entry — the image's own isolate directory and the app's derived
isolate memory stay in force, exactly like the DuckDB pair below; a rendered `""` would override
the image's `ENV` and fail the startup agreement above. `script.js.isolateDir` is not an
arbitrary path: the chart refuses, at render time, any value outside the image's launcher-path
entries (`/app/lib`, `/opt/graaljs`) — the same entries the startup rule admits — and an
`extraEnv` double mapping of any of the nine fails `helm template` like the DuckDB keys do. The
remaining eight keys are operator sizing: the chart renders them verbatim and does not validate
numbers — explicitly supplied zero values render as quoted "0", and an out-of-bound value fails the pod's startup, by name (configuration.md §3.28, §7).

The image pre-installs native resources in the root-owned, read-only
`/opt/graaljs/resources` cache and passes
`-Dpolyglot.engine.userResourceCache=/opt/graaljs/resources`. This is why the read-only root
remains supported: no language resources are installed at runtime. A Docker tmpfs at `/tmp`
must permit native-library mapping (for example `--tmpfs /tmp:rw,exec`); `noexec` fails in JNA
before JavaScript starts. Non-Docker deployments
must pre-install resources for their platform using `JavaScriptResourcesMain` and set the
same cache property before starting with a read-only root.

One Engine per JVM shares its isolate heap across fresh per-evaluation Contexts (8a's measured
D1 arm; author Sources are not cached). The default isolate ceiling is
`pool-size × js.max-heap-mb + 256` MiB (1280 at 4 × 256), outside `-Xmx`; an explicit ceiling
must exceed all pool slots' heaps. A tenant's hard isolate-heap trip can cancel another
tenant's evaluation once; subsequent evaluations rebuild the Engine. Include both heaps in
container sizing; each Context's heap limit is soft.


The two DuckDB operator keys (configuration.md §3.25) are named chart values:
`duckdb.extensionDirectory` (env `DATAPIPELINES_DUCKDB_EXTENSION_DIRECTORY`) and
`duckdb.memoryLimit` (env `DATAPIPELINES_DUCKDB_MEMORY_LIMIT`). Both default to empty, and an
empty value renders NO env entry — the image's own bundled extension directory stays in force, so
LAKE datasources keep their zero-egress `LOAD` behavior; a rendered `""` would override the
image's `ENV` and push every LAKE pool back to `INSTALL`+`LOAD`, which needs egress and a
writable home the read-only root filesystem does not provide. Every other non-secret env key goes
through `extraEnv`; an `extraEnv` key that double-maps either DuckDB key fails `helm template`,
because Kubernetes does not reject duplicate `env` names and would silently honor the last one.
CI renders the chart on every push and pull request: the `gate` job runs `scripts/helm-check.sh`,
a pinned `helm` (version and checksum pin bumped together per DEVELOPMENT.md §10.2) running
`helm lint --strict` plus one hundred forty-one verdicts — defaults render only the managed-egress
environment entries and renderer inputs, with no DuckDB/JavaScript entry or driver volume; both
DuckDB values render exactly their two quoted entries, all nine `script.js` values render exactly their
nine quoted entries (each sizing key alone also renders its explicit zero; null renders no entry), each `extraEnv` double mapping
(the two DuckDB keys, the nine JavaScript keys and the two `MANAGEMENT_SERVER_*` keys) is refused
with the template's own message, a missing `existingSecret`, `extraEnv.LOADER_PATH`, the three JVM option variables and a
`script.js.isolateDir` outside the image's launcher-path entries are refused,
an enabled driver volume renders its read-only mount (with additional PVC/source checks),
and the management block renders nothing by default (no 9090, no `MANAGEMENT_*` env entry, no
`NetworkPolicy`, no `ServiceMonitor`) while `management.expose` renders the four objects — the
management `containerPort`, both `MANAGEMENT_SERVER_*` entries (`0.0.0.0` opt-open), the headless
`Service` and the `NetworkPolicy`, whose parsed rules must admit the scraper peers on the
management port AND the declared peers (or, under `allowAll`, every source) on the app port —
with `management.serviceMonitor.enabled` adding exactly one `ServiceMonitor`, and each of the
policy's refusals (both scraper selectors empty, no app-port declaration, `allowAll` with a
`from`, a bare label map, an unknown or empty peer, a quoted `allowAll`) exercised with its own
message. The egress proxy has its own parsed contract and render cases — defaults, store/DNS
peers, its policy off, the proxy off, the renderer inputs resolved the kubelet's way, and #863's
availability (the two-replica example renders a PDB and a spread whose selectors are the proxy
Deployment's own; signed 32-bit boundaries and disabled-field inertness are pinned; each invalid
availability value is refused with its message) — described under
the proxy bullet above.
Every successful render is also validated `-strict` against the Kubernetes 1.35.0 API
schema (and the CRDs-catalog schema for the `ServiceMonitor`) by a pinned `kubeconform`
(DEVELOPMENT.md §10.2), with every object accounted for. It exits 0 when every case passes,
1 when a chart check fails, and 2 on a tooling failure (a download, a checksum-pin mismatch, a
schema fetch, or a missing python3/PyYAML — never a chart verdict).

The `lib/` driver drop-in (§3.5) is opt-in: set `libVolume.enabled: true` and supply exactly one Kubernetes volume source in `libVolume.source` (for example, `{configMap: {name: drivers}}`); the chart mounts it at `/app/lib` with `readOnly: true`, and a `persistentVolumeClaim` source must itself set `readOnly: true`. Populate the source only through a trusted image, init container or CI-written ConfigMap, never through the app (§9). The default is disabled; an `extraEnv` key naming the launcher path in any spelling the launcher reads (`LOADER_PATH`, `loader_path`, `loader.path`) is refused at render time, and so are `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` and `_JAVA_OPTIONS` (the JVM reads `-D` options from them, and a system property would win over the image's value), so the image's launcher path stays in force against `extraEnv`. Keys inside the `existingSecret` reach the container through `envFrom` and cannot be checked at render time: the Secret holds the §5.1 startup contract and never the launcher path or a JVM option variable.

No sticky session affinity needed. Standard `ClusterIP` service with round-robin or random load balancing.

#### Private Pages startup (#1348)

Keep the deployment enrollment record outside metadata, service data and backups. Establish the installation’s history before selecting the mode. Only an independently verified virgin stock deployment may omit `pages.admissionMode` and use stock. A stock start refuses any enrollment pin. Recover a lost record from the operator’s authoritative history before restarting. An enrolled start is held after migration until the participant verifier ships.

Use the seven independent ceilings in configuration.md §3.39. The chart accepts `pages.maxComponents`, `maxBindings`, `maxRows`, `maxDesignBytes`, `maxProjectedBytes`, `maxResponseBytes` and `deadlineMs` under `pages`. Unset limits use the packaged defaults. For enrolled or multi-image deployments supply the intersection in an operator-created ConfigMap under `inventory.json`. Set `pages.fleetConfigMap`, an absolute `pages.fleetCapabilitiesFile` path and an independent `pages.fleetCapabilitiesSha256` in the release. The launcher mounts only that file read-only. With Compose, use the same absolute path on the host and container and run app.sh with the pair in configuration.md §10.2. The launcher selects deploy/compose.pages-fleet.yml for this mount.

Keep joins and writes closed during fleet changes. Hold the metadata session lock `pg_advisory_lock(4922522634014774066)` on PostgreSQL 16 or newer. Intersect the packaged catalogs and schema and writer ranges of all proposed images. Exclude empty ranges, compare with all retained and staged requirements, then stop every old process and verify its waiting transactions have exited. Install the read-only bytes and independently checked digest. Verify the effective pairs and retained data on each replacement outside service. While a replacement is rejected, keep admission closed through repair or rollback. Reopen only for the checked set after confirming the effective configuration. See configuration.md §10.2 for the operational inputs.

### 6.5 Bare JVM

For development:
```
GLIBC_TUNABLES="${GLIBC_TUNABLES:+${GLIBC_TUNABLES}:}glibc.pthread.stack_cache_size=0" \
java -Duser.timezone=UTC -jar datapipelines-app.jar \
  --spring.datasource.url=jdbc:postgresql://localhost:5434/datapipelines \
  --datapipelines.redis.host=localhost \
  --datapipelines.redis.port=6381
```

`-Duser.timezone=UTC` is required here too (§3.1): every deployment — container, bare JVM or JAR — must pass the flag explicitly.

On glibc, also set the native thread-stack policy from §3.1 before starting Java; setting an environment value
inside an already-running JVM is too late. Keep other required tunables and replace any conflicting stack-cache
entry with `glibc.pthread.stack_cache_size=0`.

Not recommended for production.

### 6.6 Resource sizing

Two numbers matter: JVM heap, and the container memory limit that must contain it.

**Heap.** The dominant consumer is H2 staging — each executing pipeline holds up to `datapipelines.staging.h2.max-memory-mb` (default 1024 MB), or its own `settings.tempdb.config.max_memory_mb` override:

```
heap ≥ (staging max-memory-mb × concurrent executions on THIS instance) + ~512 MB baseline
```

The multiplier is the **per-instance** execution ceiling `max-concurrent-executions-per-instance` (050/R2): every execution runs on exactly one instance, and this instance can legitimately hold the full setting's worth at an unbalanced moment. The default 100 × 1024 MB is the worst case ONE box must absorb — size the container for it (with N replicas behind a round-robin LB the typical share is `setting / N`, but size for the ceiling, not the share; cap the exposure by lowering the setting — or `max-memory-mb` — per box, or scale on smaller per-instance limits). The ~512 MB baseline covers Spring context, Hikari pools, the template cache, and SSE buffers.

Worked example — 4 concurrent executions per instance at the 1024 MB default: `4 × 1024 + 512 ≈ 4.6 GB` heap.

**Container memory limit.**

```
container limit ≈ heap × 1.5
```

The 0.5 covers what the heap number does not: metaspace, code cache, thread stacks, and — significant here — JDBC direct/native buffers, which scale with result-set width and fetch size. A limit set equal to `-Xmx` gets the container OOM-killed by the kernel rather than getting a clean `OutOfMemoryError`, which is strictly worse to diagnose. For the example above: ~7 GB limit.

**The process memory admission (#819).** With a container memory limit set, startup refuses to boot unless
`staging + writer + reader + heap + process-reserve < limit × (1 − memory-headroom)` (no *writer* with the lake off), strictly ([Configuration §7](configuration.md#7-config-validation), the keys in §3.36): *staging* = the most DuckDB staging databases the scratch budget holds open at once × `admission.staging-memory-limit` (2 × 1 GiB at the shipped defaults, also 2 with the lake off); *writer* (#1265) = the most deliveries open at once × each delivery's append writer database, `min(staging-memory-limit, 512 MiB)` (2 × 512 MiB, lake on only); *reader* = `(1 + reads.max-retired-generations) × reads.memory-limit` (2 × 512 MiB, lake on only); *heap* = the JVM's maximum heap; `admission.process-reserve` 1 GiB; `admission.memory-headroom` 0.10. The limit is the smallest finite bound read from the process's cgroup and every ancestor visible under the mount root. On v1, the own cgroup's `memory.stat` field `hierarchical_memory_limit` can supply a tighter inherited limit from above the mount root. On v2, `memory.max` limits above the visible cgroup namespace root are invisible to the process. At the shipped defaults with the lake on, 5 GiB plus the heap must fit in 90 % of the limit; size the container against the actual maximum heap. Lower `scratch-bytes` or `staging-memory-limit`, or raise the limit, if the sum is refused. Every boot logs one line, `process_memory_admission result=admitted|refused|not_compared staging=… writer=… reader=… heap=… reserve=… headroom=… limit=… total=… right_side=…`; a refused boot names each term and its key. With no limit (the shipped `deploy/compose.yml` and the Helm chart set none until `resources.limits.memory` is given) the line says `not_compared` and the boot proceeds. The Helm chart passes the three keys as `memoryAdmission.processReserve`, `.memoryHeadroom` and `.maxRetiredGenerations` (empty = the app's default). The sum covers the engines the product owns: an author's embedded DuckDB datasource has no memory limit of its own and is not counted, nor is a LAKE datasource other than the managed one — size `process-reserve` or the limit for them. The sum models each engine's buffer limit, not the process's measured memory; lane 997 measures that profile ([#819](https://github.com/msabiransari/datapipelines/issues/819)).

**JVM flags.** Either `-XX:MaxRAMPercentage=65` (heap tracks the container limit — preferred for k8s, where limits change without an image rebuild) or an explicit `-Xmx`. Do not set both. Always `-Duser.timezone=UTC` (§3.1).

**Servlet threads (MCP blocking calls).** An MCP `pipelines_execute` call ([MCP Server §6.2.3](mcp-server.md#623-pipelines_execute)) is a **single blocking HTTP request** that holds one servlet thread until the execution reaches a terminal state or `datapipelines.executor.execution-timeout-seconds` (default 600) elapses. Per-user concurrency is bounded (`max-concurrent-executions-per-user`, default 10) but the default Tomcat pool is 200 threads, so on the order of ~20 concurrent long-running MCP callers can saturate it and starve REST/UI traffic on the same instance for minutes. Size `server.tomcat.threads.max` at or above the expected count of simultaneously-blocking MCP executions plus normal REST concurrency, or isolate `/mcp` on its own connector/instance. This is in addition to raising proxy/LB idle timeouts above `execution-timeout-seconds` (MCP Server §6.2.3).

**CPU.** Execution is coroutine-based and largely I/O-bound on source databases; 2 vCPU per instance is a reasonable floor. Scale out on `max-concurrent-executions-per-instance` pressure, not CPU.

### 6.7 Marketing site & in-product docs

Since v1.4 the app serves the marketing site and the documentation itself — the site and the product are ONE deployment (owner decision 2026-08-31). There is no separate static deploy to keep available, and the docs shipped in the jar always match the version running them.

- **`GET /`** — the marketing site (public). Template `templates/site/index.html`, assets under `static/site/**`, referencing the app's vendored design system at `/vendor/design-system/**` (the retired `website/` directory carried a second vendored copy — the app copy is now the single sync target of `scripts/sync-design-system.sh`). The only dynamic fact (the MCP tool count) is a compile-time constant baked at render time; public routes touch no database.
- **`GET /dashboard`** — the signed-in dashboard, moved off `/`. There is no auto-redirect: signed-in users hitting `/` get the marketing page.
- **`GET /docs`, `GET /docs/{slug}`** — the public documentation index and manuals. The running configuration manual combines packaged prose with the installed public setting definitions. Anonymous readers get the public site chrome and signed-in readers keep the application chrome.
- **`GET /mcp-server-for-sql-databases`, `/mcp-server/{engine}`, `/add-mcp-server-to-claude-code`, `/ai-data-pipeline`, `/text-to-sql-agent`, `/compare/{airflow,dbt}`, `/federated-query`** — the intent-cluster pages (073), same shape as `/`: GET-only, anonymous, constant content, no database. See [UI Screens §4.15](ui-screens.md#415-marketing-site-public).
- **`GET /robots.txt`, `GET /sitemap.xml`** — crawler surfaces (073). `robots.txt` is a static file; `sitemap.xml` is generated from the page registry and the packaged doc slugs, with no `lastmod` (145 §7 — a build timestamp on every URL read as "every page changed" on every deploy).
- **Agent documentation.** `/llms.txt` lists the public documents with Markdown links. `/llms-full.txt` includes the installed configuration manual. Individual Markdown twins are available at `/docs/{slug}.md` and by sending `Accept: text/markdown` to `/docs/{slug}`.
- **Marketing cache policy.** `/` uses `Cache-Control: public, max-age=300`. `/site/**` uses a one-hour public lifetime and `Last-Modified` revalidation. The public marketing routes use shared caches. The login rate limiter applies to the login surface (033/D1) and resolves the client address through `datapipelines.auth.trusted-proxies` (§6.2).
- **Cache policy.** The HTML and Markdown configuration manual, `/llms-full.txt` and `/skill/core-configuration.md` send `Cache-Control: no-store`. Fixed title indexes and other anonymous documentation keep their public cache windows. Both site templates render the installed examples as literal data alongside validated documentation links.
- **Cache rollout.** After switching origins, purge cached variants of `/docs/configuration`, including HTML and negotiated Markdown, `/docs/configuration.md` and `/llms-full.txt`. Include cached slug spellings and every cache-key variant. As an alternative, wait 300 seconds from the last cacheable origin response. The new header takes effect when a proxy next contacts the origin. The new `/skill/core-configuration.md` URL has no successful pre-rollout response.
- **Allowlist.** `/` and `/site/**` join the `permitAll` list in `SecurityConfig` with their reasons inline; 073 added the seven cluster-page matchers (enumerated, not globbed), `/docs` + `/docs/*`, `/robots.txt` and `/sitemap.xml`, each with its own comment. Nothing else was widened, and `anyRequest().authenticated()` still closes the list.

#### Search Console and the sitemap (operator note, 073)

Indexing is not automatic and is not a deploy step — it is a one-time verification plus an occasional check.

1. **Verify the domain** in [Google Search Console](https://search.google.com/search-console) (and Bing Webmaster Tools, if you care about it). Use the **DNS TXT** method: it verifies the whole domain including subdomains, and it survives redeploys — an HTML-file method would need the file added to `static/`, which is a code change for a DNS problem. Do this **before** any launch announcement, so the first crawl after the first inbound links is already attributed.
2. **Submit `https://<your-host>/sitemap.xml` once.** It regenerates on every request from the page registry and the packaged docs, so a page added in a later release is in it the moment that release is deployed — there is nothing to resubmit. `/llms.txt` needs no submission anywhere: an agent or an AI crawler fetches it by convention at the root, and it is generated from the same registries, so it is current the moment the sitemap is.
3. **`robots.txt` allows everything**, and deliberately lists no private paths: it is a public file, so naming internal routes in it advertises them. What keeps the private surface private is `SecurityConfig`'s `anyRequest().authenticated()`, not this file.
4. **A self-hosted deployment emits `datapipelines.co` canonicals.** That is deliberate — `rel="canonical"` names the one address that should be indexed, and a private instance asking Google to index it is the failure mode the tag exists to prevent. If you WANT your own deployment indexed under your own domain, change `SITE_ORIGIN` in `modules/web/.../ui/site/SitePages.kt` and rebuild.
5. **What to look at afterwards.** Coverage (are the doc pages indexed?), Performance filtered to `/mcp-server/` (are the engine pages taking their measured queries?), and any Core Web Vitals note. Nothing here needs a schedule; a look a month after launch and a look a quarter later is the whole practice.

**S3/CloudFront cold fallback (kept, drop if it rots unused).** If the app is down but marketing must stay up, the same template renders to static files with facts baked:

```bash
./gradlew :modules:web:websiteExport          # → modules/web/build/website-export/
aws s3 sync modules/web/build/website-export/ s3://YOUR-BUCKET/ --delete
aws cloudfront create-invalidation --distribution-id YOUR_DIST_ID --paths "/*"
```

The export renders `/`-rooted links (`/site/...`, `/vendor/design-system/...`), which the bucket layout mirrors exactly — upload the CONTENTS of `website-export/`, not the folder. S3 static website hosting (or CloudFront with an origin access control) serves `index.html` as the index document. Nothing fingerprinted: keep TTLs short for `index.html` and longer for `vendor/**` (those files change only when the design system is re-vendored). This is an emergency procedure, not a second primary deploy — the app is the primary. The exported pages need nothing the app's `Content-Security-Policy` (§6.2) forbids — no inline script, handler or style; their only `<script>` blocks are JSON-LD data — so the bucket's edge (CloudFront response-headers policy) can and should set the same CSP verbatim; static hosting sends no headers of its own (188).

---

## 7. Persistence & Backup

### 7.1 Metadata DB

- Backup: operator's standard Postgres backup practice (`pg_dump`, managed snapshots, etc.).
- Restore tested regularly by operator (runbook provided).
- **Critical data**: pipelines, templates, datasources (with credentials), audit log.
- **Disposable data**: executions table (can be truncated; only used for history).

#### Certified-source cutover and restore (#1352)

Apply this procedure for any deployment serving DP Pages certified persistent sources, **regardless of whether result sharing is enabled** (cross-link [§7.2 Restoring PostgreSQL or Redis while results are shared](#restoring-postgresql-or-redis-while-results-are-shared), [Metadata DB §4.109](metadata-db.md#4109-pages_source_certifications-1352-v85), and [Metadata DB §7.9](metadata-db.md#79-the-privilege-split-v70-1236)). Neither `write_restore_holds` nor `result_restore_state`, nor a matching site sequence observed by two application replicas reading one primary, can prove that an out-of-band certification withdrawal reached a backup or promotion copy.

1. **Manual target pinning and failover control.** For certified-source serving, the deployment operator pins the runtime metadata endpoint to a manually selected target and disables automatic promotion or routing that could expose an unreconciled target, including client-side failover. Verify the actual backend and failover configuration on every lease taker. Where the operator cannot demonstrate this control, the datasource custodian issues no certifications.
2. **Returning to automatic promotion or retargeting.** Before enabling automatic promotion or retargeting on an unqualified deployment, the custodian withdraws every existing certification pair and the operator verifies an empty `public.pages_source_certifications` register on the active target and every eligible successor. Keep any unverified target (including a newly added or restored copy) excluded from runtime routing. If exclusion or an empty register cannot be verified for every reachable target, stop all lease takers and suppress restart until it can. With shared request admission active, an empty register refuses persistent reads at the final lease check.
3. **Restore and target switch under exclusion.** Before a backup restore or metadata target switch:
   - Drain and stop all lease-taking processes, close existing sessions, and suppress restart.
   - Isolate the candidate target from runtime connections until clearance, including connections from a restarting peer.
   - Apply Pages site-continuity checks alongside this procedure.
   - Under exclusion, the datasource custodian reconciles the candidate target against the restricted external change record, clears inherited certifications, and reissues only independently verified current pairs.
   - Read back the absence of withdrawn pairs and the presence of independently reissued pairs, and confirm the register on a second peer before resuming leases.
   - Record the target identity, reconciliation against each issuance and withdrawal, and clearance in the restricted external change record before manually releasing the endpoint.
4. **Qualified metadata recovery and Pages reconciliation.** On qualified Compose deployments, the private PostgreSQL route and local custody journal belong to the Compose host controller; on Helm, the external database owner enforces connection policy on the actual primary and operates the reference producer while the chart-installed controller verifies its evidence. Qualified use remains held until independent Auth recovery evidence proves that the admitted custodian session writes on the actual primary while returning runtime logins are refused. Where Pages reconciliation applies, keep Pages fenced under independent workspace-wide administrator authority, journal the pending operation, evidence, and hold generations before any hold release, obtain authorized recovery clearance, recheck all applicable clearances under their fences (skipping content and writer-recovery access on metadata-only reconciliation), install and read back new participant generations, consume the evidence, and release the independent Pages witness last. Resume leases only after endpoint clearance, certification checks, and all applicable admissions succeed.

### 7.2 Redis

- **Volatile by design.** Every key is TTL-bounded: results, idempotency records, cancellation flags, the 1-hour event log (§4.2).
- **No backup needed.** A Redis restart loses unexpired results (clients re-execute), unexpired idempotency records (a retry may execute a second time), and pending cancellation flags. All are recoverable by re-running; none is a durable record. The durable records — pipelines, templates, datasources, execution history and `execution_events` — are all in Postgres.
- Persistence (RDB/AOF) is **not required** and not recommended; it buys nothing that a re-run does not.
- **`maxmemory-policy noeviction` is required regardless** (§4.2.1). "Volatile" means TTL-expiring, not evictable — eviction breaks correctness in a way that restart does not, because it happens silently during normal operation.

#### Restoring PostgreSQL or Redis while results are shared

This concerns only a deployment whose policy shares results (#1289); the shipped configuration shares none, and then there is nothing to do here.

Deployments that serve certified Pages sources also follow [the metadata cutover and restore procedure](#certified-source-cutover-and-restore-1352) for PostgreSQL restores, regardless of result sharing.

PostgreSQL and Redis each hold half of a shared result: who may read it, and its bytes. A restore of one of them alone is found by the application. The restore marker no longer matches, so it stops serving what was shared, starts a new restore epoch and serves only what is computed under it (`result.restore_quarantined`, then `result.restore_opened`, [Observability §3.4AC](observability.md#34ac-the-shared-result-events-1289)).

**A restore of both, or a restore nobody can date, can match by accident.** A removal made after the backup is then missing from PostgreSQL while the removed bytes are back in Redis. So after any restore of PostgreSQL, before the first instance starts:

1. Keep every instance stopped.
2. Quarantine the row in the restored database. An empty table needs nothing:

```sql
UPDATE public.result_restore_state SET mode = 'QUARANTINED';
```

3. Delete the cached results from Redis (`dp:cache:*`), or flush it. Results are not a record; callers run the request again.
4. Start the instances. The first one to share a result opens a new epoch. Old execution pages answer `410 result.expired`; new requests compute.
5. Confirm one `result.restore_opened` line with `mode=READY`. `mode=QUARANTINED` means the sharing policy has not confirmed its own state, and sharing stays off until it does.

### 7.3 H2 staging

- **In-memory only**. Per-request. No persistence. No backup. No recovery.

### 7.4 Restore drill

Operators should run a quarterly restore drill: restore metadata DB from backup to a sandbox instance, verify pipelines still execute. Documented in the runbook (future).

#### DP Pages managed content-store sizing, compatibility, and operator runbook (#1350)

**Per-instance `connection-limit` sizing.** Each serving instance enforces `datapipelines.pages.connection-limit` (`DATAPIPELINES_PAGES_CONNECTION_LIMIT`, integer `1..24`, default `24`) statically over active and unclosed draining content-store pool generations (`6` connections per binding generation: `2` writer + `4` reader, lazy `minimumIdle = 0`, `5 min` idle eviction; sibling sites on an already-attached binding add `0`). Size total database capacity for **`connection-limit × instances`** across all serving replicas (no witness serving-slot leases or cross-replica budget apportionment). Pool saturation returns HTTP 429 (`page.busy`, `Retry-After: 1`); unreachable or disposed targets return HTTP 503 (`page.unavailable`).

**Exact-fit operational capacity per `system_identifier`.** Account once per verified PostgreSQL `system_identifier` (including shared metadata/content servers) in the permit helper's protected control directory or versioned S3 prefix (`dp-pages-permit-helper provision-reservation / read-reservation / acquire-cli / acquire-streamed-base / acquire-drain-probe / release`). For example, `14` usable connections cover `8` planned runtime connections + `2` concurrent ordinary CLI sessions + `1` persistent WAL receiver + `2` streamed `pg_basebackup` connections + `1` WAL-sender drain probe, with `3` usable WAL senders (`1` receiver + `2` streamed base). Under the same commitments, `13` connections or `2` WAL senders refuses provisioning before any workload connection opens.

**Four compatibility boundaries (`#1445`).**
1. **Drain-first deployment rule:** drain incompatible peers under custody lock before widening `DP_PAGES_FLEET_CAPABILITIES_FILE` (a running design-narrow survivor with `witness-journal=[1,2]` refuses unsupported saves yet continues reading and settling compatible edits in unchanged workspaces until drained, fenced, or restarted).
2. **Global startup & physical probes:** `build-capabilities.json` (`content-store=[1,1]`, `content-session=[1,1]`, `witness-journal=[1,2]`), pre-Flyway `PagesStartup` (`0` Flyway starts on incapable builds), and post-Flyway `EnrolledStartup.verify` (`ENROLL` seed, retained `page_versions` / `promotion_staged_version`, and physical `content_store_state` probes repeated on attach and rotation).
3. **Candidate writes & `migrate --binding` preflight:** `DesignCompatibility` refuses unsupported saves (`409 page.incompatible`) and `PushStep` (`409 pipeline.promotion.steps_unsupported`); `dp-pages-store migrate --binding` with `settlement_version = 1` checks `DP_PAGES_FLEET_CAPABILITIES_FILE` + `DP_PAGES_FLEET_CAPABILITIES_SHA256` before workspace reservation (`page.unavailable` if missing/invalid, `page.incompatible` if `witness-journal` lacks `2`, `0` DDL/pins). Virgin `migrate --workspace` and ordinary `settlement_version = null` migrations need no fleet file.
4. **Operational `L1` split:** `ServingAdmission.verify(fleet)` runs across ready reads (`WorkspaceContinuity.pin`/`revalidate`, rejecting `HELD` `409`), writes, and held `SiteReconciliation` (`observe` + `C6`/`C8` + `E-7`, never calling ready-only `pin`).

**Bindings and migration consent.**
- **Provision:** `dp-pages-store migrate --workspace <uuid> --binding <uuid> --target <alias> --migrator-secret-ref <ref>`. **Upgrade a registered binding:** `dp-pages-store migrate --binding <uuid> --migrator-secret-ref <ref>`.
- A change of the settlement package (`null` to `1` or back) writes `<registry>.migration-proposal.json` and refuses. The custodian reviews and approves it with `deploy/pages/confirm-migration`, then the operator repeats the same command. `deploy/pages/confirm-migration --withdraw <operation-uuid>` takes back an approval that `migrate` has not consumed yet.
- A registry that an earlier release wrote in format 1 is converted by the first `migrate` under the same consent. The command proves the settlement package of every reservation on its live database first, so each content target needs its `reader_secret_ref`. Stop every process that reads the registry in format 1 before you approve.

**Capacity reservations.** Every operator command and the WAL custodian charge their connections before they open one.
- Provision one reservation per physical PostgreSQL primary: `dp-pages-permit-helper provision-reservation --system-identifier <id> --generation <n> --usable-connections <n> --usable-wal-senders <n> --runtime-allowance <n> --cli-allowance <n> --allowed-aliases <host:port>[,<host:port>...]`. List every `host:port` in lower case under which a profile reaches that primary. A name that no reservation lists is refused.
- The control state is a protected directory (`DP_PAGES_PERMIT_CONTROL_DIR`) or an S3 prefix (`DP_PAGES_PERMIT_S3_ENDPOINT`, `_BUCKET`, `_PREFIX`, `_REGION`, `_ACCESS_KEY`, `_SECRET_KEY`). Only `dp-pages-permit-helper` opens this store. Give `migrate` and `backup` just `DP_PAGES_PERMIT_SOCKET` for grants. Keep the directory and S3 writer credentials private to the helper.
  Run `dp-pages-permit-helper serve-receiver --socket <absolute-path> --allowed-user <operator>` with a private socket directory. The helper checks the
  peer identity on every connection. Configure a drain probe for each primary to retain the charge until the last tagged session
  exits. A WAL slot poll uses one temporary CLI connection while the sender runs. With both CLI slots occupied the custodian
  continues archiving and defers the poll once attached. Reserve the independent drain allowance for session checks.
- A command that was killed keeps its charge, because nothing proved that its sessions ended. Confirm on the primary that `pg_stat_activity` has no session with the `application_name` `dp-pages-cli-<operation-id>`. Then read the charge with `dp-pages-permit-helper read-reservation --system-identifier <id>` and return it with `dp-pages-permit-helper release --system-identifier <id> --grant-id <uuid>`.

**WAL custodian.** It holds one physical replication slot per primary, receives WAL into a spool and deletes a segment only after the archive returned the same bytes. Start it before the first `backup`: a base without archived WAL behind it cannot be continued.
- The archive bucket must have versioning enabled. The custodian and `backup` refuse one without it.
- Keep the spool on persistent storage. It holds WAL that the primary has already released. The chart claims `pagesWalCustodian.spoolSize`; Compose uses the volume `pages-wal-spool`.
- A receiver that starts again is admitted only after its predecessor is proved gone, in the container runtime and on the primary. The primary is asked with a monitoring login that has `pg_read_all_stats`: `DP_PAGES_DRAIN_PROBE_HOST`, `_PORT`, `_DB`, `_USER` and `_PASSWORD` on the helper, or `pagesWalCustodian.drainProbe` in the chart. A deployment with more than one primary sets the same five as `DP_PAGES_DRAIN_PROBE_<system-identifier>_HOST` and so on, in the chart under `drainProbe.sources`. **Without this login the custodian starts once and no successor is ever admitted.**
- A replaced Pod has another identity, so nothing proves that the old one ended. The new Pod stays refused. Confirm that the old Pod is gone and that the primary has no session with an `application_name` starting with `dp-pages-wal-`, then return its charge with `release` as above.
- **Compose:** the permit helper runs on the host, not as a service. It may read the Docker socket and holds the control credential; the custodian container sees only the directory of its socket. Set `DP_PAGES_RECEIVER_CONTAINER` to the custodian's container name and run `dp-pages-permit-helper serve-receiver --socket <directory>/helper.sock --allowed-user <user> [--socket-group <group>]`. `<user>` is the host's name for uid 999, or the number itself when the host has no such account. Mount `<directory>` through `DP_PAGES_PERMIT_SOCKET_DIRECTORY`.
- **Helm:** the helper is a sidecar whose Role admits `GET` on its own Pod alone. Pin the operator image with `pagesWalCustodian.image.digest`. When the archive or the permit store has a certificate from a private CA, set `pagesWalCustodian.trustStoreConfigMap` to a ConfigMap whose key `truststore.p12` holds the public CA certificates.
- `DP_PAGES_STORE_UPLOAD_CYCLE_SECONDS` (`1..2147483647`; `pagesWalCustodian.uploadCycleSeconds` in the chart) bounds one upload cycle. A cycle that does not finish ends the custodian, and its successor uploads what the spool still holds.

**Backup.** `DP_PAGES_STORE_JOB_TIMEOUT_SECONDS=<seconds> dp-pages-store backup --workspace <uuid> --manifest <file>` takes a physical base of every primary the workspace uses. Add `--previous <file>` to continue an earlier manifest with archived WAL for the existing sources.
- The signed manifest pins every object by version and digest. Store it with the backups. If the command's reply was lost or the command was interrupted, repeat it unchanged: it returns a completed capture, or finishes the interrupted one while the workspace has not changed since.
- A continuation takes a verified physical base for each newly attached participant, including one detached in the interval.
  Participants present in the previous manifest continue from their signed end LSN. On a shared source, reserve one streamed base
  before contact and capture the joining base before sealing the continuing WAL. Restore each source from its earliest base and
  replay subsequent WAL. Publication requires the same witness head and participant proofs after all captures finish.
- If the workspace did change after an interruption, the repeat answers `page.recovery_hold`. Take a fresh base under another `--manifest` path. A second continuation of the same previous manifest under another path is refused.
- The metadata operator login and each content target's `reader_secret_ref` read markers and receipts. Each `replication_secret_ref` names a login with `REPLICATION`, `pg_monitor`, `EXECUTE` on `pg_catalog.pg_switch_wal()` and the right to connect to its database.
- `pg_basebackup` and `pg_receivewal` inherit `PGSSLMODE`, `PGSSLROOTCERT`, `PGSSLCERT`, `PGSSLKEY` and `PGCHANNELBINDING` from their caller. Set `PGSSLMODE=verify-full` and `PGSSLROOTCERT` for primaries that serve TLS. The SQL sessions of the operator commands and of the drain probe do not read these variables: keep them on a network you trust.

**Restore and recovery evidence.**
1. Place the hold: `dp-pages-store hold --workspace <uuid>` ([above](#before-placing-a-pages-recovery-hold)).
2. For each primary anywhere in the chain, locate the first manifest carrying its base and unpack `base.tar`, check it with `pg_verifybackup -n` and the archived `backup_manifest`, and recover with a `restore_command` that reads the archived WAL up to the last manifest's `end_lsn`. Verify every object against the digest in the manifest.
3. Point the metadata and content targets of the profile at the restored primaries, and keep the old ones fenced.
4. Run `DP_PAGES_STORE_JOB_TIMEOUT_SECONDS=<seconds> dp-pages-store recovery-evidence --workspace <uuid> --manifest <last file>`. `--binding <uuid>` may be repeated to name the expected bindings; the set must then be exact. The command verifies the manifest chain against the witness and compares the restored markers, receipts, pins and records with the signed state. Any difference is `page.recovery_hold` and records nothing.
5. Release the workspace through authenticated site reconciliation with the evidence id that the command printed.

**Witness `custody-v1` upgrade.** Recovery reports need it on a witness that was enrolled by an earlier release. New enrollments carry it.
- **PostgreSQL 16:** run `psql -X -w -v ON_ERROR_STOP=1 --single-transaction -d service=pages_witness_dba -f install.sql -f verify.sql` as the owner of the base witness schema. It leaves that schema untouched except for one trigger that refuses a `RELEASE` outside the new custody routines.
- **Directory:** stop the older `DirectoryWriter` first, because it does not know the cutover and would keep writing under the old rules. Under the host custody lock run `java -cp '/opt/dp-pages-store/lib/*' co.datapipelines.pages.store.OffHostCustodyMain record-cutover --installation <uuid> --witness <uuid> --witness-root <directory>`, then start the writer of this release. A repeat returns the cutover that is already recorded.

### Pages mixed-routing delivery, operator distribution and cutover (#1353)

**Separate operator distribution (`prepare-mixed`).** The mixed-routing preparation, fleet verification, reopening verification, and preview-recovery helper (`deploy/pages/prepare-mixed`) is built by `:modules:pages:installPrepareMixedDist` and kept strictly outside the server JAR and container image. On local Compose builds, `app.sh --start` builds the distribution alongside `:modules:app:bootJar` and atomically publishes a checksum-verified copy keyed by the 64-hex immutable image ID at `~/.local/state/datapipelines/pages/compose/<project>/operator-dist/<image-id>/` (directory mode `0700`, independent of `XDG_STATE_HOME` and `DP_PAGES_CUSTODY_LOCK_FILE`). Under host custody (`deploy/pages/custody.sh`, FD 9), each start removes abandoned staging directories for that project and reclaims completed entries only when a complete local daemon image inventory (`docker image ls -a --no-trunc`, 10 s call budget / 30 s maintenance budget) proves the image ID is absent; any inventory error or timeout preserves all entries. `app.sh --start --no-build` verifies the matching cached distribution without running Gradle; if absent or corrupted, it refuses before staging and prints the exact rebuild command (`./app.sh --start` with the same project and options, without `--no-build`).

**Fleet replacement verification (`--verify-fleet`).** Under host custody with proposed backends kept outside service, `app.sh` (Compose) and the deployment operator (Helm) invoke `deploy/pages/prepare-mixed --verify-fleet` against each proposed archive's `co/datapipelines/pages/build-capabilities.json` intersection, the independent fleet digest, and the authoritative deployment history before admission, then repeat the check against the staged containers' actual image IDs, admission fields, and read-only mounts. Omitting the fleet pair is permitted only on a verified single-build virgin stock deployment.

**Mixed-authority reopening (`prepare-mixed --verify`).** Keep every external path fenced while applying `pages-ingress.json` (mounted as a read-only directory at `/run/pages-ingress`, never `subPath`, so atomic updates propagate) and restarting intended peers. Run `deploy/pages/prepare-mixed --verify` under the same host custody lock to confirm durable histories, generation/digest parity, each intended peer's `event=pages.delivery.startup` record (process instance ID, authorities, listener map, and effective limits), live Service endpoints or Compose listeners, and the edge Host allowlist (Caddy's host-local `127.0.0.1:2019/config/`). Verification is read-only and never opens ingress; reopen only on exit `0` under the same custody hold.

**Limit-only cutover.** Stage replacement peers outside service under host custody and match each ready process's `event=pages.delivery.startup` limits and live destinations to the intended configuration. At drain, stop admitting new customer, preview, and platform requests to the old set (including over established connections), let in-flight responses finish or cancel them and discard buffered output at both application and proxy, confirm zero further bytes from old connections and complete isolation of old peers, then route to the verified replacements. Keep traffic closed if drain or isolation cannot be verified; repeat identically on rollback.

**Caddy TLS edge fixture and Redis 7 named-user ACLs.** For isolated local TLS rehearsals, `deploy/pages/caddy/` pins the stable Caddy 2 Alpine release by OCI manifest digest (`scripts/verify-image-pins.sh` and `scripts/container-scan.sh --caddy-image`), binds loopback-only via `deploy/pages/compose.pages-caddy.yml`, and loads its active Host allowlist from `/run/pages-ingress/caddy-hosts.conf`. `APP_PAGES_REHEARSAL=1` activates `deploy/compose.pages-rehearsal.yml` and forces loopback-only `127.0.0.1` publication. For live-preview isolation, `prepare-mixed` emits a hash-only Redis 7 ACL file (`pages-users.acl`) granting `pages-handoff` `EVALSHA`-only execution (no `EVAL`, no `SCRIPT LOAD`) with read-only admission marker `%R~dp:pages:pv:gen:*` and read-write `%RW~dp:pages:pv:tok:*` / `%RW~dp:pages:pv:ck:*`, and granting `pages-recovery` script preload and bounded key cleanup under `~dp:pages:pv:*`. On Helm, mount `pagesIngress` via the release-scoped ConfigMap directory at `/run/pages-ingress` and project `pages.previewHandoffSecret` and `pages.previewRecoveryConfigMap` read-only.

**Off-host rewind of a Directory witness.** Record every admission window and verified prefix closure under off-host `admission/<installation>/<witness>/` with the same class (`open-interval`, `close-interval`, `read-admission`, `reinstate-prefix`). Refresh the authoritative registry under external exclusion and reinstate only a verified final closure with uninterrupted exclusion. Then run `dp-pages-store restore-witness --installation <uuid>`, obtain `recovery-evidence` and release through authenticated site reconciliation.

---

## 8. Upgrades

### 8.1 Versioning

- Semantic versioning: `MAJOR.MINOR.PATCH`.
- **PATCH**: bug fixes only. Safe to upgrade in place.
- **MINOR**: new features, backward-compatible. Schema migrations applied automatically on app startup.
- **MAJOR**: breaking changes. Migration guide published.

### 8.2 Database migrations

- **Flyway** for metadata DB migrations.
- Migrations are versioned SQL files in `app/src/main/resources/db/migration/`.
- Applied automatically on app startup.
- Forward-only; no rollback (restore from backup if needed).

**Configuration first import (V80).** Back up the metadata database and drain and stop every pre-module server before
starting the coordinated upgrade. Give the new servers matching deployment inputs. Startup validates the bootstrap
connection, runs the guarded public migrations and any enabled Business migrations, then initializes configuration
before application readiness. The first import takes the values the deployment resolves from environment variables,
configuration files and active profiles. An entry for a managed setting that cannot be resolved stops the first start.
When several servers start together, one commits the catalog, revision 1, the initial origins and the completion
marker. The other servers load that committed generation and revision.

After completion PostgreSQL supplies managed settings at startup. Correct invalid database access or incompatible
configuration before restarting. The bootstrap connection and other early infrastructure still use deployment
configuration. For rollback within this module, use a compatible build that understands the installed reader floor and
history. Keep pre-module binaries offline once the database enters this rollout. Prefer a compatible forward repair.
A database restore requires an independent recovery decision and reconciliation of writes made after the backup.

**Preview a configuration change (`dp-admin config-preflight`, #1361).** Run the command from the **new** build against
the metadata database before starting the new servers, with the same environment, configuration files and profiles they
will use. It takes no arguments, runs no migration and writes nothing. It reads the database in one read-only
transaction and takes no lock, so the current servers can keep running. With Compose, once the `datapipelines` service
names the new image, run it in a separate container:

```bash
docker compose -f deploy/compose.yml run --rm --no-deps -T --entrypoint dp-admin datapipelines config-preflight
```

The one line on stdout is a JSON report:

```json
{"mode":"upgrade","changes":[{"key":"…","version":2,"policy":"BOTH","input":21,"proposed":14}],"errors":[]}
```

- `mode` is `import` when the database has not completed its first configuration import, otherwise `upgrade`.
- An import lists each managed setting once. `input` is the value the deployment supplies, or `null` when it supplies
  none, and `proposed` is the value that would be stored.
- An upgrade lists each pending release step in order. `input` is the value held before the upgrade and is repeated on
  every step of that setting. `proposed` is the value after that step. For a setting that becomes managed, `input` on
  its introducing step is the value the deployment supplies today. When the upgrade is refused before any step is
  planned, `changes` is empty and `errors` gives the reason, with the setting's key when the refusal concerns one
  setting.
- `policy` is explained in [Configuration §9](configuration.md#9-keeping-this-reference-current). A setting that is not
  managed shows `null` for both values. So does a secret, and so does supplied input that is not valid.
- `proposed` is also `null` when the step is refused or the resulting value is absent. `errors` tells the two apart.
- `errors` holds `key` and `reason` pairs. A `null` key means the refusal covers the whole release history.

| Exit | stdout | Meaning |
|---|---|---|
| `0` | Report | The change is accepted. Empty `changes` means nothing is pending. |
| `1` | Report with `errors` | Startup of this build would refuse the change, or this build is older than the database (`incompatible`). |
| `1` | Empty | No report: the connection failed or the stored configuration is incomplete or contradictory. stderr gives the reason. |
| `2` | Empty | Usage error. |

The preview describes the database at that moment. Startup reads it again under its lock and decides for itself.

**Inspect the stored configuration (`dp-admin config-export`, #1362).** Prints the active values as one JSON line. It
takes no arguments and no input, and writes nothing.

```json
{"generation":"…","revision":4,"values":{"…":14},"origins":{"…":{"value":14,"input_kind":"packaged_default","alias":null}}}
```

- `values` holds the stored value of every managed setting and `origins` holds its baseline, the value a reset returns
  to. `input_kind` and `alias` say where the baseline came from when the setting became managed.
- `null` means the setting is absent.
- The export is complete or there is none. When one stored value is missing or not valid, or this build cannot read the
  database, the command exits `1` with an empty stdout and stderr gives the reason and the setting's key.
- A build without managed settings prints empty `values` and `origins`.

**Repair a stored value (`dp-admin config-reset`, #1362).** Use this when a stored value prevents the servers from
starting. Use the same build as the last server that started: a build with a different release history is refused
(`incompatible`). Find the active generation and revision in stderr of the refused command or in the last export.

```bash
docker compose -f deploy/compose.yml run --rm --no-deps -T --entrypoint dp-admin datapipelines config-reset \
  --operator "<name>" --reason "<why>" \
  --expected-generation <uuid> --expected-revision <n> --operation-id <new uuid> < proposal.json
```

The proposal is a JSON document of at most 64 KiB on stdin:

```json
{"changes":[{"key":"…","action":"set","value":9},{"key":"…","action":"reset"}]}
```

- `set` stores the given value. `reset` returns the setting to its stored baseline. Neither reads a deployment value.
- One proposal must repair every broken setting. If anything is still missing or not valid after the changes, the whole
  proposal is refused and the database is unchanged.
- A document longer than 64 KiB is refused like any other invalid one (`malformed_proposal`), whatever it holds.
- The repair is a new revision with a receipt and an audit event. Earlier revisions stay as they were.
- It repairs values only. It does not repair a lost baseline, a damaged release history or a dangling pointer. Restore
  a verified backup for those.
- Do not put a secret in `--operator`, `--reason`, `--backup-ref` or a value. All four are stored, each in its own place:

  | Input | Stored in | Shown in the history |
  |---|---|---|
  | `--operator` | The actor of the revision, the accepted command and the audit event, as `host:<name>` | The actor, as `host:<name>`. A principal ID or `system:upgrade` typed here is stored and shown the same way. |
  | `--reason`, `--backup-ref` | The accepted command only ([Metadata DB §4.101](metadata-db.md#4101-system_config_commands-1360-v80)) | Nothing. They are kept for audit, and so that a repeat of the same command is recognized. |
  | A value in the proposal | The revision and the accepted command | The value before and after each changed key, with a secret's value left out |

  The history does not show the submitted document.

**Start a new generation after a restore (`dp-admin config-rotate-generation`, #1362).** A restored database holds an
older revision number that the running servers and open editors may have seen before with other values. A new
generation makes every earlier tag stale. The values, baselines and installed release steps are carried over unchanged.

The command cannot tell whether other servers are still running or whether the backup is the right one. Before you run
it:

1. Drain the writers and stop every instance.
2. Isolate the database so that no other server can reach it. An absent heartbeat is not proof of isolation.
3. Confirm out of band which backup was restored and that the deployment material (image, environment, configuration
   files, encryption keys) belongs to it. Keep that evidence yourself. `--backup-ref` records only a reference to it.
4. If results are shared, quarantine them ([§7.2](#72-redis)). Rotation does not do it.
5. Run `config-export` and compare the values with the backup you intended to restore.

```bash
docker compose -f deploy/compose.yml run --rm --no-deps -T --entrypoint dp-admin datapipelines config-rotate-generation \
  --operator "<name>" --reason "<why>" \
  --expected-generation <uuid> --expected-revision <n> --operation-id <new uuid> --backup-ref "<reference>"
```

Then run `config-export` again. Its generation must be the receipt's `new_generation`, its revision `1` and its values
those you compared before. End the isolation only when all of them agree. On any doubt keep it in place.

Use the build that last started on the restored database. A build with a different release history is refused
(`incompatible`), whether it is older or newer. Upgrade after the rotation.

**Rules both changes share.**

- Every flag is required once, with its value as a separate argument. Limits are 128 characters for the operator, 512
  for the reason and 256 for the backup reference, without control characters. UUIDs are lowercase with hyphens.
- `--expected-generation` and `--expected-revision` must name the active revision, otherwise the command is refused
  (`stale`).
- Create a new `--operation-id` for each change. If the answer was lost, run the **same** command again with the same
  arguments and proposal. It returns the first receipt with `"replayed":true` and changes nothing. The same ID with
  anything different is refused (`command_conflict`), including a number sent in another form: `7.0` and `7e0` are not
  `7`. After `commit_failed` the outcome is not known, and this repeat settles it.
- Success writes a receipt to stdout and exits `0`. `config-reset` prints `operation_id`, `generation`, `revision`,
  `changed_keys`, `saved_at` and `replayed`. `config-rotate-generation` prints `operation_id`, `old_generation`,
  `new_generation`, `head_revision` and `replayed`.

| Exit | stdout | Meaning |
|---|---|---|
| `0` | JSON | The export, or the receipt of a committed or repeated change. |
| `1` | Empty | Refused or failed. A refusal gives `reason=…` on stderr, the key and active revision when known, and a correlation ID, and tries to write one audit row with that ID, where storage permits (below). Any other failure says what failed in a `dp-admin:` line, without a reason or a correlation ID. |
| `2` | Empty | Usage error: a flag is missing, repeated, unknown or malformed, `config-reset` got no proposal, or another command got input. |

If `config-reset` cannot read its proposal from stdin, it exits `1` with one such line, which holds nothing of the input.
Nothing was submitted and nothing was stored, so the same command can be run again on a sound input.

These commands never import a configuration and never install a release step. On a database that has not completed its
first start they exit `1`. A refused change (`config-reset` or `config-rotate-generation`) then tries to write one audit
row and nothing more, where storage permits ([Metadata DB §4.102](metadata-db.md#4102-system_config_audit-1360-v80)):

- A migrated database on which nothing has started gets no row, because its first start refuses a store that holds any
  event. The first import stays possible.
- An initialized installation whose completion marker was reset or removed gets one row that names no revision, because
  its stored history shows that the first import is behind it. Such an installation is damaged: the row records the
  refusal and does not repair the marker. Recover it from a verified backup.
- If the row cannot be written, the command still exits `1` with its original reason on stderr.

`config-export`, a usage error (exit `2`), a proposal that could not be read and a repeated successful change write no
audit row.

**Configuration changes on later starts (#1361).** Each start compares the release history in the database with the one
in the build.

| The build compared with the database | What startup does |
|---|---|
| Same history | Loads the stored values and writes nothing. |
| Build has more steps | Applies every pending step in order and commits them as one new revision with one audit event. A refused step stops startup and leaves the database unchanged. |
| Database has more steps | Installs nothing. The older build starts only when its reader version is high enough and it can read the stored values safely. |
| Each has steps the other lacks, a shared step differs, or a step is missing | Refuses to start and changes nothing. |

Deployment values for managed settings are read only by the first import. Changing an environment variable afterwards
does not change a stored value. When several new servers start together, one installs the steps and the others load the
result.

**When a release changes managed values.** A release that makes an existing setting managed, or replaces the value of
one that already is, says so in its release notes. For each such setting the notes give:

1. The setting's key.
2. The exact value the release stores. A setting that becomes managed on an initialized installation starts from this
   value and not from the installation's own configuration.
3. The effect on an existing override. An environment variable, file or profile entry for that setting is not carried
   over and has no effect after the upgrade. A saved value is replaced when the step's policy is `VALUE_ONLY` or `BOTH`.
4. How to restore a different value. Record `input` from the preview before upgrading, then enter that value again in
   the configuration editor once the new servers are running. If the build has no configuration editor, treat the new
   value as final before you upgrade.

This build ships one managed setting, `datapipelines.ui.actively-developed-days`. It has had one value step, which the first
import takes from the deployment inputs, so there is nothing to reapply for it.

**Upgrading to API versions (#786).** This upgrade converts every existing API in place: stop the one server, apply
the new version, and start it. After Flyway and before it serves a request, the server gives each API that has no
version a v1 pinning its pipeline's current version — RELEASED when that pipeline version is released, DRAFT
otherwise — and logs one `event=endpoint.conversion.converted` line per API and an `event=endpoint.conversion.summary`
total. A restart converts nothing twice. If any API's pipeline has no current version to pin (it was never released,
or its current version was discarded), the server **refuses to start** and writes nothing: one
`event=endpoint.conversion.refused` ERROR line per API (path, pipeline, `reason=no_current|no_versions|missing_pipeline`)
and an `event=endpoint.conversion.refused_summary` line with the fix — on the previous version, release that pipeline
or delete the API, then upgrade again. There is no version floor, no `Recreate` step and no other runbook.

**Schedules join the same conversion (#786 U2).** In the same startup step, before the scheduler dispatches anything,
every live pipeline schedule still following its pipeline's current version (payload schema 1,
`"version": "current"`) is pinned to the exact version CURRENT names at that moment (schema 2). Only the payload's
`version` and its schema number change — bindings, parameters, cron, timezone, missed-run policy and notification
settings are untouched. Each of the schedule's queued runs is pinned from its OWN payload copy: a run queued before an
edit of the schedule's target still names the old pipeline, and is pinned to the version THAT pipeline's current
version names — never the schedule's — in the same transaction as its schedule. One
`event=scheduler.conversion.converted` line per schedule, one `event=scheduler.conversion.converted_run` line per queued
run (its own pipeline and version) and an `event=scheduler.conversion.summary` total; a restart converts nothing twice.
A schedule — or a queued run — whose pipeline is missing or has no current version refuses the start exactly as an API
does: one `event=scheduler.conversion.refused` ERROR line each (`kind=schedule`, or `kind=run` naming the run and its
schedule; pipeline, `reason=missing_pipeline|no_versions|no_current`) and an `event=scheduler.conversion.refused_summary`
line — on the previous version, release that pipeline or delete the schedule, then upgrade again. Every API, schedule
and queued run is checked before anything is written, so a refusal leaves all of them unconverted. A current version
that is a DRAFT the deployment does not run converts to that draft pin and keeps refusing at run, as before.

**One rollback boundary for the whole conversion (#895).** The APIs and the schedules convert in ONE transaction — the
APIs first, then the schedules and their queued runs. A conversion that is refused or fails part-way — a target that
loses its current version while the start converts, or any write that fails — rolls back everything that start
converted: every API, schedule and queued run is left exactly as it was, nothing half converted, and the server refuses
to start with the refusal lines above (or the failure's own error). Fix the cause and start again: the restart converts
everything, in one piece. The migrations Flyway applied in that start are already committed and are **not** rolled
back — only the conversion, which runs after them, is undone. If another writer touches the same rows during the start
(for example a second instance on the same database), the whole conversion rolls back and is retried from fresh rows,
at most three times, each retry logged as an `event=upgrade.conversion.retry` WARN line; a third loss refuses the start
with the instruction to stop every other instance on the database. The success lines (`…converted`, `…converted_run`,
`…summary`) are logged only after the conversion commits; a start that rolls back logs none of them.

### 8.3 Upgrade procedure (recommended)

1. Review release notes for breaking changes and for managed settings whose values the release replaces (§8.2).
2. Backup metadata DB. Then run `dp-admin config-preflight` from the new build and keep its report. Do not continue while it exits nonzero.
3. **Pre-deploy check for builds after 2026-09-19 (R-EP5, #274):** a database holding a
   `published_endpoints` row saved under the old two-segment grammar used to refuse the boot.
   Since V41 the migration retires such rows (disabled, `retired_reason = 'pre-R-EP5 path'`,
   never deleted) and the repository skips them regardless, so the upgrade is safe either way;
   run this to know beforehand what you will see flagged in the API console afterwards:

   ```sql
   SELECT path_pattern FROM published_endpoints
    WHERE array_length(string_to_array(trim(both '/' from path_pattern), '/'), 1) < 3;
   ```

   Zero rows = nothing for V41 to retire (the two-segment shape of the incident; a row malformed
   another way is mapped legacy by the new code, never served, and needs no SQL — on a build OLDER
   than #274 it broke the boot just the same). Rows listed = they come back disabled and flagged after
   the upgrade; unpublishing one is the fix. An operator in a hurry on a build OLDER than V41
   can delete the rows by hand — the demo seeder republishes the demo endpoint at its current
   path on the next boot.
4. **Pre-deploy check for builds after 2026-09-26 (#194, #268):** two behaviours that stored
   pipeline bodies can meet for the first time. (a) A `DECIMAL`/`BIGDECIMAL` parameter's declared
   `scale` now binds its values, so a stored `default` with more places than the scale is refused
   when it applies (`pipeline.execution.parameter_constraint_violation`). (b) A body saved before
   #194 could carry a `constraints` block or a `cardinality` that `Parameter` then ignored; those
   are read now, and one save refuses today is answered
   `409 pipeline.execution.parameter_declaration_invalid` where it is used (a supplied value or an
   applied default), never a 500. Run both against the metadata DB to know beforehand (read-only;
   since #298 the first also LISTS a stored `scale` that is not an integer — `"2.0"`, `"x"` — rather
   than stopping on the cast):

   ```sql
   -- pre-deploy #194: stored DECIMAL/BIGDECIMAL defaults with more places than their scale
   SELECT p.name AS pipeline, v.version, v.status, e.key AS parameter,
          e.value->>'default' AS default_value, e.value->>'scale' AS scale
     FROM pipeline_versions v
     JOIN pipelines p ON p.id = v.pipeline_id
    CROSS JOIN LATERAL jsonb_each(CASE WHEN jsonb_typeof(v.body_json->'parameters') = 'object'
                                       THEN v.body_json->'parameters' ELSE '{}'::jsonb END) e
    WHERE e.value->>'type' IN ('DECIMAL', 'BIGDECIMAL')
      AND e.value ? 'default' AND e.value ? 'scale'
      AND CASE WHEN (e.value->>'scale') ~ '^-?[0-9]{1,9}$'
               THEN length(split_part(trim(trailing '0' from (e.value->>'default')), '.', 2)) > (e.value->>'scale')::int
               ELSE TRUE  -- a scale that is not an integer is itself a defect: listed, never a cast error
          END
    ORDER BY 1, 2, 4;
   ```

   ```sql
   -- pre-deploy #268: stored parameters declaring constraints or a cardinality
   SELECT p.name AS pipeline, v.version, v.status, e.key AS parameter,
          e.value->'constraints' AS constraints, e.value->>'cardinality' AS cardinality, v.created_at
     FROM pipeline_versions v
     JOIN pipelines p ON p.id = v.pipeline_id
    CROSS JOIN LATERAL jsonb_each(CASE WHEN jsonb_typeof(v.body_json->'parameters') = 'object'
                                       THEN v.body_json->'parameters' ELSE '{}'::jsonb END) e
    WHERE e.value ? 'constraints' OR e.value ? 'cardinality'
    ORDER BY 1, 2, 4;
   ```

   Zero rows from each = nothing stored meets the new behaviour. Rows from the first = defaults to
   correct (a new draft with the default at the declared scale). Rows from the second whose
   version was written BEFORE the #194 build was deployed were never checked at save: open the
   pipeline and re-save it — the save names what is wrong (a `cardinality` other than `SINGLE`
   is refused outright; a pipeline parameter is `SINGLE`). Rows written after it passed the save
   check and need nothing. Both scans read every stored version, drafts and discarded ones
   included; neither covers a schedule's stored inputs. `PreDeployScanQueriesTest` runs the two
   blocks above, verbatim, against the shipped schema.
5. **Pre-deploy check for builds after 2026-11-21 (#1036): the single-database write transaction.**
   From this build on, every run whose durable writes share one registration runs in one customer
   transaction, and a run the transaction cannot cover is REFUSED before its first write (two
   durable destinations, external DDL beside a write, an Oracle writer, an unqualified insert). There
   is no opt-in, so stored versions, schedules and published APIs meet the rule at their first run.
   Run the offline report against the metadata database first, with the NEW jar and a
   `SELECT`-only role (credentials from the environment only):
   `SPRING_DATASOURCE_URL=… SPRING_DATASOURCE_USERNAME=… SPRING_DATASOURCE_PASSWORD=…
   ./scripts/local-write-compatibility-report.sh <new datapipelines-app.jar>`. It starts no
   application and opens no customer connection. It prints one line per current, schedule-pinned
   and API-pinned version (`unchanged`, `enrolled`, `refused` with its reason, or `unreadable`) and a
   `SUMMARY` line. It runs BEFORE the migrations of step 8, so it reads the schema the previous
   release still owns: a route stored before V65 is reported as a `GET` route, none dropped. A
   `refused` line is refused after the upgrade with the same reason; fix it or accept it before
   deploying. What it inspects, its exit codes and how to act on each line:
   [DAG Executor §16.7](dag-executor.md#167-operating-the-transaction-1036). The engines and
   operations the transaction admits: [§16.6](dag-executor.md#166-engine-qualification-1036).
6. **Builds from V70 on (#1236), once: the application gets a login of its own.** An installation
   from before ran everything as one login. Do this while the old version is still serving; it is
   not affected until step 8.
   1. **Keep the login and password you have now.** They become the administrator's: under
      Compose, `POSTGRES_PASSWORD` is the value `SPRING_DATASOURCE_PASSWORD` has today (and
      `POSTGRES_USER` is `datapipelines`, or whatever `SPRING_DATASOURCE_USERNAME` is today if you
      changed it). PostgreSQL keeps the password its volume was created with, so a new value here
      would simply not work.
   2. **Choose the two new logins' passwords:** new values for `SPRING_DATASOURCE_PASSWORD` and
      `SPRING_FLYWAY_PASSWORD` (`openssl rand -base64 24`), with `SPRING_DATASOURCE_USERNAME` and
      `SPRING_FLYWAY_USER` left at their defaults, `dp_runtime` and `dp_migrator`. Delete an old
      `SPRING_DATASOURCE_USERNAME` line. With the nyc demo, also `SAMPLE_PG_PROVISION_PASSWORD`.
   3. **Look for datasources that use the metadata database.** They stop working, on purpose
      ([Datasources §5.10](datasources.md#510-the-metadata-database-is-never-a-datasource)). The new
      version names each one in a `datasource.metadata_target_conflict` warning when it starts;
      point it at a database of its own, or delete it.

   With `./app.sh` and Compose there is nothing else to do: the step that creates the logins and
   hands the database over runs at the next start, and `./app.sh --start` refuses before stopping
   anything if a password is missing. For a database you host, run §4.1.1's step between steps 7
   and 8, with the old version stopped: the hand-over changes the owner under it.
7. Signal shutdown and let the instance drain (§8.3.1 — this is automatic, not a manual step).
8. Start the new version (migrations apply on startup).
9. Verify `/health` returns UP.
10. Restore traffic.

For k8s: rolling update via `kubectl rollout`. Each terminated pod flips its readiness and cancels its in-flight executions on the way out (§8.3.1); the `preStop` and `terminationGracePeriodSeconds` settings in §8.3.2 keep that orderly.

**Managed lake egress proxy (#845).** The first boot of a build that sets
`datapipelines.lake.reads.egress-proxy` (the reference compose file and Helm chart do) rewrites
the managed lake datasource row with its `egress_proxy` key, and the next lease builds a new
generation through the proxy; later boots leave the row unchanged. Bring the proxy up with the
app: `./app.sh` starts the compose services (on the first `up`, compose runs the `egress-config`
renderer to completion before `egress-proxy` starts — and a renderer that exits nonzero leaves
`up` failing with `didn't complete successfully` and no proxy), and the chart renders it
by default. With the lake
enabled, a new instance whose proxy is not yet answering is refused at boot
(`lake.boot.egress_proxy`) rather than serving uncapped reads. During a rolling update an
older instance still reads directly until it is replaced: its connection setup ignores the key
it does not know. An older instance that RESTARTS mid-rollout rewrites the row without the key;
the next new instance's boot puts it back, so finish the rollout rather than pausing it. To opt
out, set the key empty (compose) or `lake.egressProxy.enabled=false` (Helm); the next boot
removes the key from the row. Upgrading a deployment that predates #862: the chart's proxy
`ConfigMap` is gone — the config now lives in a volume rendered by the pod's init container,
and `helm upgrade` replaces the proxy Deployment when any render input changes (the
`checksum/egress-render-inputs` annotation rolls both pods, so the allowlist and the reader
never disagree); compose's inline `configs:` block is replaced by
the `egress-config` renderer service and a shared volume. Under COMPOSE, changing a lake value
needs one extra step: `docker compose up -d` reruns the renderer and rolls the app, but the
RUNNING proxy keeps its previous config in memory — compose does not cascade a dependency's
recreation to its dependents (observed: `render` recreated and rerun while `egress-proxy`
stayed up). Finish the change with `docker compose up -d --force-recreate egress-proxy` (or
`--force-recreate` across all three services), and until then expect the boot check to refuse
a changed max-age the proxy does not declare, or a changed store the proxy's allowlist does not
name (its stamped 403) — fail-closed. Under the CHART, a lake key changed inside `existingSecret`
is invisible to Helm (no checksum moves): restart both deployments (§6.4).

**Proxy availability settings (#863).** The §6.4 availability blocks are off by default and an
upgrade that leaves them off changes nothing: one replica renders, runs and drains exactly as
before. A PDB constrains Eviction API requests during drains; it does not constrain Deployment
rolling updates, which follow the Deployment's update strategy. A drain or a rolling upgrade may
replace a proxy pod. An in-flight
managed read through that pod fails, and httpfs retries it on a fresh connection to a healthy
replica — the same bounded retry budget that carries every read (two retries after the first
attempt, on I/O errors; §4.3's bounds); a read whose budget is exhausted fails its query, and the
datasource recovers on the next lease. These settings reduce eviction and placement risks: a
reader lease already protects its snapshot independently of the proxy's lifetime, so a replaced
proxy never loses or corrupts a snapshot — worst case is a failed and retried read. On the
single-node default keep the budget off: an enabled `minAvailable: 1` budget on one replica can
never be honoured, and every voluntary disruption of that node — the upgrade itself — would
deadlock (the render refuses exactly that configuration, §6.4).

**Scheduler notification kinds (V51).**

1. Keep `datapipelines.scheduler.notifications.enabled=false` (the default) throughout the first rollout containing V51; with mail off this is the ordinary rolling update.
2. Enable notifications only after **every instance** runs the new image. A new sender writes `notification_*` trail kinds which an older image cannot read: its strict `TrailKind.fromWire` throws when `ScheduleRunRepository` reads that run's detail. Widening the database CHECK is not reader compatibility. Do not enable during the mixed-version fleet.

#### 8.3.1 Graceful shutdown mechanism

Shutdown is a defined sequence, not "stop the process and hope". On `SIGTERM` the instance, in this order:

1. **Fails readiness first.** `ReadinessState.REFUSING_TRAFFIC` is published before anything is cancelled, so `/ready` starts returning 503 while the process is still fully up and the load balancer / k8s Service bleeds traffic off. The order is the contract: flipping after the drain would keep fresh work flowing into an instance that is already cancelling it. `/health` keeps reporting UP, so nothing kills the pod for being unhealthy mid-drain.
2. **Cancels every in-flight execution** through the ordinary cancellation path ([DAG Executor §8.3](dag-executor.md#83-cancellation)): `Statement.cancel()` on every registered statement first — which is what actually stops the query on the source database, so the drain is more than a status update — then the root `Job` cancellation, `execution_aborted` (`reason: "shutdown"`) emitted to connected streams, tempdb dropped and connections released in `finally`, and the row written `ABORTED`. The drain **cancels; it does not wait for executions to finish** — an execution in flight at SIGTERM ends `ABORTED`, not `SUCCESS`.
3. **Waits for the flush, bounded** (20 seconds). An execution leaves the live count only after its `ABORTED` status and events are written, so the wait means the bookkeeping reached Postgres and Redis before exit; the bound means a wedged execution meets the kubelet's deadline rather than hanging shutdown forever.
4. **Exits.** The web server's own graceful shutdown (`server.shutdown: graceful`) runs after the drain, so SSE clients are still connected while their terminal events arrive, and in-flight ordinary requests complete rather than being cut off. Then the batching writers drain (#266, bounded by `shutdown-drain-ms`), and last the scheduled jobs' scheduler stops (#316): no tick starts once shutdown began, a tick already running is awaited while the metadata pool is still open, then `shutdown.scheduled_jobs_stopped` is logged.

**The accepted loss, stated plainly:** an execution running when an instance stops is **cancelled, not preserved**. It ends `ABORTED` with `reason: "shutdown"`, is visible as such in execution history, and its client must re-execute. There is no execution hand-off to another instance and no resumption — in-memory H2 staging makes migration impossible, and pretending otherwise would be worse than the honest abort. Bounded, visible loss beats a silent hang.

One residual race, honestly: a request that reaches the instance *between* the readiness flip and the web server stopping can still launch an execution. The drain re-cancels on every flush tick, so such an execution is cancelled within ~100ms of starting — but the right answer is that traffic should have stopped at the readiness flip, which is what the `preStop` in §8.3.2 exists to give the endpoints controller time to do.

#### 8.3.2 Kubernetes pod lifecycle

```yaml
terminationGracePeriodSeconds: 60      # preStop 5 + admission gate ≤ 15 + drain flush 20 + Tomcat 10 + persistence drain 10
lifecycle:
  preStop:
    exec:
      command: ["sleep", "5"]
```

- **`terminationGracePeriodSeconds: 60`** — the sum of the sequence at its configured maximum (#277, #266): the `preStop` sleep (5 s) + the scheduler's admission gate, which waits up to `datapipelines.scheduler.shutdown-wait-seconds` (default 5, at most 15) for launches in progress + the drain's bounded flush (20 s, §8.3.1 step 3 — the drain cancels rather than waits, so the flush is its only clock) + 10 s for Tomcat's graceful phase (Spring bounds that phase itself at `spring.lifecycle.timeout-per-shutdown-phase`, default 30 s; a request still running after the 10 s is cut by the kill, which costs that request and none of the bookkeeping the drain already wrote). `deploy/compose.yml` has no `preStop` and uses the same 50 s (15 s left for Tomcat). `ShutdownGraceArithmeticTest` derives the sum from the code's own bounds and fails a smaller value. Anything shorter risks the kubelet `SIGKILL`ing mid-flush: executions die without their `finally` blocks, so no `execution_aborted` event and no status update — rows left `RUNNING` until the stale-execution sweep marks them `ABORTED` (§6.2). The persistence drain (#266, `datapipelines.persistence.shutdown-drain-ms`, 10 s by default) follows Tomcat's phase and is in the sum since the 316 review; the scheduled jobs' scheduler (#316) stops after every drain and is NOT — a tick in flight is awaited up to `spring.lifecycle.timeout-per-shutdown-phase` (30 s) plus 2 s, and a kill during that wait costs the hung tick (redone next tick) and bean destruction, nothing the drains own.
- **`preStop: sleep 5`** closes the standard k8s race: endpoint removal and `SIGTERM` are concurrent, so without it the pod can flip readiness microseconds before the Service stops routing to it. Five seconds of overlap is enough for Endpoints propagation — and it is what makes step 1's readiness flip actually take traffic off the pod before step 2 cancels.
- A `PodDisruptionBudget` (§6.4) keeps node drains from taking every replica's drain at once.

### 8.4 Rollback

**Scheduler notifications (V51): older-image boundary.** Before downgrading to an image older than V51, disable notifications on every instance and let the current sender settle the backlog: `SELECT count(*) FROM schedule_notification_deliveries WHERE state = 'pending'` must be zero. Disabling stops new enqueue; the current sender settles existing rows as failed/disabled, so this drain is not a promise to send them. Already recorded kinds remain: `SELECT DISTINCT run_id FROM schedule_run_events WHERE kind LIKE 'notification\_%'` identifies runs whose detail is unreadable by the older image until it is upgraded again. The reader stays strict ([Enums](enums.md) additive-only wire convention); this feature promises no rolling reader compatibility, and an additive CHECK alone does not make an old artifact safe. Do not delete historical trail rows to hide the boundary.

- App rollback: redeploy previous image. Schema migrations are forward-only — if a migration was applied, you can't run the old app version against the new schema.
- **Published method identities (V65, #1037): older-image boundary.** An image older than V65 refuses to start on a migrated database (Flyway: `Detected applied migration not resolved locally: published endpoint method downgrade barrier`) — by design, because it would otherwise serve a non-GET route on GET. To roll back deliberately, follow [Metadata DB §7.4](metadata-db.md#74-rolling-back-v65-published-method-identities-1037): back up, set `datapipelines.endpoints.mutations-enabled=false`, drain, stop every V65-aware instance, run the documented block (it deletes every non-GET route, version and grant), then start the older image. Never `flyway repair` or ignore the missing migration instead.
- **Execution commit outcomes (V66, #1035/#1036): older-image boundary.** An image older than V66 refuses to start on a migrated database (Flyway: `Detected applied migration not resolved locally: execution commit outcome downgrade barrier`). It cannot read `OUTCOME_UNKNOWN`, and its stale sweep would relabel an attempted commit `ABORTED`. To roll back deliberately, stop admitting runs (pause schedules, set `datapipelines.endpoints.mutations-enabled=false`, stop interactive traffic). Let in-flight runs drain (§8.3.1) or abort them. Keep every `OUTCOME_UNKNOWN` execution and its record; never rewrite one to `FAILED`. Settle each one by checking its target database ([DAG Executor §16.7](dag-executor.md#167-operating-the-transaction-1036)). Then run [Metadata DB §7.5](metadata-db.md#75-rolling-back-v66-execution-commit-outcomes-1035)'s documented block, which refuses while an unknown outcome or an unsettled commit attempt exists. An older image runs every writing run as independent commits again.
- **Published mutation reservations (V67, #1039): no barrier, drain first.** An image older than V67 starts on a migrated database and simply refuses every published `POST`, `PUT` and `DELETE` (`503 endpoint.mutations_disabled`); it never reads `published_mutation_reservations`. Before rolling back, set `datapipelines.endpoints.mutations-enabled=false` — which withholds FRESH mutations only, so clients' identical retries and polling of already admitted runs keep working while they settle — and let admitted runs finish. After the rollback, polling of a mutation-started run answers `404` and a retry answers `503 endpoint.mutations_disabled` until the newer image returns (the reservations survive, so the retry is then answered from its original run); the optional table removal is [Metadata DB §7.6](metadata-db.md#76-rolling-back-v67-published-mutation-reservations-1039).
- **Replay digests and `DATAPIPELINES_JWT_SECRET` (#1039).** A published mutation's reservation is found by a keyed digest derived from the JWT signing secret, so every replica must share that secret (it already must, for sessions). Rotating it makes every live reservation unrecognisable: an identical retry of a request admitted under the old secret is then admitted as a NEW request and can run again. Rotate only with mutations drained — `mutations-enabled=false`, admitted runs settled, and clients told that retries spanning the rotation are new requests — or after `datapipelines.idempotency.ttl-seconds` has passed since the last admission.
- **The privilege split (V70, #1236): no barrier, but the older image needs the old login.** The runtime login cannot migrate, and an older image migrates as the login it runs as. Two ways back, and the choice is yours:
  - *The image only:* take traffic off, stop every instance, set `SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD` to the administrator's (the pair the installation ran as before), start the older image, check `/health`, restore traffic. The database is left as it is.
  - *The database as well:* take traffic off, stop every instance, restore the pre-upgrade backup **as a whole**, put back the pre-upgrade `secrets.env`, start the older image, check `/health`, restore traffic. Anything written since the backup is lost. From a `pg_dump -Fc` backup, as the administrator:
    ```bash
    dropdb --if-exists datapipelines && pg_restore --create --dbname=postgres --exit-on-error <backup>
    ```
    `--create` is what brings back the database's own owner and grants; without it, run §4.1.1's provisioning step afterwards. Roles belong to the server and not to a database, so they are not in the backup: restoring onto a **new** server, run §4.1.1's step (or create the roles) first.

  Do not take the pieces of a schema change away by hand instead ([Metadata DB §7.9](metadata-db.md#79-the-privilege-split-v70-1236)).
- **OAuth grants (V81 and Business V7, #1239): older-image boundary.** An image older than V81 refuses to start on a migrated database (Flyway: `Detected applied migration not resolved locally: oauth grants downgrade barrier`). The tested rollback in [Metadata DB §7.22](metadata-db.md#722-rolling-back-v81-publicoauth_-and-business-v7-1239) returns the schema to V80 while no OAuth fact is recorded; afterwards restore the backup taken before the upgrade.
- **For MINOR upgrades**: schema changes are additive; rollback usually works.
- **For MAJOR upgrades**: take a DB backup before upgrade; restore it to roll back.

### 8.5 Coordinated configuration rollout and restore

This section gives the order of the steps for the settings that PostgreSQL manages. [§8.2](#82-database-migrations) has the
commands with their input, output and refusals, and [§6.2](#how-the-instances-follow-the-installed-settings-1363) says what an
instance does while the installed settings change.

**Roll out a build that installs settings.** This covers the first start of the configuration module and every later release
that adds or replaces a managed value.

1. Give every new instance the same deployment inputs. The first import takes the inputs of the one instance that commits it,
   so two instances with different inputs leave the result to chance.
2. Back up the metadata database (§7.1). Write down which backup it is and which image, configuration and encryption keys
   belong to it.
3. Run the preview from the new build, once for each deployment and with that deployment's own inputs. Keep each report. Do
   not go on while one exits nonzero. Where `input` and `proposed` differ, decide now whether to enter the old value again
   afterwards.
4. Drain and stop the instances that cannot work with the new history. Before a first import that is every instance of an
   older build. When the release raises the reader version it is every instance of a build that does not reach it. Any other
   older build may keep running until you replace it: it serves what it knows and refuses to change the settings.
5. Start one new instance and wait for `/ready`. It has then read the installed values, applied them and confirmed them.
6. Start the others. On the **Configuration** page compare the installed revision with the revision each instance reports, as
   in [Configuration §4.1](configuration.md#41-change-a-managed-setting-and-check-every-instance).
7. Send traffic to the instances once each of them is ready and reports the installed revision.

**Restore the metadata database.** A restored database can repeat a revision number that a running instance or an open editor
already saw with other values. The instances and the database must therefore stay apart until the last step.

1. Stop every writer: each instance, and each `dp-admin` command. Then isolate the database so that nothing can reach it. An
   instance that reports nothing may still be running.
2. Establish which backup you hold from the records of the backup, not from the restored database. Separately establish that
   the image, the configuration files and the environment are the ones that belong to it.
3. Put back the encryption keys and the signing secret of that installation from the secret source. Stored credentials cannot
   be read without their keys (§5.1). The backup does not contain them.
4. Restore. If results are shared, [quarantine them](#restoring-postgresql-or-redis-while-results-are-shared) before any
   instance starts. A new configuration generation does not do that.
5. Look at what was restored:
   - **The configuration was already initialized.** Export the values and compare them with the backup. Start a new generation
     and keep the receipt. Export again. The generation must be the new one of the receipt, the revision must be 1 and the
     values must be the ones you compared. Use the build that last started on this database, and upgrade afterwards.
   - **The backup is older than the configuration module, or older than the first import.** There is no generation to replace,
     and the command refuses. Review the deployment inputs, run the preview, and make the first import with one instance while
     the database is still isolated. It creates a generation of its own.
6. Start one instance in isolation. Check that `/ready` answers 200, that the Configuration page shows the expected revision
   as applied, and that a scheduled run is admitted.
7. End the isolation and start the others only when the backup, the receipt, the export and the readback agree. If one of them
   is missing or ambiguous, keep the isolation and find out why.

An instance that survived the restore refuses all work as soon as it reads the other history, and only a restart ends that. It
is a safety net for a mistake in step 1 and no substitute for it.

---

## 9. Security Hardening Checklist (Deployment)

- [ ] TLS termination at load balancer / proxy (let it handle cert renewal), with HSTS set THERE (one year, no preload) — the app sends none, by design (§6.2 "What the edge sets").
- [ ] The edge passes the app's security headers through untouched — the app's `Content-Security-Policy` (enforced; no `'unsafe-inline'`), `X-Frame-Options: SAMEORIGIN`, `Referrer-Policy`, `Permissions-Policy` — and never weakens one (§6.2).
- [ ] Metadata DB password rotated and not in source control.
- [ ] `DATAPIPELINES_JWT_SECRET` is high-entropy (≥ 32 bytes random).
- [ ] `DATAPIPELINES_DB_ENCRYPTION_KEY` is high-entropy (32 bytes random) and stored in a secret manager, not a plaintext env file.
- [ ] Redis password set if Redis is networked (`requirepass` on the server, `datapipelines.redis.password` on every app instance — they must match). Under the `hardened` posture an empty password with a non-loopback Redis host is REFUSED at boot ([Configuration §3.23](configuration.md#323-environment-and-posture), #189); `development` warns.
- [ ] No credential on a command line inside a container: the reference compose files give `redis-cli` its password through `REDISCLI_AUTH` in the redis service's environment, the Redis **server** its `requirepass` from that same variable through stdin (`redis-server -`, §4.2.1 — #196 took the last argv credential off the reference stack), and `mysqladmin` through `MYSQL_PWD` — an argv password is readable in `ps` by every process in the container. Check it: `docker inspect <redis> --format '{{.Config.Cmd}}'` and `docker exec <redis> ps -o args` name the variable, never its value.
- [ ] Redis `maxmemory-policy noeviction` (§4.2.1) — correctness, not tuning.
- [ ] OIDC client secrets from a secret manager, not a plaintext env file; at least one provider configured (§5.1).
- [ ] NetworkPolicy restricts app's egress.
- [ ] With the managed lake: only the app reaches the egress proxy (the chart's proxy policy does this), the proxy's config forwards only to the derived store authority (§4.3), and the proxy's network egress is limited to the object store (`lake.egressProxy.networkPolicy.storeEgress`, §6.4). A plain-`http://` store endpoint is reachable only inside the deployment's network (the proxy sees its signed requests in clear).
- [ ] Service account / IAM role has least privilege.
- [ ] Container runs as non-root user (enforced in Dockerfile).
- [ ] Container filesystem read-only except for configured volume mounts.
- [ ] Resource limits set (CPU + memory) per deployment.
- [ ] Audit log retained per compliance policy.
- [ ] No `/actuator/*` path reachable on the application port; `/actuator/prometheus` on the management port (`management.server.port`), cluster-internal only ([Observability §4.2](observability.md#42-exposure)). The management port is never published to a host or load balancer; `MANAGEMENT_SERVER_ADDRESS` defaults to loopback — setting it to `0.0.0.0` (required for k8s scraping) demands an accompanying NetworkPolicy that admits only the scraper to the management port. Because that policy selects the app pods, it isolates their app port too, so it must also carry the app-port rule you declare. The reference chart implements this check as the `management` block: `management.expose` is the opt-open switch (it pins `0.0.0.0` and renders the port and headless `Service`), and `management.networkPolicy.enabled` renders the policy. That policy carries the scraper rule on the management port plus the app-port rule from `appIngress.from`, or every source under the explicit `appIngress.allowAll: true`. The render refuses both scraper selectors empty, no app-port declaration, and a bare label map in place of a `LabelSelector`. Everything stays OFF by default ([§6.4](#64-kubernetes-recommended-for-production)).
- [ ] Internet-exposed deployments may prefer to omit `-Pdatapipelines.commit` at build time — a public `/info` commit hash maps the instance to exact source revisions.
- [ ] The `lib/` driver drop-in mount is **read-only** in the container, populated at image build or by a trusted init container, never writable by the app user; `LOADER_PATH`, if set, comes from the image — never inherited from the deployment environment (a writable `lib/` is code-execution-by-file-drop).
- [ ] Production Redis requires `requirepass` (or ACLs) **and** TLS, or is confined to a private network segment with a NetworkPolicy — it holds fully materialized caller results for up to an hour (D9). The app logs a structured WARN at startup when the Redis password is empty and the host is not loopback under `development`, and refuses to start under `hardened` ([Configuration §7](configuration.md#7-config-validation)).

---

## 10. Distribution License

- **Code**: AGPL-3.0 (see [LICENSE](../LICENSE); contributions under the [CLA](../CLA.md)).
- **Third-party runtime notices**: `:modules:app:generateThirdPartyNotices` reads the
  resolved `productionRuntimeClasspath` POMs (walking parents for inherited licences),
  plus Spring Boot's packaged jar-mode tools and both Linux GraalJS isolate POMs.
  The isolate versions come from the Dockerfile's `GRAALJS_VERSION` ARG. The generated
  file lists artifact coordinates, POM licence names, SPDX identifiers and vendored
  licence texts; unknown, missing or stale licence mappings fail the build.
- **Distribution locations**: the boot jar contains `META-INF/THIRD-PARTY-NOTICES`;
  the image also contains `/app/THIRD-PARTY-NOTICES`, readable by the application user.
  `LICENSE` at the repository root covers the product's own code. The generated
  notices are build outputs, not a hand-maintained root `NOTICE` file.
- **Optional drivers**: `-Pmysql` and `-Poracle` include their drivers and corresponding
  notices only in those builds. MySQL declares GPL-2.0-only with the Universal FOSS
  exception; Oracle's FUTC is identified as `LicenseRef-Oracle-FUTC` (no SPDX-listed
  identifier). Operators remain responsible for their use and redistribution terms,
  including drivers added through `lib/` after the build.
- **Coverage boundary**: these notices cover Maven runtime components and the isolate,
  not the base operating system, separately downloaded DuckDB extensions
  ([#692](https://github.com/msabiransari/datapipelines/issues/692)), or vendored browser
  assets ([#693](https://github.com/msabiransari/datapipelines/issues/693)).
  See [Development §10.2](../DEVELOPMENT.md#102-quality-tooling) for the generation and update procedure.

---

## 11. What's Out of Scope for v1

- **Managed / SaaS deployment**: future commercial offering.
- **Multi-tenant isolation**: single-tenant v1.
- **High-availability Postgres in our chart**: operator provides managed PG.
- **Backup automation**: operator responsibility; we provide runbook.
- **Air-gapped deployment**: should work (no phoning-home telemetry) but not explicitly tested in v1.
- **Federated deployments** (independent installations sharing state or federating queries across each other): not supported. Multi-instance horizontal scaling (§6.2) is a different thing and *is* supported.
- **Execution hand-off / resumption**: an execution is pinned to the instance that started it and is aborted rather than migrated (§6.2, §8.3.1).

---

## Appendix A: Reference compose.yml Sketch

This sketch **boots** — it satisfies every §5.1 startup requirement. Removing any of the marked items produces a container that exits during context startup, not one that runs degraded. `deploy/compose.yml` is the real file; every secret below comes from `deploy/secrets.env` under **the same name the app binds**, so the same file is sourceable by a bare `java -jar`, a systemd `EnvironmentFile` or a Kubernetes `Secret` ([Environments §4](environments.md#4-loaders)).

```yaml
services:
  datapipelines:
    image: ghcr.io/datapipelines/datapipelines:1.0.0
    ports:
      - "8080:8080"
    environment:
      SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/datapipelines
      # REQUIRED — two logins, set up by `postgres-roles` below (§4.1.1).
      SPRING_DATASOURCE_USERNAME: dp_runtime
      SPRING_DATASOURCE_PASSWORD: ${SPRING_DATASOURCE_PASSWORD}
      SPRING_FLYWAY_USER: dp_migrator
      SPRING_FLYWAY_PASSWORD: ${SPRING_FLYWAY_PASSWORD}

      DATAPIPELINES_REDIS_HOST: redis
      # REQUIRED whenever redis runs with --requirepass. Must be the SAME value
      # the redis service below is started with, or every Redis call fails at runtime.
      DATAPIPELINES_REDIS_PASSWORD: ${DATAPIPELINES_REDIS_PASSWORD}

      # REQUIRED, no fallback. Generate once: openssl rand -base64 32
      DATAPIPELINES_JWT_SECRET: ${DATAPIPELINES_JWT_SECRET}
      # REQUIRED, no fallback. Exactly 32 bytes base64: openssl rand -base64 32
      # Losing this makes every stored datasource credential unrecoverable.
      DATAPIPELINES_DB_ENCRYPTION_KEY: ${DATAPIPELINES_DB_ENCRYPTION_KEY}

      # REQUIRED: at least ONE authentication method (ConfigValidator §7) — an OIDC
      # provider configured below, or local accounts (auth.md §5A: set
      # DATAPIPELINES_AUTH_LOCAL_ENABLED=true plus a one-time seed for
      # DATAPIPELINES_AUTH_BOOTSTRAP_ADMIN_EMAIL, which names the first admin either way).
      # These names are referenced by the providers list in application.yml below;
      # Google is only an example — Microsoft/Okta/Keycloak/any OIDC IdP works.
      GOOGLE_CLIENT_ID: ${GOOGLE_CLIENT_ID}
      GOOGLE_CLIENT_SECRET: ${GOOGLE_CLIENT_SECRET}
    volumes:
      # The OIDC provider list is a nested structure — supply it as YAML.
      - ./application.yml:/etc/datapipelines/application.yml:ro
    depends_on:
      postgres-roles:
        condition: service_completed_successfully
      redis:
        condition: service_healthy
    restart: unless-stopped

  postgres:
    image: postgres:16-alpine
    environment:
      POSTGRES_DB: datapipelines
      # The administrator. The application is never given it.
      POSTGRES_USER: datapipelines
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD}
    volumes:
      - postgres-data:/var/lib/postgresql/data
    restart: unless-stopped

  # Makes the application's two logins, before every start; harmless the second time.
  postgres-roles:
    image: postgres:16-alpine
    entrypoint: ["/bin/sh", "/opt/postgres-roles/provision-roles.sh"]
    environment:
      PGHOST: postgres
      PGDATABASE: datapipelines
      PGUSER: datapipelines
      PGPASSWORD: ${POSTGRES_PASSWORD}
      SPRING_DATASOURCE_USERNAME: dp_runtime
      SPRING_DATASOURCE_PASSWORD: ${SPRING_DATASOURCE_PASSWORD}
      SPRING_FLYWAY_USER: dp_migrator
      SPRING_FLYWAY_PASSWORD: ${SPRING_FLYWAY_PASSWORD}
    volumes:
      - ./postgres:/opt/postgres-roles:ro   # deploy/postgres in the repository
    depends_on:
      - postgres
    restart: "no"

  redis:
    image: redis:7-alpine
    # noeviction is REQUIRED (§4.2.1): eviction silently destroys results,
    # idempotency keys, and cancellation flags. Same password as the app above,
    # in the environment only: the server reads it from stdin, redis-cli from
    # REDISCLI_AUTH — never on argv (§4.2.1, #196). `$$` keeps the expansion in
    # the shell; `user: redis` because the wrapper is sh, not redis-server.
    user: redis
    environment:
      REDISCLI_AUTH: ${DATAPIPELINES_REDIS_PASSWORD}
    command:
      - sh
      - -c
      - |
        exec redis-server - --maxmemory 512mb --maxmemory-policy noeviction <<EOF
        requirepass $$REDISCLI_AUTH
        EOF
    healthcheck:
      test: ["CMD", "redis-cli", "ping"]
      interval: 10s
      timeout: 5s
      retries: 5
    restart: unless-stopped

volumes:
  postgres-data:
```

The mounted `application.yml` needs only the provider list (everything else has a default or is set above):

```yaml
datapipelines:
  auth:
    oidc:
      providers:
        - name: google
          client-id: ${GOOGLE_CLIENT_ID}
          client-secret: ${GOOGLE_CLIENT_SECRET}
          issuer-uri: https://accounts.google.com
          approved-origins: ${DATAPIPELINES_AUTH_GOOGLE_APPROVED_ORIGINS:https://oauth2.googleapis.com,https://www.googleapis.com,https://openidconnect.googleapis.com}
          display-name: "Sign in with Google"
```

The shipped Google entry approves the token, signing-key and user-info origins shown above.
To trust only the issuer, put `DATAPIPELINES_AUTH_GOOGLE_APPROVED_ORIGINS=` in `deploy/secrets.env` before first import.
A comma-separated list replaces all three defaults. An omitted variable keeps them.
Restarting reports changes to an imported entry. Use the identity provider administration to change its stored approvals.

Format and further provider examples: [Auth §5.1](auth.md#51-provider-configuration-generic) and [§11.1](auth.md#111-oidc-provider-configuration). Full key template: [Configuration §5](configuration.md#5-full-applicationyml-template).

---

## Appendix B: Demo Quickstart — the Published Sample Data

The sample data is **published, versioned artifact sets** (one per family), not
something the app downloads: loading it is a deployment step (sample-data design
D5). Any deployment that pulls the same version gets the same databases, byte for
byte in content. The build scripts that produce them live at
[`scripts/sample-data/`](../scripts/sample-data/README.md) (nyc family),
[`scripts/sample-data-trade/`](../scripts/sample-data-trade/README.md) (trade
family) and [`scripts/sample-data-lake/`](../scripts/sample-data-lake/README.md)
(**dp-lake**); everything below is the consuming side.

Three independent families, each behind its own compose profile and app.sh flag —
an engineer spins up exactly the data they need:

| Family | Flag / profile | What you get |
|---|---|---|
| **nyc** (mobility) | `--demo nyc` / profile `demo-nyc` | NYC TLC yellow-taxi trips on Postgres (~4.9M sampled rows, plus rollups), NOAA weather on MySQL, TLC reference on SQLite — 3 datasources + 6 example pipelines |
| **trade** (trade/v4) | `--demo trade` / profile `demo-trade` | US Census monthly imports/exports at HS-6 grain on **DuckDB** (2.4M rows), UN Comtrade mirror statistics on MySQL, Federal Reserve H.10 exchange rates on SQLite — 3 datasources + 3 example pipelines |
| **lake** (dp-lake) | `--demo lake` / profile `demo-lake` | NYC TLC high-volume for-hire trips as Parquet and Iceberg on S3, **read in place** — 1 `LAKE` datasource (`sample-lake`) whose registry is seeded from the published `manifest.json`, + 1 four-engine example pipeline. No loader, nothing downloaded at start |

Any combination is fine — the app's bootstrap keys are comma-separated lists built
from the active families, and the MySQL service is shared.

The public marketing site's [`/demo-data` page](https://datapipelines.co/demo-data)
renders these published manifests as documentation — every table, row count, source
and licence per family, generated from the same manifest files the loader verifies
(vendored at `modules/web/src/main/resources/site/demo/`, pinned to the versions
above). It is the page to hand anyone who asks what the demo contains.

### The demo API: every seeded pipeline is a published endpoint (#224)

Seeding a demo family now also publishes each seeded pipeline as a **`GET`
endpoint** under `/demo/…` and binds them all to ONE public `api_caller` key —
`demo-public-key`, minted at boot from `datapipelines.bootstrap.demo-api-key`
(default `dpk_DEMOPUBLIC42.…`, configuration.md §3.18). The key is **public by
design**: the same value renders on the `/demo-data` page's "Call it as an API"
section, and an outsider can call any demo endpoint with it and no account
(rest-api.md §19.8 is the worked example, including the per-key request budget —
60 requests per 60 s per key, `429 rate_limit.exceeded` — and the lake family's
gate: the lake endpoint pays S3 egress per call, so it is published only while a
budget stands behind it). Blank the setting in `deploy/secrets.env` and the next
boot revokes the managed demo key and removes the page section; where authoring is enabled,
it also retires the demo APIs so they stop serving. Change the value and the next boot
rotates the key. Retraction, like a manifest that no longer
names a path, goes through the API lifecycle (#889), and what it achieves depends on the
authoring capability (`datapipelines.deployment.authoring-enabled`, configuration.md §3.19):

- **Authoring enabled (the default):** a demo API that was released is retired, never
  deleted — its draft is purged and every released version discarded, so the row and its
  history stay and nothing serves. The revoked demo key gets `401`; any other caller whose
  key is still valid and bound to the path gets `503 endpoint.pipeline_not_released`.
  Setting a key (or naming the path) again releases a new version of the same API.
- **Authoring disabled — a known limitation (#897):** the version verbs refuse there, so a
  demo API that was released is **not** retired. Blanking the key still revokes
  `demo-public-key`, but the API keeps its released versions and **keeps serving to any
  other valid key bound to it**; each boot logs one INFO line,
  `event=demo.endpoint_retire_deferred path=… pipeline=…`, per such API. Until #897 lands,
  an operator who needs those paths dark revokes every other key bound to them on the
  `/api-keys` page, or retires the API on a boot with authoring enabled.

Nothing changes for keys real users mint on the `/api-keys` page.

The **lake** family is different in kind from the other two and the difference is
worth stating before the commands: it has a compose profile and a `--demo` flag
like its siblings, but **no loader service**, because nothing is loaded. What
`--profile demo-lake` turns on is the datasource registration and the manifest
import; the data itself stays in the bucket and is read at query time — see
"dp-lake — the family with no loader" below.

### One command

The base URLs and the pinned versions live in **`deploy/env/defaults.env`**, which is
tracked — a data change is a new version directory and a commit, so what a
deployment loads is visible in the repository. From a checkout that builds its own
image, the whole thing is:

```bash
./app.sh --start --demo nyc,trade,lake
```

For the raw compose path, set the family ON markers your invocation wants and pass
the same env files `app.sh` does — secrets last:

```bash
SAMPLE_NYC_ON=1 SAMPLE_TRADE_ON=1 SAMPLE_LAKE_ON=1 docker compose \
  -f deploy/compose.yml -f deploy/compose.local-build.yml \
  --env-file deploy/env/defaults.env \
  --env-file deploy/secrets.env \
  --profile demo-nyc --profile demo-trade --profile demo-lake up -d --wait
```

`--wait` returns when the app is healthy, and by then the artifacts have been
downloaded, every checksum verified, the databases restored, the SELECT-only demo
login created, and the families' datasources registered.

The `nyc` and `trade` families also build the jar with `-Pmysql` (see the driver
note below); `lake` alone does not need it.
`./app.sh --stop` and `--status` take the same `--demo` list, so the demo services
are not left running invisibly. **`./app.sh --clean [--yes]` is the clean slate:** it
stops and removes the project's containers, then deletes the METADATA volume
(`<project>-postgres-data` — pipelines, templates, executions, users, API keys,
workspaces, datasource rows) by explicit name, and keeps `<project>-mysql-data` (demo
source data) and `<project>-sample-data` (the downloaded artifacts). It asks for the
project name back on a terminal, or needs `--yes` without one; the next `--start`
migrates a fresh database and re-seeds the demo. Sign-in users are re-created on their
next login; API keys must be minted again. **Demo is a flag, not an environment**
([Environments §5](environments.md#5-demo)): `DATAPIPELINES_DEMO` is the source of
truth, `--demo` merely sets it, and the `hardened` posture refuses it at boot. The
per-family `--demo-nyc` / `--demo-trade` switches are gone; the families are
`nyc`, `trade` and `lake`, and an unknown name is refused by name.

**MySQL driver.** MySQL Connector/J is GPL with a FOSS exception and is *not* in
the default build (§3.5, [Datasources §10.2](datasources.md#102-strategy)). The
`sample-weather` and `sample-trade-world` datasources are MYSQL, and bootstrap
registration fail-fasts startup with `datasource.driver_not_loaded` without it.
Build with the driver:

```bash
./gradlew -Pmysql :modules:app:bootJar && docker build -t datapipelines:local .
```

or drop the jar into `lib/`. `./app.sh --start --demo nyc[,trade[,lake]]` does the
`-Pmysql` build for you.

### Point an agent at it — three steps

1. **Log in** with the account `./app.sh --start` prints. The demo needs **no OIDC
   client at all** ([Auth §5A](auth.md#5a-local-password-accounts-optional)): local
   password accounts are enabled and the first admin gets a GENERATED one-time
   password, written to `deploy/secrets.env` at first scaffold and forced to change
   at first sign-in. `app.sh` reads the seeded account back **out of the database**
   after the stack is healthy and prints the login that actually exists — the seed
   fires once, at row creation, so a `DATAPIPELINES_AUTH_BOOTSTRAP_ADMIN_EMAIL`
   changed later names an account that was never created ([Environments
   §8](environments.md#8-first-login)). The first login lands you in the shipped
   `demo` workspace — workspaces are created by super admins, not provisioned per
   user ([Auth §4.2](auth.md#42-user-provisioning) step 4, D-R11) — which is where
   the example pipelines are seeded.
2. **Create your MCP key** after signing in: open the [Keys page
   (UI Screens §4.19)](ui-screens.md#419-api-keys-keys-v2--the-one-creation-path-for-every-kind)
   at `/api-keys`, choose **New API key**, select kind `mcp`, and choose a role the
   creator may give under the subset rule. The demo's bootstrap super admin may
   choose any offered MCP role; authors, promoters and workspace admins may also
   create MCP keys, but viewers cannot. Copy the plaintext from the one-time reveal.
   To rotate a key, revoke it on the Keys page and create another. REST clients can
   create one with `POST /api/v1/auth/api-keys` ([Auth §7.4](auth.md#74-issuance),
   [REST API §16.1](rest-api.md#161-api-keys-creation-is-on-the-keys-page--keys-v2)).
3. **Give the agent the MCP endpoint** `http://localhost:8080/mcp` and that key.
   It can list the seeded pipelines, read the three sample datasources' schemas,
   and execute `nyc/mobility/revenue_by_borough` or `nyc/mobility/rainy_vs_dry_ridership` immediately —
   see [MCP Server](mcp-server.md).

### What the demo profile turns on

The profiles add a `mysql` service and the families' one-shot loaders, and point
the app at the files they place on a read-only volume. The scaffolded
`deploy/secrets.env` enables **local password accounts** so the demo needs no OIDC
client, and names the account the credential lands on; the password itself is a
secret and is GENERATED into that same file — never a constant in a tracked file, on
an app that binds every interface ([Auth §5A.2](auth.md#5a2-seeding-the-first-admin)).
There is now exactly ONE place the credential is written and ONE place it is read
back from, which is why `app.sh` can print a login that works. It also sets the §7
demo posture: `member-datasources-enabled=false` (an
open datasource form on a public server is an SSRF and port-scan primitive —
demo users get the seeded datasources only). Without `--profile demo` none of
it exists: both `datapipelines.bootstrap.*` keys are paths and empty means
off, so the non-demo stack is configured exactly as it was.

The demo datasources are protected in three independent layers: workspace-scoped
access, the `is_readonly` flag on the datasource row
([Datasources §5.7](datasources.md#57-readonly-datasources-flag-semantics-and-enforcement-layers)),
and a database login granted `SELECT` and nothing else — created by the loader,
never assumed. The SQLite entry additionally opens its file with the driver's
read-only mode ([Datasources §8A.4](datasources.md#8a4-sqlite-read-only-open-mode)).
On a public demo, add the §9 hardening item that belongs with this posture:
egress-restrict the app container's network, so a datasource anyone can reach
cannot become a path to anywhere else.

### The loader

`deploy/sample-data/load.sh <base-url> <version>` is what the one-shot services
run. Its contract, in order: download every artifact the manifest names, verify
**every** checksum, and only then touch an engine — a corrupted download can
never leave a half-loaded database behind. Each engine then gets a
`_sample_meta(version)` marker, written **last**, so a re-run of a loaded
deployment skips it and a failed engine is retried cleanly on the next start.

It runs as two services because no pinned image carries both a Postgres and a
MySQL client, and installing one at container start would put an unpinned package
fetch in the one place that has to be reproducible.

### Demo Postgres sizing (T200, 109 §E)

The `postgres` service that the **nyc** family restores into carries the demo's
biggest table — `trips`, ~804 MB, ~4.9M sampled rows plus rollups — against the
Postgres image's compiled defaults (`shared_buffers=128MB`, `random_page_cost=4.0`
tuned for spinning disks). Under load, a simple year-2024 aggregate therefore
ran in ~21 s: nearly every page came from the OS cache, but the planner kept
choosing plans as if each random page cost a seek. The compose file sets:

```
command: postgres -c shared_buffers=512MB -c effective_cache_size=1536MB
                -c work_mem=32MB -c random_page_cost=1.1
```

with the container's memory reservation raised to 1 GB to match. The numbers are
shaped by the data: `shared_buffers` ≈ half the restored set, `effective_cache_size`
≈ shared_buffers plus the OS page cache the box actually has, `work_mem` enough for
the demo's hash joins and sorts, and `random_page_cost=1.1` because the volume sits
on SSD. **This is demo sizing, not production advice** — the operator's own
datasource is their own DBA's, and the app never tunes a database it did not bring.

Measured on a quiet box (109 §E), year-2024 airport-count query
(`pu_location_id IN (1, 132, 138)`, three runs cold→warm): compiled defaults
**42.7 s → 23.9 s → 8.6 s** (buffers read=43,871 — nearly every page from disk);
sized flags **20.5 s → 9.6 s → 8.1 s** (buffers hit=46,795, read=0 — the working set
fits the 512 MB). The win is the cold/cache-pressured run, ~2.1×; warm steady-state
is unchanged, as expected when the OS cache already holds the table. A composite
index `(pu_location_id, pickup_date)` on the artifact itself (the datasource is
readonly to agents, so the artifact is the only place an index can come from) takes
the same query to **~0.95 s cold / 0.09 s warm** (index-only scan, 196 buffer hits)
— see the 109 handback for the artifact decision.

### dp-lake — the family with no loader

`sample-data/lake/<version>/` is different in kind from the two above and the
difference is the point: **it is read in place**. Nothing is downloaded at demo
start and nothing is restored into an engine. The `sample-data-lake` one-shot
service runs `deploy/sample-data/place-lake.sh` to place the repository's bootstrap
and example files on the shared volume; it does not download the dataset.
The query engine reads the Parquet objects over HTTPS and fetches only
the ones a query's predicates name.

What is published (build runbook:
[`scripts/sample-data-lake/README.md`](../scripts/sample-data-lake/README.md)):

| Object set | Shape | Read when |
|---|---|---|
| `hvfhv_zone_day`, `hvfhs_companies` | one Parquet file each, single-digit MB | every run of the showcase pipeline |
| `hvfhv_trips_sample` | Parquet, one file per month, ~500 MB total | a trip-level question; one month is ~21 MB |
| `hvfhv_trips` | Parquet partitioned by `pickup_date`, ~7 GB over ~730 objects | **only the day partitions a query names** |
| `hvfhv_trips_iceberg` | an Apache Iceberg table, ~500 MB | the Iceberg read path |
| `manifest.json` | — | the registry seed: `tables[]` carries name, format, path, partition column, row count |

**Egress is the operating cost to watch, and it is bounded by the query, not by
the artifact.** A demo session running the shipped pipeline at its default
one-month window reads a few MB. The exposure is a visitor who writes
`SELECT * FROM hvfhv_trips` with no date predicate — a ~7 GB full scan at S3
egress prices, per run. Set a bucket request-rate or budget alarm before the lake
demo is announced.

Because there is no loader, the consuming side of this family is a datasource
registration — shipped in round 089 as the `lake` demo family: the `sample-lake`
LAKE datasource is registered create-if-absent from
`deploy/sample-data/bootstrap-datasources-lake.yml`, which also imports the
published `manifest.json`'s `tables[]` into the dp-catalog registry
([Datasources §8A.1](datasources.md#8a1-file-shape), §8C). The showcase pipeline
ships in its own examples file (`scripts/sample-data/content/examples-lake.json`)
and the seeder loads it exactly when `sample-lake` is registered (the
`requires_datasources` gate — [environments.md §5](environments.md#5-demo)).
It needs egress to S3 (or a configured mirror) whenever a lake query runs.

### Resetting an engine volume desyncs the demo login

The loader creates the `dp_demo_ro` login with the passwords from the env files,
and bootstrap registration is **create-if-absent — it never updates an existing
datasource row** (§8A). So if you delete an engine's data volume
(`docker volume rm dp-mysql-data`) or rotate a `SAMPLE_*` password, the
freshly created login no longer matches the credential the app stored at the
original bootstrap, and that datasource fails validation in the UI while the
engine itself is fine. The repair is to re-run registration for the stale entry
only:

```bash
docker exec dp-postgres-1 sh -c \
  'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "delete from datasources where name='"'"'sample-weather'"'"';"'
docker restart dp-datapipelines-1   # bootstrap re-registers with the current env password
```

(2026-08-30: hit live — a recreated MySQL volume left `sample-weather` failing
UI validation until its row was re-registered this way.)

### Re-publishing is a new version

Version directories are immutable (design §4). Any change to the data — a wider
window, a different sample, a corrected lookup, even a typo — is published as
`v2` under a new prefix; `v1` is never edited. Consumers pin the version
(`SAMPLE_VERSION`), and nothing references a `latest` alias. This is what makes
"the same version means the same data" a fact rather than a hope, and it is why
the loader refuses a manifest whose `version` does not match the directory it
came from.

### Publish confirmation & release rehearsal — the drift guards

Two guards bracket every publish and every release rehearsal. Both exist
because of T70 (2026-09-02): the published `v1` `examples.json` still carried
the `${}` interpolations 042 had already migrated out of the repo copy, the
demo 500ed on every fresh first login for two days, and nothing compared the
published bytes with the repo's.

1. **Before confirming an upload** (and in every release rehearsal), run the
   published-drift guard for the version the demo pins:

   ```bash
   ./scripts/sample-data/check-published.sh v2                  # nyc (mobility), the default family
   ./scripts/sample-data/check-published.sh --family trade v2   # the trade family
   ./scripts/sample-data-lake/check-published.sh --family lake v1   # dp-lake (a different contract, below)
   ```

   It fetches the published manifest and `examples.json`, and fails unless the
   published copy, the published manifest's declared checksum, and the family's
   repo `content/examples.json` all agree. `--family` selects all three of the
   repo copy, the base-URL variable (`SAMPLE_BASE_URL` for nyc,
   `SAMPLE_TRADE_BASE_URL` for trade) and the default published prefix. Against
   an unpublished version it fails on the manifest fetch — which is the upload
   gate itself. Set the family's base-URL variable to check a mirror or a
   locally staged build (`file://…/scripts/sample-data/work`, or the local-serve
   recipe in `app.sh`). Network by nature, so it is a rehearsal step, never part
   of `./gradlew build`.
   The **lake** family's guard is a separate script because it checks a different
   thing. That family has no `examples.json` — its content lives with the nyc
   family — so what can drift is not content but the objects themselves. It
   fetches the published manifest, refuses a manifest whose `version` disagrees
   with its directory, **fails if any provenance row still carries
   `license_verified: null`**, samples one object per table and compares SHA-256,
   and fetches the Iceberg metadata file to confirm every location it records
   sits inside the published prefix — an Iceberg table that still names a build
   machine's directory is unreadable, and nothing about an object listing shows
   it. Folding two unrelated contracts behind one `--family` flag would make
   "check-published passed" mean two different things.
2. **The repo copy is validated in `build`** — the templates module's
   `SampleDataExamplesContentTest` runs every shipped template and pipeline
   through the app's own save-time validators (049 C1), so content the seeder
   would refuse cannot merge. `verify.sh` step 5 remains structural only; the
   two checks are different jobs and each says which it does.

### Licence gate — before serving this data publicly

Every `provenance` row in `manifest.json` ships `license_verified: null`. The
build verifies no licence and claims none; the licence strings are research
claims carried with their evidence links in each family's `sources.lock`
(`scripts/sample-data/`, `scripts/sample-data-trade/`,
`scripts/sample-data-lake/`).

**Publishing with any `license_verified` still null blocks go-live** (design §8).
Verify each source's current terms, record the date, and swap — do not ship — any
dataset that fails. This applies to datapipelines.co; a self-hosted evaluation
loading the artifacts for its own use is a different question, and one for the
operator.

---

## Appendix C: Change Log

| Date | Version | Author | Change |
|---|---|---|---|
| 2026-12-29 | v1.114 | 1350 (#1350) — renumbered at merge after v1.111 | **New §3.1A:** the Pages store operator image. **§7.4:** sizing and compatibility of managed content stores, migration consent, capacity reservations, the WAL custodian with its permit helper and drain probe, backup, restore and recovery evidence, and the `custody-v1` upgrade of both witness kinds. |
| 2026-12-27 | v1.113 | 1431 (#1431) — renumbered at merge after v1.111 | **§4.1.1:** the three refusals of an interrupted, held or disagreeing workspace, the exclusive V83 and V84 cutover with its rollback checks, and what a restore may leave. |
| 2026-12-25 | v1.112 | 1348 (#1348) — renumbered at merge after v1.111 | §6.4 documents Pages limits and deployment custody. |
| 2026-12-27 | v1.111 | local sign-in (#1417) | **§5.1:** which app signs in without an authenticator, the network exposure this accepts, and how to close it. |
| 2026-12-26 | v1.110 | V81 / Business V7 (#1239, OAuth grants) | **§5.1, Business bullets, and §8.4:** V81 and Business V7 in the start-up order, their empty upgrade and the rollback limit. |
| 2026-12-26 | v1.109 | Google startup (#1410) | The Google example lists the additional origins used during discovery. |
| 2026-12-23 | v1.108 | 1338 (#1338, browser entry approval) | **§5.1, Business bullets:** V79 and Business V4 in the start-up order, the zero-entry upgrade and the entry review it needs, and the rollback pointer. |
| 2026-12-22 | v1.107 | 1337 (#1337, shared login directory) — renumbered at merge after #1329's v1.98 | **§5.1, Business bullets:** the start-up order gains V78, Business V3 and the final reconciliation; earlier versions must be stopped before the first V78 instance starts. |
| 2026-12-25 | v1.106 | configuration acceptance (#1367) | **§8.5** (new): the order of the steps when a release installs managed settings on every deployment, and when a metadata database is restored. **§8.2** names the one managed setting that this build ships. |
| 2026-12-25 | v1.105 | configuration editor (#1366) — renumbered at merge after #1329's v1.98 | **§1** gains "Activity window on first start": check `DATAPIPELINES_UI_ACTIVELY_DEVELOPED_DAYS` before the first start with managed settings, what a bad value does, and where the window is changed afterwards. |
| 2026-12-23 | v1.104 | configuration refresh (#1363) — renumbered at merge after #1329's v1.98 | **§6.2** adds how each instance follows the settings held in PostgreSQL, the three conditions in which `/ready` is 503 because of them, what ends each one, and the 3 connections per instance that the refresh has to itself. |
| 2026-12-23 | v1.103 | configuration commands (#1362, round 4) — renumbered at merge after #1329's v1.98 | **§8.2** says that a proposal `config-reset` cannot read from stdin is a failure and not a refusal: exit `1`, one line on stderr, nothing submitted and no audit row. The exit-1 row says which stderr a refusal gives and which any other failure gives. A document longer than 64 KiB is refused like any other invalid one, whatever it holds. |
| 2026-12-23 | v1.102 | configuration commands (#1362, round 3) — renumbered at merge after #1329's v1.98 | **§8.2** separates what the host commands store from what the history shows: the operator is the actor (`host:<name>`), the reason and the backup reference stay in the accepted command, and the history shows only the changed keys' before and after values, never the submitted document. The exit-1 row and the first-start paragraphs say that a refused change tries to write one audit row where storage permits: none on a database that never started, one without a revision on an initialized installation whose marker was reset or removed. A repeat under the same operation ID with a number in another form (`7.0`, `7e0` for `7`) is a conflict. |
| 2026-12-22 | v1.101 | configuration commands (#1362) — renumbered at merge after #1329's v1.98 | **§8.2** adds the offline procedures: export, repair of a stored value, and a new generation after a restore, with the steps the operator confirms outside the command. **§5.1** adds the three commands to the stdout and exit rule. |
| 2026-12-22 | v1.100 | configuration upgrades (#1361) — renumbered at merge after #1329's v1.98 | **§5.1** states the stdout and exit rule of `dp-admin config-preflight`. **§8.2** adds the preview command, what startup does for each release history, what a release that replaces managed values must disclose, and why an upgrade refused before any step lists no changes. **§8.3** runs the preview before the upgrade. |
| 2026-12-22 | v1.99 | configuration bootstrap (#1360) — renumbered at merge after #1329's v1.98 | **§5.1 and §8.2** cover guarded startup and the V80 first import, including resolved deployment values and refusal before startup when a managed entry cannot be resolved. |
| 2026-12-22 | v1.98 | 1329 (#1329) | **§4.3:** a new "The app must reach" bullet — a LAKE runtime without the bundled extension directory downloads a missing DuckDB extension directly from `extensions.duckdb.org`, never through the managed lake's store-only proxy; the shipped image bundles the four extensions at build time, and reference Compose and the default Helm chart make no runtime extension download. No behaviour change. |
| 2026-12-21 | v1.97 | 1009 (#1009) | **§6.6:** explain how the cgroup v1 inherited limit enters process memory admission and which ancestors are visible on v2. |
| 2026-12-18 | v1.96 | 1293 (#1293, provider registry, round 5) | **§5.1, Business bullets:** the start-up order with Business enabled — public migration, provider configuration import, Business migration — and what an operator configures before enabling Business on an installation with identity links. |
| 2026-12-16 | v1.95 | 1289 (#1289, R02b result recovery) | **§7.2:** what an operator does after restoring PostgreSQL or Redis while results are shared. Nothing changes for the shipped configuration. |
| 2026-12-13 | v1.94 | 1265 (#1265) — renumbered at merge after #1237's v1.93 | **§6.6:** the process memory admission gains the *writer* term with the lake on: each open delivery's append writer database, `min(staging-memory-limit, 512 MiB)` (2 × 512 MiB = 1 GiB at the shipped defaults), so the enabled non-heap terms total 5 GiB. A container that admitted 4 GiB plus the heap within 90 % of its limit with no more than 1 GiB to spare now refuses to start: raise the limit, or lower `scratch-bytes`, `max-delivery-bytes` or `staging-memory-limit`. |
| 2026-12-12 | v1.93 | 1237 (#1237, management member MFA, round 8) | **§5.1, rewrap bullet:** `pending` counts every setup still open on an older key; each run first closes those expired more than a minute, waiting for one completing at that moment. Removal is of an additional `encryption-keys` version; version 1 stays configured because the `env` provider refuses to start without it. |
| 2026-12-12 | v1.92 | 1237 (#1237, management member MFA, round 7) | **§5.1:** `dp-admin mfa-rewrap` now prints `pending=<n>` on both its stdout summary and its stderr incomplete line, explains `remaining` vs `pending`, requires `remaining=0 pending=0` after every replica runs the new current key, and links to the [Datasources §7.3](datasources.md#73-key-rotation) shared-key retirement checklist. |
| 2026-12-12 | v1.91 | 1237 (#1237, management member MFA, round 6) | **§5.1:** after either issuer supplies an enrollment token, begin a fresh sign-in and use the token within 15 minutes. |
| 2026-12-12 | v1.90 | 1237 (#1237, management member MFA, round 2) | **§6.2, "What the edge sets":** new item — the edge passes `Host` through unchanged and the operator either declares it in `datapipelines.auth.trusted-proxies` or sets `datapipelines.auth.base-url` to the public `https` origin; with neither, no one can complete sign-in, and the refusal's log line is shown; an edge that rewrites `Host` needs `base-url`. **§5.1, MFA bootstrap:** `dp-admin` writes stdout last and only on exit 0 (a nonzero exit means nothing usable was delivered; run it again); `mfa-rewrap` runs one transaction per member, passes over a seed it cannot rewrap, names it on stderr and exits 1, and the remedy (reset that member's factor). |
| 2026-12-11 | v1.89 | 1236 (#1236, the metadata database's logins) — renumbered at sync after #1229's v1.88 | New **§4.1.1**: the runtime, migration and administrator logins, the provisioning step, the sample loader's own login (and the sample step's required variables and pre-mutation identity/database refusals). **§5.1 item 1:** the migration login is required. **§8.3:** the one-time upgrade step (steps 6–9 renumbered 7–10). **§8.4:** rolling back V70. **Appendix A:** the sketch has both logins and `postgres-roles`. |
| 2026-12-11 | v1.88 | 1229 (#1229) | **§3.1.1:** search saved SQL for `attach` and `import database`, and check each lake's `attach` locations, before crossing to DuckDB 2.0. |
| 2026-12-11 | v1.87 | 1229 (#1229) | **§3.1:** require the bundled table-function review before refreshing catalog expectations on a DuckDB upgrade. |
| 2026-12-10 | v1.86 | 1229 (#1229) | **§3.1:** the image bundles the DuckDB extensions for core v2.0.1. **New §3.1.1 "Upgrading a deployment across DuckDB 2.0":** the saved SQL to compare first, which database files 1.5 can still open, and the rollback that keeps the writes made on 2.0. |
| 2026-11-25 | v1.85 | 1122 (#1122, dashboard-embedding relay) | **New §6.2B "Streams through a reverse proxy or load balancer":** the two headers every stream answer now carries (`Cache-Control: no-store, no-transform`, `X-Accel-Buffering: no`) and what each asks for, the seven rules (H1–H7) each hop in front must hold, the measured Caddy 2.10.2 / nginx 1.30.7 table of 2026-11-23, the per-product settings ("What to set, hop by hop": nginx `proxy_buffering off` **and** `gzip off` — the two H1/H2 switches together — Caddy needs nothing, and the platform classes H6 names), what a held stream looks like (a round-number cut is a clue, not proof), and a bounded ten-second check over a live execution whose `--max-time 10` bound is curl's own (not an external `timeout`), so the status and MIME survive a stream still open at the ten-second mark, and which classifies a refusal, a transport failure, a missing status line, a zero-frame answer or an immediate burst that then closes as INCONCLUSIVE rather than buffering. The `Cache-Control` row notes the stream value; the LB idle-timeout row becomes "silence 60 s or more, total request above the longest refresh" and points at §6.2B. |
| 2026-12-04 | v1.84 | promotion-tree-walk, APIs as rows | **§6.3A:** an API travels only to a level-2 target; a sender lists no API against a level-1 target. |
| 2026-12-02 | v1.83 | 523 (#523, promotion walks the tree) | **§6.3A:** the upgrade order (either server first: `steps_unsupported` from a new sender, `sender_outdated` from a new target; no API promoted until #879); the datasource pre-check runs before the first step; the request-body cap applies per step, and the steps saved before a refused one stay. |
| 2026-11-22 | v1.82 | 1064 (#1064, js-rendered T13) — renumbered at final sync after #1039's v1.81 | **What the edge sets (§6.2's table):** a row for `Access-Control-Allow-Origin: *` on a font file's successful answer under `/vendor/fonts/` only (never on an error answer, never with a credentials header), so a page of another origin that loads the datapipelines-dashboard client's stylesheet can use its fonts. |
| 2026-11-21 | v1.81 | 1039 (#1039) | **§8 rollback:** V67 needs no barrier — an older image refuses mutations by itself; drain with `mutations-enabled=false` (which now withholds fresh mutations only, so retries and polling of admitted runs still answer). New note: the replay digests derive from `DATAPIPELINES_JWT_SECRET`, so rotating it during the replay window turns retries into new requests — rotate with mutations drained. |
| 2026-11-21 | v1.80 | 1036 r2 (#1036) | **§8.3 step 5:** the report runs before the migrations, so it reads the previous release's schema — a route stored before V65 is reported as a `GET` route (held by `LocalWriteCompatibilityPackagedIntegrationTest`: the packaged command on V64, then on the current schema). |
| 2026-11-21 | v1.79 | 1036 (#1036) | **§8.3** gains step 5, the pre-deploy check for the single-database write transaction: run `scripts/local-write-compatibility-report.sh` (offline, read-only, no customer connection) with the new jar over current, schedule-pinned and API-pinned versions, and act on each `refused` line before deploying (DAG Executor §16.6/§16.7). The later steps renumber. **§8.4:** the V66 older-image boundary. The image refuses to start on the barrier; a deliberate rollback drains, preserves and settles every `OUTCOME_UNKNOWN`, then runs Metadata DB §7.5's block. |
| 2026-11-20 | v1.78 | #1037 round 2 | **§8.4:** the V65 older-image boundary — an image older than V65 refuses to start on a migrated database (the repeatable downgrade-barrier migration); a deliberate rollback is Metadata DB §7.4's documented block after a drain; never `flyway repair`. |
| 2026-11-17 | v1.77 | 1023 (#1023, static file cache). Renumbered after #997's v1.76 | **What the edge sets:** the `Cache-Control` row gains the static files' two rules (the owner's ruling of 2026-11-16): font files kept a year (`max-age=31536000, public, immutable`), every other file under `/css/`, `/js/` and `/vendor/` kept and re-checked by a content `ETag` (`no-cache`); the font rule's consequence for an operator (a new file name and ledger line per font upgrade, guarded by `FontPathLedgerTest` with the repository's history). The security chain writes no `Cache-Control`, `Pragma` or `Expires` of its own on a font file (Chromium treats `Pragma: no-cache` as `no-cache` and would re-check each font on every page); every other answer keeps all three, and an error answer on a font path (404, 416) carries all three as before. §6.7 needed no edit: `/`, `/site/**` and the docs keep their windows. |
| 2026-11-17 | v1.76 | #997 final review F1 | **§6.6:** the process memory admission example follows the measured defaults: two staging databases with the lake on or off, after `staging-expansion-factor` became 10. The enabled non-heap terms total 4 GiB (staging 2, readers 1, reserve 1); this corrects the earlier seven-database example, not a measured capacity profile. |
| 2026-11-15 | v1.75 | 819 (#819) — renumbered at final sync after #988's v1.74 | **§6.6:** the process memory admission — the boot-time sum of the counted engine budgets, the heap and a process reserve against the container limit less a headroom; its breakdown line; the chart's `memoryAdmission` values (chart 0.5.0); what it does not count; the limit is the cgroup's effective one, the smallest over the process's cgroup and its ancestors (round 3). |
| 2026-11-15 | v1.74 | 988 (#988, js-rendered F4) | **§6.2A:** the vendored chart library leaves the product with its directory, its manifest block, its licence in the generated notices, its rebuild recipe and its rebuild-and-compare script; the section keeps its number and heading and names the vendored set that remains. No chart library is vendored: the charts are drawn by the product's own engine. |
| 2026-11-15 | v1.73 | 986 (#986, js-rendered F2) | **§6.2A:** `VendoredPlotlyAuditTest` no longer pins the manifest's trace lists: the server's Plotly trace constants left with the chart library layer, so the lists are the manifest's record of each bundle's build, guarded by nothing on the server. Hashes, sizes and the gzip method stay guarded. |
| 2026-11-13 | v1.72 | #936 DuckDB patch bump to duckdb_jdbc 1.5.6.0 (core 1.5.6) | **§3.1:** the image's core and extension bundle move to v1.5.6 (httpfs, aws, iceberg and avro at the commits the build stage reads). The runbook records what the bump taught: step 1 names the check that refuses a raised catalog version left without regenerated locks (the first task that resolves the configuration; the `dependencies` report exits 0); step 2's cold command runs after steps 3–5, because `generateThirdPartyNotices` refuses a catalog core that is not the Dockerfile `ARG`, and the metadata writer keeps the old driver's component, which is removed by hand; step 6's rehearsal derives the next patch from the catalog, and the notices fixtures, the docs golden and the extension-loaded function catalog move with the bump; step 7 runs a copy of the posture harness and compares its case lines. |
| 2026-11-12 | v1.71 | #753/#754 image account ids and distribution — renumbered at final sync after dependency-graph | **§3.1:** the image's `datapipelines` account has fixed ids, UID/GID 999 (the id the unpinned system account already received), and the reference chart's application pod `securityContext` pins `runAsUser`/`runAsGroup`/`fsGroup` to the same 999 instead of 1000, an id the image never had; `ImageUserPinSpecDriftTest` holds the Dockerfile, the chart and this bullet equal. Chart 0.4.0 → 0.4.1. The section no longer claims a registry publish: nothing in this repository pushes the image; build it from a checkout and point Compose or the chart at it. |
| 2026-11-11 | v1.70 | #895 upgrade conversion, one rollback boundary | **§8.2:** the APIs and the schedules convert in ONE transaction, APIs first — a refused or failed conversion leaves every API, schedule and queued run as it was, and a restart after the fix converts everything; the migrations Flyway applied stay applied; a concurrent writer rolls the conversion back and it is retried from fresh rows up to three times (`event=upgrade.conversion.retry`); success lines are logged only after the commit. Replaces the schedules-only "ONE transaction" sentence of v1.68. |
| 2026-11-11 | v1.69 | #889 demo API retirement through the lifecycle | **Appendix B, the demo API:** where authoring is enabled, blanking the key (or a manifest that drops a path) retires a released demo API through the API version verbs — draft purged, every released version discarded, the row kept; the revoked demo key gets `401`, another valid bound key `503 endpoint.pipeline_not_released` — instead of deleting it; a key set again releases a new version of the same API. Where authoring is disabled the managed key is revoked but the API is not retired and keeps serving to other valid bound keys — a known limitation tracked by #897, with the operator's workaround. |
| 2026-11-11 | v1.68 | #786 schedules pin exact versions (U2) | **§8.2:** schedules join the upgrade's in-place conversion — each live schema-1 schedule (and its queued runs) is pinned to the version CURRENT names, only the version selector changing; a schedule whose pipeline has no current version refuses the start with `kind=schedule` lines; both kinds are checked before anything is written. |
| 2026-11-10 | v1.67 | #786 API versions, exact pins (U1) | **§8.2:** the upgrade to API versions — stop the one server, apply, read the conversion report, or the refusal list with its fix (release the pipeline or delete the API on the previous version, then upgrade). No floor, no `Recreate`. Schedules join the same step in #786's second unit. |
| 2026-11-09 | v1.66 | #863 merge follow-up | **§6.4/§8.3:** clarify Eviction API versus Deployment-rollout protection, soft versus hard skew, and single-domain scheduling without `minDomains`; document signed 32-bit availability limits. Correct the default-environment description and render verdict count (141), including upper-bound and disabled-field checks. |
| 2026-11-08 | v1.65 | #863 egress proxy availability | **§6.4:** the proxy's optional availability blocks, both OFF by default (the one-replica default render unchanged): `lake.egressProxy.replicaCount` is render-validated (whole, > 0, unquoted); `podDisruptionBudget` renders a `policy/v1` PDB selecting only the proxy pods (the Deployment's own selector, never a value), with `minAvailable` ≥ 1 and strictly below `replicaCount` — `minAvailable = replicaCount` deadlocks every voluntary eviction and is refused, enabled on the one-replica default included; `topologySpreadConstraints` renders one best-effort constraint whose `labelSelector` is always the proxy's own (`maxSkew` whole > 0; `whenUnsatisfiable` `ScheduleAnyway`/`DoNotSchedule`; non-empty `topologyKey`); disabled blocks are inert. Chart 0.3.0 → 0.4.0. **§8.3:** the availability upgrade note — a replaced proxy pod fails in-flight managed reads, retried by httpfs on a fresh connection within the bounded budget; leases protect snapshots independently; keep the budget off on one node. CI paragraph: the verdict count is re-measured (133) and the egress/availability cases named. `helm-check.sh` gains `(j)`/`(j2)` renders and ten `(j-r)` refusals. |
| 2026-11-07 | v1.64 | #845 managed reads egress proxy | **§4.3:** the managed lake datasource's object-store requests leave through the egress proxy; what it sees, holds and refuses at boot; a temporary accommodation until duckdb-httpfs#519. **§6.3:** the compose `egress-proxy` service and why the app waits for it to start, not be healthy. **§6.4:** the chart's proxy `Deployment`/`Service`/`ConfigMap` (`lake.egressProxy.*`, ON by default; chart 0.2.1 → 0.3.0), the app env entries and `extraEnv` refusals, and the proxy's own `NetworkPolicy` (ingress from the app pods on 3128 only; egress restricted when the store is declared, plus DNS). **§8.3:** the upgrade note (the managed row is rewritten on the first boot; boot refused until the proxy answers; older instances read directly). **§9:** a checklist line for the proxy's fence. `helm-check.sh` gains the parsed egress contract (`(a-off)`, `(i)`–`(i6)`). |
| 2026-11-04 | v1.63 | #781 merge follow-up | **§3.1:** state the version guard's detected-literal scope, ownership exclusions and uncaptured-bare-version limit; require reviewing the tracked-file inventory during a bump. |
| 2026-11-04 | v1.62 | #781 | **§3.1:** the three-input DuckDB re-pin paragraph becomes the bump runbook: the version catalog's `duckdb-jdbc` is the one hand-edited DuckDB version, then cold locks and verification metadata, the core ARG and checksums, closures, the hand-declared `CORE` review, `DuckDbVersionSpecDriftTest`'s red and re-probe lists, and the E9 read-posture harness rerun. The notices build now refuses an ARG, reviewed core tag or core closure row that disagrees with the catalog. No version changes. |
| 2026-11-01 | v1.61 | #685 merge follow-up | **§3.1 / §6.5:** the image disables glibc's native thread-stack cache before its JVMs start; overrides retain that entry, and bare JVM launches set it before Java starts. The Dockerfile drift guard pins the declaration and launch order. |
| 2026-10-28 | v1.60 | #747 | **§3.1:** the DuckDB re-pin recipe refreshes each extension's linked closure, `deploy/duckdb-extension-ports/<name>.tsv` (the vcpkg port closure, direct and transitive, plus the DuckDB core `third_party` code and port-vendored code both binaries' symbols witness), before reviewing every new component's licence; the generator refuses a closure bound to another commit, a closure entry without a reviewed licence and a reviewed component missing from the closure. |
| 2026-10-27 | v1.59 | #743 — renumbered at merge after #692’s v1.58 | **§3.1:** the four image bullets state what the Dockerfile builds — base image `eclipse-temurin:21-jre` (Ubuntu glibc; argon2-jvm loads its native library through JNA), a single-stage build (the boot jar is built on the host and copied in; the image adds the DuckDB extension bundle, the GraalJS isolate + resource cache and the third-party notices file), the `useradd --system` account with no fixed UID, and the exec-form entrypoint naming the GraalJS resource cache and `/app/datapipelines.jar`; the timezone paragraph no longer claims the entrypoint bakes the UTC flag in — every deployment passes `-Duser.timezone=UTC` itself. `DeploymentImageBulletsSpecDriftTest` pins the bullets to the Dockerfile (one `FROM` tag, the `ENTRYPOINT` array verbatim, the `USER`/`useradd --system` account) and refuses the retired claims — the base tag, the builder-stage build, the builder-image pin, the JVM-flags variable, the fixed UID, the wrong jar path and the baked-in-UTC claim — described here rather than quoted, so the retired-words grep over this file stays empty. The Dockerfile's healthcheck comment now names the Ubuntu base, not alpine. |
| 2026-10-26 | v1.58 | #692 | §3.1: checksum-pin all eight decompressed DuckDB extension binaries, include commit-bound extension and direct vcpkg component notices, and document the three-input re-pin procedure. |
| 2026-10-26 | v1.57 | #693 — renumbered at merge after #570’s v1.56 vendored browser-asset notices | **§6.2A:** the offline `:modules:web:generateVendoredAssetNotices` task renders the vendor manifest and upstream licence files to `/vendor/THIRD-PARTY-NOTICES.txt`, packaged in the web jar and website export. Missing coverage, unknown or mismatched licences and stale allowances fail the build. |
| 2026-10-26 | v1.56 | #570 unused MapLibre CSS | **§6.2A:** patch 0004 drops the unreachable maplibre-gl stylesheet require from the non-map custom bundles; both bundles rebuilt and hashes and sizes re-pinned, with the rule to drop the patch when a `map` trace joins a trace list. |
| 2026-10-25 | v1.55 | #702 | **Appendix B step 2:** replaced the top-bar chip, login mint and `GET /api/v1/auth/api-keys/mine` flow retired by keys v2 (#233, Auth v3.5) with the Keys page / `POST /api/v1/auth/api-keys`, the role chosen under the subset rule and the one-time reveal. The v1.28 row remains as history. Prose only. |
| 2026-10-25 | v1.54 | #712 — renumbered at merge after #442’s v1.52/v1.53 | **§6.4:** the management port's chart exposure (configuration.md §3.14) — a `management` values block, everything OFF by default (byte-identical default render): `management.expose` adds the management `containerPort` (from `management.port`), pins both `MANAGEMENT_SERVER_*` env entries (address `0.0.0.0` — the opt-open switch) and a headless `Service` (`clusterIP: None`); `management.networkPolicy.enabled` adds the chart's one ingress `NetworkPolicy` for the app pods, which carries two rules: the scraper peers on the management port, and the app-port rule from `appIngress.from` (`NetworkPolicyPeer`s, verbatim) or every source under the explicit `appIngress.allowAll: true`. Every selector is a full `LabelSelector`. The render refuses both scraper selectors empty, no app-port declaration, `allowAll` with a `from`, a bare label map, an unknown or empty peer and a quoted `allowAll`; the isolation and union semantics, and how the policy combines with operator-owned ones, are stated. `management.serviceMonitor.enabled` adds a `ServiceMonitor`. Any `extraEnv.MANAGEMENT_SERVER_*` double mapping is refused (Kubernetes honours the last duplicate env name silently). Chart 0.2.0 → 0.2.1. `helm-check.sh` grows to lint plus eighty-nine verdicts (`(h)`–`(h5h)`), with a pinned `kubeconform` validating every successful render against the Kubernetes 1.35.0 schema and a parsed NetworkPolicy contract. **§9:** the management-port sentence names the app-port rule. `HelmManagementValuesSpecDriftTest` pins the values, the expose guards, the refusals, the three templates' flag lines, the shared app port, the `matchLabels` example and the configuration.md §3.14 row. |
| 2026-10-25 | v1.53 | 442c (#442) | §8.3: keep scheduler mail off until every instance understands V51 notification trail kinds. §8.4: disable, drain and account for old readers refusing historical notification kinds before downgrade. |
| 2026-10-24 | v1.52 | 442b (#442) | §5.1: the one optional key with a startup requirement of its own — `datapipelines.scheduler.notifications.enabled=true` needs the mail transport and `auth.base-url` or startup refuses; under `development` nothing sends until the recipient-domain allowlist names a domain. |
| 2026-10-24 | v1.51 | #688 (Helm portion) — renumbered at merge after #677’s v1.50 | **§6.4:** the nine JavaScript runtime keys (configuration.md §3.28) are named chart values under `script.js`, all empty by default — an empty value renders no env entry, inheriting the image's own isolate directory and the app's derived isolate memory. `script.js.isolateDir` is refused at render time outside the image's launcher-path entries (`/app/lib`, `/opt/graaljs`), and an `extraEnv` double mapping of any of the nine is refused like the DuckDB keys. Number validation stays the app's (startup, by name). Chart 0.2.0; `helm-check.sh` grows to lint plus ten template cases (all-nine render, the single-key or-clause proof, the nine double-mapping refusals, the isolateDir refusal and its two admitted entries); `HelmScriptJsValuesSpecDriftTest` pins doc, chart, values and the Dockerfile's launcher-path list together. |
| 2026-10-24 | v1.50 | #677 third-party notices | §10 documents generated Maven/isolate notices in the jar and image, the unresolved/stale licence guards, optional-driver terms and the remaining distribution boundaries. |
| 2026-10-22 | v1.49 | 8b (#8) | Documents the isolate directory/loader agreement, pre-installed resources on read-only roots, shared-isolate failure mode and memory sizing. |
| 2026-10-21 | v1.48 | #8 lane 8a the JavaScript isolate (owner ruling 2026-10-21) | **§3.5** the `lib/` drop-in paragraph quotes the image's value as it now is, `ENV LOADER_PATH=/app/lib,/opt/graaljs`: the drop-in directory, then `/opt/graaljs`, where the image fetches its platform's SHA-256-pinned GraalJS isolate jar. One list in one `ENV` because `PropertiesLauncher` reads a `-Dloader.path` before the variable — an ENTRYPOINT `-Dloader.path=/opt/graaljs` would have silently dropped the drop-in (measured in lane 8a). The mount point, its mode and the never-from-the-environment rule are unchanged. `ImageLoaderPathSpecDriftTest` pins the new value. Renumbered at merge after #666's v1.47. The engine's operator-facing configuration and the rest of the image's JavaScript story are lane 8b's. |
| JavaScript isolate | `js-isolate.jar` is in `datapipelines.script.js.isolate-dir`, which is one loader-path entry; the native resource cache is pre-installed and read-only; startup logs one isolate-loaded line |
| 2026-10-21 | v1.47 | #666 Helm driver drop-in | **§6.4:** opt-in `libVolume.enabled` and one operator-supplied `libVolume.source` mount trusted drivers read-only at `/app/lib`; PVC sources must also be read-only. `extraEnv.LOADER_PATH` is refused with the image-owned-path message, in every spelling the launcher reads (`loader_path`, `loader.path`: Spring Boot's `SystemPropertyUtils` tries the key as given, dots to underscores, then upper-cased). `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` and `_JAVA_OPTIONS` in `extraEnv` are refused too, as the compose audit's class 8 refuses them (#679). Chart 0.1.2; helm-check covers the default, refusal, ConfigMap mount and PVC/source boundaries; the deploy-file drift guard admits exactly the template refusal and requires it once. |
| 2026-10-21 | v1.46 | #657 the image's driver drop-in | **§3.5** the `lib/` drop-in paragraph now matches the image: the Dockerfile creates `/app/lib` empty, `root:root` mode `0555`, before `USER`, and sets `ENV LOADER_PATH=/app/lib` — until now it did neither, so a mounted driver was never on the classpath. The value is absolute because `PropertiesLauncher` resolves a relative `loader.path` against `loader.home` (default `${user.dir}`) and the image has no `WORKDIR`: `LOADER_PATH=lib` adds `/lib`. The operator mounts the DRIVER jar read-only at `/app/lib/`; neither compose nor the chart sets `LOADER_PATH` (§9). **§6.4** states that the chart does not support the drop-in today (no volume knob; `extraEnv` does not refuse `LOADER_PATH`). `ImageLoaderPathSpecDriftTest` pins the Dockerfile, this paragraph and Module Structure §5.4.1 to one value and refuses a deploy file that names `LOADER_PATH`. |
| 2026-10-19 | v1.45 | #571 path-independent Plotly rebuilds | **§6.2A:** patch 0003 salts root-relative inline-CSS paths with the historical build directory, preserving every committed byte from any clone directory. The recipe uses a temporary directory; `scripts/verify-plotly-bundles.sh` rebuilds and compares both bundles for the lander on Plotly vendor or manifest-entry diffs, with distinct match, mismatch and rebuild-failure exits. |
| 2026-10-16 | v1.44 | #538 audit manifest sizes | **§6.2A:** the vendored Plotly audit now compares all three raw byte lengths and both gzip counts with the manifest, and pins zlib deflate level 9 with gzip framing and mtime 0 in each bundle's size string. Size-only and method-only drift fail the build. |
| 2026-10-15 | v1.43 | #531 the default heatmap keeps crisp cells under the CSP | **§6.2A:** a second numbered Plotly source patch sets the heatmap’s `image-rendering` fallbacks through the CSSOM instead of a style attribute; both custom bundles are rebuilt at the fixed path and their hashes and sizes move together in the manifest. The unminified comparison contains only the heatmap import and write changes; minified identifier allocation also changes. |
| 2026-10-14 | v1.42 | #525 the Plotly recipe carries a vendor patch and a fixed build directory | **§6.2:** the Plotly rebuild gains `git apply` of `static/vendor/plotly/patches/*.patch` (the colorbar fill reset removes its `style` attribute instead of writing an empty one — two source lines, +4 bytes per bundle) and `npm ci`; the clone directory is fixed at `/tmp/dp-plotly-4.1.1/plotly.js` because the minified output depends on the clone's absolute path (#530; the 2026-09-30 build did not record its directory and is not reproducible, so both bundles were rebuilt, not patched in place). Sizes and hashes are in the vendor manifest; `VendoredPlotlyAuditTest` pins the bytes. #525 merge follow-up (2026-10-15): §6.2 names the marker each host pre-places as the empty `template` (#456) that the runtime's fallback also creates (#526), not a `style` element; the manifest's plotly `note` says the same. |
| 2026-10-03 | v1.41 | 411 (#411) CI renders the reference chart | §6.4: the chart is rendered by CI — the `gate` job runs `scripts/helm-check.sh`, a pinned `helm` (v4.3.0; the release's checksum file SHA-256-pinned in-repo, bumped with the version in one commit) running `helm lint --strict` plus four `helm template` cases: defaults render no `env:` block, both `duckdb.*` values render exactly their two quoted entries, each `extraEnv` double mapping is refused with the template's own message, and a missing `existingSecret` is refused. Exit contract: 0 all cases green, 1 a chart check failed, 2 tooling. Also corrects this section's HPA bullet — the chart scales on CPU only (`hpa.yaml` carries one `cpu` metric; there is no memory metric). No chart change. |
| 2026-10-02 | v1.40 | 140 (#140) the Helm chart maps the DuckDB operator keys | §6.4: the reference chart gains a `duckdb` values block — `duckdb.extensionDirectory` and `duckdb.memoryLimit` (configuration.md §3.25's two env vars) — each rendered as an env entry ONLY when non-empty: an empty default inherits the image's bundled extension directory, and a rendered `""` would override the image's `ENV` and break zero-egress LAKE under the read-only root filesystem. `extraEnv` stays the escape hatch for every other non-secret key; an `extraEnv` double mapping of either DuckDB key is refused at render time. Chart version 0.1.0 → 0.1.1. `HelmDuckDbValuesSpecDriftTest` pins doc = chart values = env entries. |
| 2026-09-30 | v1.39 | L3a (#10) the dashboards client runtime — renumbered at merge after 337's v1.38 | **New §6.2A Vendored browser assets** — where the vendor manifest and its audit tests live, and the Plotly 4.1.1 provenance: the two custom bundles' exact rebuild recipe (clone the pinned tag, `npm run custom-bundle` per trace list, commit the outputs), the sizes and the npm tarball sha1, and the plotly.css design-around that keeps `style-src` at `'self'` plus Cytoscape's one hash. No code, route or policy change. |
| 2026-09-30 | v1.38 | 337 (#337) structured local logging | **§5.2 gains "Log output format — turning JSON on"**: what each deploy path resolves today (`app.sh`/VPS `console` from `defaults.env`, raw compose and bare jar `json`), the operator recipe for turning JSON on (set the env in `secrets.env`, redeploy), the startup refusal on an unknown value, and the statement that redaction runs under both values. No deploy file changed — the declared env var just works now. |
| 2026-09-29 | v1.37 | the 316 merge's review (#316, #266) | §6's Deployment bullet and §8.3.2: the grace is **60 s** (chart and compose) — the sum had left out 266's persistence drain (`shutdown-drain-ms`, 10 s), so at the configured maxima the runtime could kill mid-drain; §8.3.1 step 4 names the persistence drain and the scheduled jobs' scheduler stop (#316), which sits after every drain and outside the sum. `ShutdownGraceArithmeticTest` carries the new term (red at 50 s: compose needed 55, Helm 60). |
| 2026-09-28 | v1.36 | 301 (#305) | §6.2's CSP row prints the style-src hash LITERALLY again — 195's rewrite had left a `'<hash>'` placeholder where the value stood: `'sha256-pgvDUBa4IjFA2yuSJ2cqcyxmNYJMborsd0ORcRv9vw8='`, the SHA-256 of the one `<style>` element Cytoscape injects on the editor page. The value is derived, not typed: `SecurityHeadersTest` computes it from `SecurityHeaders.CYTOSCAPE_STYLESHEET` (the vendored sheet verbatim), and `ApplicationSmokeTest` asserts the header the way an operator reads it, literal included — a Cytoscape bump that changes the sheet goes red rather than documented wrong. No code, route or policy change. |
| 2026-09-28 | v1.35 | 195 (#195) the editor's eval exemption retired — renumbered at merge after 298's v1.33/v1.34 | §6.2's CSP row rewritten: the route-scoped `'unsafe-eval'` exception 188 carried on `GET /pipelines/{id}/editor` is GONE — the editor runs Alpine's CSP build (`@alpinejs/csp` 3.14.1, same vendored path, the vendor manifest records the npm tarball's sha256) and its expressions are pure property paths. One policy covers every policed route; `style-src` carries Cytoscape's one sheet hash on every route (a hash admits exactly that sheet, so no route's posture is weakened). `SecurityHeaders.kt` lost `CSP_POLICY_EDITOR`/`isEditorRoute`; `SecurityHeadersTest` pins the directive's absence on the editor route (falsified by re-adding it), and the browser suite's zero-violation collector is the live proof. No route, permission or role changed. |
| 2026-09-28 | v1.34 | 298 (#291 item 3) the promotion batch and the body cap | §6.3A's settings table gains the receiver's `datapipelines.web.max-request-bytes`: a promotion is one push body, refused atomically with `413 request.body_too_large` past the RECEIVER's cap. Measured over the shipped example content (all three demo families, 40 documents): 73 KiB, 3.6% of the 2 MiB default — a split is not warranted; a batch of several near-256K-character templates is the case that needs the knob raised on the receiver. |
| 2026-09-28 | v1.33 | 298 (#298) the #194 scan survives a malformed scale | §8.3 step 4's first scan guards its `::int` cast (`CASE WHEN scale ~ '^-?[0-9]{1,9}$'`): a stored `scale` that is not an integer (`"2.0"`, `"x"`, or past `int`) is LISTED — a malformed declaration is what the operator runs the scan to find — where the bare cast stopped the whole read-only scan with an error. `PreDeployScanQueriesTest` runs the block verbatim over a fixture that now carries both. |
| 2026-09-28 | v1.32 | 286 (#277) the stop grace's arithmetic | §6's Deployment bullet and §8.3.2: the chart's `terminationGracePeriodSeconds` and compose's `stop_grace_period` are **50 s**, written as the sum of the shutdown sequence at its configured maximum — preStop 5 + the scheduler's admission gate ≤ 15 + the drain flush 20 + Tomcat 10. At 40 s (#251) the three scheduler phases alone reached 40 under Helm and left Tomcat nothing; §8.3.2's snippet and bullet still said 30. `ShutdownGraceArithmeticTest` pins both files and every value this document states. |
| 2026-09-28 | v1.31 | 286 (#268, #194) pre-deploy scans | §8.3 gains step 4, the pre-deploy check for builds after 2026-09-26: 194a's over-scale-default scan (it lived in that lane's handback as an untested sketch — now made robust to a body with no `parameters` object) and #268's scan for stored parameters declaring `constraints` or a `cardinality`, each tagged and run verbatim by `PreDeployScanQueriesTest` against the shipped schema; the later steps renumber. The Status line read v1.28 behind the v1.30 row; it now reads v1.31. |
| 2026-09-24 | v1.30 | 224 (#224) demo API | New Appendix B subsection "The demo API": seeding a demo family publishes every seeded pipeline under `/demo/…` and binds them to one public `api_caller` key minted from `DATAPIPELINES_DEMO_API_KEY` (blank = off, changed = rotation); the per-key request budget and the lake family's budget gate are the same act (rest-api.md §19.8). |

| 2026-09-22 | v1.28 | key wording | Appendix B step 2 says what the product does since R3: the MCP key is created at sign-in and copied from the top bar; nothing is "minted" by hand and there is no create endpoint. `app.sh`'s demo message says the same. |
| 2026-09-22 | v1.27 | #207 relative redirects | §8 edge contract: every app `Location` is RELATIVE (`server.tomcat.use-relative-redirects=true`), so the public scheme never leaks into a redirect and the edge needs no `X-Forwarded-Proto` handling for them. Behind a TLS-terminating edge the absolute `http://` Locations Tomcat built by default were refused by the browser (CSP `form-action` on plain forms, mixed content on htmx requests) after the server had already acted — logout, workspace switch and member removal on datapipelines.co, 2026-09-22. |
| 2026-09-21 | v1.26 | 199 (#196) the Redis password leaves argv | §4.2.1 gains "Where the password lives": the reference redis services (`deploy/compose.yml`, `deploy/compose.laptop-infra.yml`, Appendix A) start `redis-server -` — configuration from stdin, `requirepass` fed by a heredoc from `REDISCLI_AUTH`, `exec` so the server stays PID 1, `user: redis` because the wrapper is `sh` — so no argv, and no file, carries the value; `--maxmemory`/`noeviction` stay on argv. §9's argv line closes the "tracked separately" remainder and names the two commands that check it. Operators: the next start recreates the Redis container (§7 says what a restart loses). Numbered on base db12e043; the merger renumbers if another lane took v1.26. |
| 2026-09-21 | v1.25 | 188 (#188) the app states its headers | §6.2 gains "What the edge sets, and what it must not touch": the header table the app sends on every response (an enforced CSP with no `'unsafe-inline'`, `X-Frame-Options: SAMEORIGIN`, `Referrer-Policy`, `Permissions-Policy`; the editor route's `'unsafe-eval'` exception, #195), why the app sends no HSTS, and the four things the product expects of an edge (HSTS one year without preload, headers passed through unweakened, TLS + redirect, the forwarded address). §9: two checklist lines for the same. |
| 2026-09-21 | v1.24 | 188 (#189) Redis credentials | §9: the hardened posture refuses a passwordless non-loopback Redis; the reference compose files pass the healthcheck password as `REDISCLI_AUTH` (environment), never `redis-cli -a` (argv); the server's `--requirepass` argv named as the remaining exposure. |
| 2026-09-19 | v1.23 | 173 (#173) the agent surface before indexing | §6.7: `/llms.txt`, `/llms-full.txt` and `/docs/{slug}.md` listed beside the crawler surfaces; the Search Console note says llms.txt needs no submission; the sitemap bullet corrected — `lastmod` has been absent since 145, not read from `build-info.properties`. |
| 2026-09-17 | v1.22 | Writable temporary storage (#133) | §6.4: disk-backed `/tmp` emptyDir with optional size limit while preserving the read-only root filesystem; LAKE disk sizing and cleanup requirements. |
| 2026-09-14 | v1.21 | 137 mail notices | §5.1: the first-admin story no longer says "no SMTP" — with `DATAPIPELINES_MAIL_HOST` + `_FROM` set the one-time credential is emailed to the user and sys-ops (`DATAPIPELINES_MAIL_OPS_TO`) is told about every new user ([Auth §5A.8](auth.md#5a8-mail-the-welcome-mail-and-the-new-user-notice)); the variables are catalogued in [Configuration §3.27](configuration.md#327-mail) and named in `deploy/secrets.env.example`, per this doc's no-restated-keys rule. |
| 2026-09-10 | v1.20 | 109 §E mobility v7 | **The nyc family pins `SAMPLE_VERSION=v7`** — a new immutable version directory carrying ONE change over v6: the `trips` table gains the composite index `(pu_location_id, pickup_date)` (`idx_trips_pu_location_pickup_date`, DDL beside the two singles), measured ~90× on the year-2024 airport shape (8.1 s sized seq scan → 0.09 s index-only). The other three artifacts are byte-identical v6 copies and every table content-checksum is unchanged — the v2 precedent's restore-and-redump shape. The v7 set (pg-trips.dump 117,733,060 bytes, sha256 `02627d0846…`, plus manifest) is handed to the owner in `handbacks/109-artifacts/mobility-v7/` for publishing; a fresh `--demo nyc` start needs v7 published to load. |
| 2026-09-09 | v1.19 | 109 §E demo Postgres sizing | **New "Demo Postgres sizing" subsection (Appendix B)**: the nyc family's `trips` table (~804 MB) meets sized-for-the-data flags — `shared_buffers=512MB`, `effective_cache_size=1536MB`, `work_mem=32MB`, `random_page_cost=1.1` (SSD) — with the container memory reservation raised to 1 GB and the "demo sizing, not production advice — the operator's own datasource is their own DBA's" boundary stated. The compose change itself is `cfb65c9c`; this section is the rationale the compose comment points at. |
| 2026-09-08 | v1.18 | 093 announcement-day truth pass | **Appendix B's demo-families preamble corrected against the merged 089 product.** It said dp-lake was *published but not yet consumable* with "no compose profile, no loader and no `--demo` flag" while `app.sh` already accepts `--demo lake` and adds `--profile demo-lake` (app.sh lines 144/209, `SAMPLE_LAKE_ON`) — the paragraph was written at 088 and 089 shipped the consuming side. The families table gains a **lake** row; "Two independent families" becomes three; the nyc row's "2 example pipelines" becomes **6** (`scripts/sample-data/content/examples.json` holds six); the one-command and raw-compose recipes gain the third family; the `-Pmysql` sentence now says which families need it. The "family with no loader" section below is unchanged — it was already correct — and the distinction it draws (a profile and a flag, but nothing to load) is now stated in the preamble too, which is where the contradiction was read. |
| 2026-09-07 | v1.16 | 089 dp-lake §D extension bundling | **§3.1 gains the bundled DuckDB extensions bullet**: the image now downloads `httpfs`/`aws`/`iceberg`/`avro` for DuckDB core v1.5.5 at build (+108 MB uncompressed, ~39 MB downloaded), gunzips them into `/opt/duckdb/extensions/v1.5.5/<linux_amd64|linux_arm64>/` (the build's `TARGETARCH`), and exports `DATAPIPELINES_DUCKDB_EXTENSION_DIRECTORY=/opt/duckdb/extensions` — a LAKE datasource then LOADs from disk and never INSTALLs, so a hardened dp-lake deployment needs no egress to `extensions.duckdb.org` (the 089 §7.3 spike's CAN verdict, verified on this exact base image with `--network none`). `deploy/compose.yml` defaults the variable to the same path (declared in `compose-env-audit.sh`'s new `IMAGE_DEFAULT_VARS`, the first compose default that mirrors the image rather than application.yml). The operator key itself is [Configuration §3.25](configuration.md). |
| 2026-09-07 | v1.15 | 088 dp-lake data | **Appendix B gains a third sample-data family, `dp-lake`** — NYC TLC High Volume FHV (Uber/Lyft/Via/Juno) trips published at `s3://datapipelines-co/sample-data/lake/<version>/` as Parquet partitioned by `pickup_date`, a 1-in-16 sample, a zone/day pre-aggregate and an Apache Iceberg copy of the sample. New section "**dp-lake — the family with no loader**": it is **read in place**, so there is no compose profile, no loader service and no `--demo` flag — the datasource that reads it (dialect `lake`, `sample-lake`) is round 089, and the showcase pipeline ships in its own `scripts/sample-data/content/examples-lake.json` that no deployment loads yet. The drift-guards section gains `scripts/sample-data-lake/check-published.sh --family lake <version>` and says why it is a separate script (no `examples.json`; it checks object hashes, the licence gate and the Iceberg metadata's recorded locations). Egress is stated as the operating cost: bounded by a query's date predicate, unbounded for an unfiltered scan of the ~7 GB table. No application code, no deployment change. |
| 2026-09-07 | v1.15 | dp-lake v1 published (088) | `s3://datapipelines-co/sample-data/lake/v1/` — 855 objects, 7.57 GB: `hvfhv_trips` (471,851,707 NYC rideshare trips, day-partitioned Parquet), `hvfhv_trips_sample` (1-in-16), `hvfhv_zone_day`, `hvfhs_companies`, `hvfhv_trips_iceberg` (the sample as an Iceberg table). Read in place by the dp-lake datasource (round 089) — no loader, no download at demo start; licence verified 2026-09-07 (NYC Open Data, FHV disclaimer quoted in the manifest). `check-published.sh v1` in the lake family is the proof. |
| 2026-09-07 | v1.14 | mobility v6 (082) | The demo briefing gains a CALCULATOR node (`fiscal_quarter` → `run_fiscal_quarter`, bound as the first caller column) so the feature is visible out of the box; data files unchanged; baselines re-keyed. Pin → `SAMPLE_VERSION=v6` in `deploy/env/defaults.env`; `check-published.sh v6` byte-identical. |
| 2026-09-06 | v1.13 | mobility v5 + trade v4 (077 mandatory folders) | Both artifact sets republish with every template id under a folder (`nyc/mobility/…`, `nyc/reference/…`, `nyc/weather/…`, `trade/…`) — 13 of 25 demo templates were flat and are refused by 077's rule at seed time. Data files unchanged in content. Pins → `SAMPLE_VERSION=v5`, `SAMPLE_TRADE_VERSION=v4`; `check-published.sh v5` / `--family trade v4` byte-identical on publish. |
| 2026-09-06 | v1.13 | 081 one env file | The `deploy/` layout is **two env files**: tracked `deploy/env/defaults.env` (every non-secret variable with the value this deployment ships) then git-ignored `deploy/secrets.env`, in that order under every loader, with `deploy/secrets.env.example` as the template that names every variable. The five files 075 put under `deploy/env/` (`laptop.env`, `demo.env`, `example.env`, `posture/development.env`, `posture/hardened.env`) are deleted; §6.2, §6.3A and Appendix B's raw-compose recipe use the two-file list. `deploy/compose.laptop-infra.yml` starts its Postgres and Redis from `SPRING_DATASOURCE_PASSWORD` / `DATAPIPELINES_REDIS_PASSWORD`, removing the laptop's load-order inversion. `./app.sh --scaffold` writes `deploy/secrets.env` from the template and stops, so the admin address can be set before the one-time seed; `--start` waits until the app is actually healthy (up to `HEALTH_WAIT_SECONDS`, default 360) instead of reporting the HEALTHCHECK deadline as a failure, and `--status` prints the seeded login too. |
| 2026-09-05 | v1.12 | 075 environments and posture | **[Environments](environments.md) joins the spec set** — the operator page for `DATAPIPELINES_ENV` (the org's label) and `DATAPIPELINES_POSTURE` (`development` \| `hardened`), with the normative posture table, the environment-variable contract, and loader recipes for Compose, a bare JAR, systemd, Kubernetes, ECS and Nomad. The `deploy/` layout is renamed with no shims: `docker-compose.yml` → **`compose.yml`**, `docker-compose.local.yml` → **`compose.local-build.yml`**, `docker-compose.dev.yml` → **`compose.laptop-infra.yml`**; `deploy/application.yml` is **folded away** (every line was already in the image's own `application.yml` behind the same placeholders) and orgs wanting a yml use `SPRING_CONFIG_ADDITIONAL_LOCATION`; `deploy/.env`/`.env.demo`/`.env.example` and the root `.env.example` are replaced by tracked `deploy/env/**` (posture, demo, laptop, and `example.env` — every variable with its shipped default) plus git-ignored `deploy/secrets.env`. Secrets carry **the app's own variable names** (`DATAPIPELINES_JWT_SECRET`, `SPRING_DATASOURCE_PASSWORD`, …) instead of compose-only renames, so one file feeds every loader. §6.3A's promotion example is now env+posture. Demo is a **flag**: `DATAPIPELINES_DEMO=nyc,trade` (`./app.sh --demo nyc,trade`) replaces `--demo-nyc`/`--demo-trade`, with the versions in tracked `deploy/env/demo.env`, and `hardened` refuses it. `scripts/compose-env-audit.sh` now runs on every `./gradlew build` (it had drifted: 074's three `endpoints` keys shipped with no compose pass-through) and also checks `deploy/env/example.env`. Compose volume names derive from `COMPOSE_PROJECT_NAME`, so `-p <lane>` alone scopes a second copy's data. |
| 2026-09-05 | v1.11 | mobility v4 + trade v3 (067 pipeline folders) | Both artifact sets republish with `examples.json` carrying the folder convention (`nyc/…`, `trade/…`); data files unchanged in content (every pinned table checksum re-derived identical; the DuckDB file's bytes differ as DuckDB files are not byte-deterministic). Pins move to `SAMPLE_VERSION=v4`, `SAMPLE_TRADE_VERSION=v3`. Until an operator moves the pin, a fresh demo seeds the old flat names — expected, version pins are operator config. |
| 2026-09-04 | v1.10 | trade/v2 — Binance out, Federal Reserve H.10 in | The trade family republishes as **trade/v2**. The Binance market slice is **removed entirely** (its Vision terms are CC BY-NC-SA with an explicit no-hosting-of-derivative-feeds clause and a separate enterprise licence for commercial use — owner ruling 2026-09-04); the SQLite artifact is now `fx_rates.db`, built from the **Federal Reserve H.10** daily noon buying rates and their G.5 monthly averages for the five reconciled partners' currencies (a US Government work — no copyright), and the datasource is renamed `sample-market` → **`sample-fx`**. A third example pipeline, `imports_in_partner_currency`, restates US import value in the partner's own money across three engines (DuckDB facts → SQLite rates → H2 join). Two licence conditions that were never in the tree now ship with the data: the **verbatim Census notice** ("This product uses the Census Bureau Data API but is not endorsed or certified by the Census Bureau.") in the family README, the `sample-trade-us` datasource description and the manifest's Census provenance entry, and the **UN Comtrade citation** with the under-100,000-record note. `check-published.sh` learns `--family trade`; `SAMPLE_TRADE_VERSION` defaults to `v2` in `app.sh`, `deploy/.env.example` and the compose services. **An existing `deploy/.env.demo` pinning `SAMPLE_TRADE_VERSION=v1` is not rewritten by `app.sh` (version pins are operator config) — edit it, or the loader fetches a version whose market object no longer exists.** |
| 2026-09-04 | v1.10 | mobility v3 (070 showcase pipelines) | **Mobility artifact v3 published** — v2's data files byte-identical, `examples.json` now 17 templates / 6 pipelines (the 070 showcase set, baselined by `check-baselines.sh`); `SAMPLE_VERSION` default → v3. Operators with an existing `.env.demo` set `SAMPLE_VERSION=v3` by hand — `app.sh` never overwrites present keys. |
| 2026-09-04 | v1.9 | two-family demo split | **The demo splits into two independent sample-data families** — `demo-nyc` (mobility) and `demo-trade` (trade/v1), each with its own compose profile, loader services, bootstrap datasources file and examples file; the app's bootstrap keys are now comma-separated lists and the seeder runs all templates before any pipelines. app.sh gains `--demo-nyc`/`--demo-trade` (the old `--demo` dies with a hint); the ON markers (`SAMPLE_NYC_ON`/`SAMPLE_TRADE_ON`) compose the active-family lists. The trade family adds the demo's fourth engine (DUCKDB, `sample-trade-us` — driver ships in core, read-only via the probed `properties.jdbc.access_mode: READ_ONLY`, datasources.md §8A.5). Appendix B rewritten for the two flags; the compose project is renamed `deploy`→`dp` (containers/volumes carry the dp- prefix; the metadata-DB volume was migrated, dp-postgres-data). |
| 2026-09-02 | v1.7 | 051 auth/config sweep | §6.2 gains `datapipelines.auth.trusted-proxies` (R8/T46): behind the LB the login limiter and every audit `source_ip` must resolve the client through the trusted-proxy list — empty default keeps bare deployments on `remoteAddr`, header ignored. §6.7's homepage note updated (T46 closed; no-limiter decision stands on its own grounds). §6.3 documents the compose env contract with its `scripts/compose-env-audit.sh` guard (T32). Appendix B tells the truth about the demo password (T47/T73): on a clean checkout the scaffolded GENERATED password wins over the `demo-admin` seed — `grep DATAPIPELINES_AUTH_LOCAL_BOOTSTRAP_PASSWORD deploy/.env`. app.sh's `up --wait` timeout now reports "still starting" and exits 0 when the app container is running (T75; a cold JVM can outrun the HEALTHCHECK window — 243s in the 2026-09-02 rehearsal) |
| 2026-09-02 | v1.9 | multi-instance round 2 (050) | **§6.2 checklist gains the per-instance-limits row** (R2/M4/M7): `max-concurrent-executions-per-instance` is per instance and N replicas admit N × it — the multiplication stated once, plainly; the Redis row names the datasource pool-invalidation channel. §6.6 heap paragraph rewritten around the per-instance multiplier (the old text read the key as a "cluster-wide ceiling" — false at N > 1, and the exact trap the rename closed); §5.2 deploy-time keys updated to the renamed key. |
| 2026-09-02 | v1.8 | demo artifact v2 + guards (049) | **Appendix B gains "Publish confirmation & release rehearsal — the drift guards"**: `scripts/sample-data/check-published.sh` (published `examples.json` vs repo vs manifest, 049 C2) is now a named pre-upload / rehearsal step, and the repo copy's semantic validation is pinned in `build` (`SampleDataExamplesContentTest`, 049 C1) — the two guards T70 (published-v1 drift → first-login 500 ×2 days) proved missing. A v2 artifact is staged from unchanged pins with the licence gate re-stamped 2026-09-02; this row's commit is the held version bump — it moved the demo pin (`SAMPLE_VERSION=v2`) and every current-version citation, and merges only after the owner's upload is confirmed live (`check-published.sh v2` against the bucket). |
| 2026-09-04 | v1.8 | SEO (073) | §6.7 rewritten for the widened public surface: `/docs` and `/docs/{slug}` are **public** (the viewer renders packaged Markdown and reaches no principal, workspace or datastore; the same content is public on GitHub), the intent-cluster pages join `/`, and `/robots.txt` + a generated `/sitemap.xml` ship. The allowlist bullet records exactly what was added. New operator note: **Search Console and the sitemap** — verify the domain by DNS TXT before the launch announcement, submit the sitemap once (it regenerates per request, so later releases need no resubmission), and why a self-hosted deployment emits `datapipelines.co` canonicals unless `SITE_ORIGIN` is changed. |
| 2026-09-01 | v1.7 | multi-instance readiness (036) | **The stale-execution sweep now ships (ARCH-AUDIT M2), and the §6.2 crash bullet is true again.** Every replica runs the idempotent sweep on a one-minute cadence (the project's first `@Scheduled`); `RUNNING` rows older than `datapipelines.executions.stale-timeout-minutes` are marked `ABORTED` with `pipeline.execution.instance_lost`. §8.3.2's SIGKILL-mid-flush consequence restored to match. Side effect: `DELETE /executions/{id}` on a crashed instance's stale row stops being a silent no-op — once swept, the row is terminal and the cancel is refused `pipeline.execution.not_running` instead of returning 204. |
| 2026-09-01 | v1.6 | multi-instance readiness (036) | **The drain now ships (ARCH-AUDIT M1), and §8.3.1/§8.3.2 describe it.** On SIGTERM: readiness flips to REFUSING_TRAFFIC first, every local execution is cancelled through the ordinary path (`Statement.cancel()` first, `execution_aborted` with `reason: "shutdown"`, row `ABORTED`), the flush is awaited with a 20s bound, and `server.shutdown: graceful` lets in-flight requests end. The drain CANCELS rather than draining-to-completion — the v1.2 text's "drain up to `execution-timeout-seconds`" behavior is deliberately not what shipped; `terminationGracePeriodSeconds: 30` (not 630) and `preStop: sleep 5` are the matching pod settings, and the Helm chart carries both. The §6.2 crash bullet is still honest (the sweep lands next). |
| 2026-09-01 | v1.5 | multi-instance readiness (036) | **Honesty fix (ARCH-AUDIT M11): the doc promised three things the code does not do.** §8.3.1/§8.3.2 rewritten as shutdown behavior *as shipped* — no drain, no `server.shutdown: graceful`, no readiness flip, no sweep; the old drain-to-timeout/`cancelAll(shutdown)` sequence and the `terminationGracePeriodSeconds: 630` + `preStop` guidance described unimplemented code. §6.2 instance-crash bullet no longer claims rows are "swept to `ABORTED`" (the sweep exists but has no caller). §5.2's "shutdown grace" gloss on `execution-timeout-seconds` removed. §6.4's `deploy/helm/` reference made real: a minimal chart (Deployment, Service, optional HPA/PDB) now ships. The drain and sweep claims return with the code that implements them. |
| 2026-08-31 | v1.4 | website + docs in-app (033) | New §6.7: the app serves the marketing site (`/`, public) and the packaged spec set (`/docs`, session-only); the dashboard moved to `/dashboard`; the standalone `website/` static deploy retires to the `websiteExport` cold-fallback procedure; public surface defended by cache headers, NOT the login rate limiter (OPEN-ITEMS T46). Header version corrected (v1.3's entry had not bumped it). |
| 2026-08-05 | v1.0 draft | initial draft | Initial deployment spec sketch — Docker image, infra requirements, configuration, deployment patterns, upgrade/rollback, security checklist |
| 2026-08-05 | v1.1 | horizontal scaling | Added multi-instance horizontal scaling section. Application is stateless for all CRUD/UI/MCP/auth. In-flight executions are instance-local (acceptable for short-running pipelines). No sticky sessions required. Added multi-instance checklist. Added LB idle-timeout + SSE heartbeat note. |
| 2026-08-07 | v1.2 | consistency campaign | Applied [SPEC-REVIEW-2026-08 §2.15](SPEC-REVIEW-2026-08.md#215-deploymentmd): §5 env-var tables replaced by the startup-requirements list + pointer to configuration.md; the inline-vs-claim-check threshold key (superseded by the D9 result keys) and every other key configuration.md does not define were deleted [D8]; §4.2 rewritten as the result store with required `maxmemory-policy noeviction` and a sizing model [D9]; §8.3.1/§8.3.2 graceful-shutdown mechanism (readiness fail → drain to `execution-timeout-seconds` → `cancelAll(shutdown)` → exit) with k8s `preStop` + `terminationGracePeriodSeconds`, accepted loss stated [D7]; §6.2 instance-local story updated to cancel-on-disconnect + cross-instance cancel via Redis flag [D7]; Appendix A compose made bootable (OIDC provider env vars, Redis password wired to `requirepass`, noeviction, mounted provider YAML); new §3.5 JDBC driver matrix (bundled vs `-Poracle`/`-Pmysql` vs `lib/` drop-in); new §6.6 resource sizing (heap, container limit, `-XX:MaxRAMPercentage`); `-Duser.timezone=UTC` made normative in the image and bare-JVM entrypoints ([Type System §8.4](type-system.md#84-timestamp-timezone-normalization)); §6.2 diagram residue and §11 malformed bullet fixed |
| 2026-08-29 | v1.3 | local password auth | §5.1 item 5 becomes "at least one authentication method": OIDC provider OR local accounts (auth.md §5A), with the operator's first-admin story for the no-IdP case (hash-seeded one-time credential, forced first-login change, admin resets — no SMTP, no self-registration). Appendix A compose comment and Appendix B quickstart updated: the demo now logs in with a local account (`demo-admin@demo.local` / `demo-admin`, one-time) and needs no OIDC client. |
| 2026-09-07 | v1.8 | 087 connector seams | §3.5 driver matrix gains **`LAKE`** — bundled, and the same `duckdb_jdbc` jar as `DUCKDB`. It is a distinct dialect rather than a mode because the two need opposite §5.6 postures ([Datasources §4.1](datasources.md#41-dialect-catalog)); nothing about packaging changes, since there is no second driver to ship. |
| 2026-09-08 | v1.17 | 089 dp-lake consuming side shipped | Appendix B's dp-lake section: the "that is round 089 / until it lands, the published objects are inert" paragraph rewritten as shipped — the `lake` demo family registers `sample-lake` from `deploy/sample-data/bootstrap-datasources-lake.yml` (which imports the published manifest's `tables[]` into the dp-catalog registry), and the seeder loads `examples-lake.json` exactly when `sample-lake` is present (the `requires_datasources` gate, environments.md §5). |
