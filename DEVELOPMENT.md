# DEVELOPMENT

Developer setup guide for datapipelines.co. Follow these steps to get the app running locally.

---

## Prerequisites

| Tool | Version | Why |
|---|---|---|
| **JDK** | 21+ (LTS) | Runtime + compile target |
| **Docker** | 24+ | Local Postgres + Redis via Compose |
| **Git** | 2.x | Clone the repo |
| **curl** or **httpie** | any | API testing |

Optional (for frontend work):
- Node.js 20+ — only needed if modifying the design system (`../design-system-starter`)

---

## 1. Clone

```bash
git clone <repo-url> datapipelines
cd datapipelines
```

---

## 2. Start Local Infrastructure

Do §4 first if you have no `deploy/secrets.env` yet — this stack takes its passwords from
it, so that the app and the infrastructure it talks to read ONE value for each:

```bash
docker compose -f deploy/compose.laptop-infra.yml \
  --env-file deploy/env/defaults.env --env-file deploy/secrets.env up -d
```

This starts:
- **Postgres 16** on `localhost:5434`, database `datapipelines`, with three logins ([Deployment §4.1.1](docs/deployment.md#411-the-metadata-databases-logins)):
  - the database's administrator: `POSTGRES_USER` (`datapipelines`) and `POSTGRES_PASSWORD`. Yours, for `psql`; the app never signs in as it
  - the app's: `SPRING_DATASOURCE_USERNAME` (`dp_runtime`) and `SPRING_DATASOURCE_PASSWORD`. It reads and writes rows and owns nothing
  - the migrations': `SPRING_FLYWAY_USER` (`dp_migrator`) and `SPRING_FLYWAY_PASSWORD`. It owns the schema
- **Redis 7** on `localhost:6381` (password: your `DATAPIPELINES_REDIS_PASSWORD`)

Its `postgres-roles` service sets the last two up and exits; it runs on every `up` and changes
nothing the second time. Without the env files every password falls back to the fixed public
dev value `datapipelines`, which is what a pre-2026-09-06 checkout used.

**If you already have a `dp-postgres-dev-data` volume** from before the app had logins of its
own, keep it: your data stays, and one step hands the database over to the new logins.

1. In `deploy/secrets.env`, set `POSTGRES_PASSWORD` to the password the volume was created
   with. Postgres reads that variable on first init only, so it is not a new one: it is what
   `SPRING_DATASOURCE_PASSWORD` has been until now, or `datapipelines` if you never set one.
   Then give `SPRING_DATASOURCE_PASSWORD` and `SPRING_FLYWAY_PASSWORD` a new value each
   (`openssl rand -base64 24`), and delete any `SPRING_DATASOURCE_USERNAME` line.
2. Start the stack, and run the provisioning step where you can read what it says. It is safe
   to repeat:
   ```bash
   docker compose -f deploy/compose.laptop-infra.yml \
     --env-file deploy/env/defaults.env --env-file deploy/secrets.env up -d
   docker compose -f deploy/compose.laptop-infra.yml \
     --env-file deploy/env/defaults.env --env-file deploy/secrets.env run --rm postgres-roles
   ```
3. Start the app (§6). Its migrations do the rest.

Starting over instead is a separate choice, and never needed for this: `docker compose -f
deploy/compose.laptop-infra.yml down -v` **deletes the dev database** and everything in it.

The host ports are deliberately NOT the defaults (5432/6379) — those collide with
other local stacks on most developer machines. They are declared in
`deploy/env/defaults.env` (`SPRING_DATASOURCE_URL`, `DATAPIPELINES_REDIS_PORT`), which §4
loads; keep that file, this compose file and configuration.md §6 in sync if you change them.

Verify:
```bash
docker compose -f deploy/compose.laptop-infra.yml ps
```

---

## 3. OIDC Provider Setup — optional (skip with local login)

**You no longer need this section to run the app.** Local password login ([auth.md §5A](docs/auth.md#5a-local-password-accounts-optional)) is the zero-setup path: the `deploy/secrets.env` template (§4) enables it with a one-time dev credential, and you sign in as the bootstrap admin, setting a new password on first login. Come back here when you want to try the OIDC path itself.

The app uses **generic OIDC** — any OIDC-compliant provider works (Google, Microsoft, Okta, Auth0, Keycloak, etc.). For local development, set up one or two providers.

### 3.1 Google

1. Go to [Google Cloud Console](https://console.cloud.google.com/).
2. Create a project (or use an existing one).
3. **APIs & Services → Credentials → Create Credentials → OAuth2 Client ID**.
4. Application type: **Web application**.
5. Authorized redirect URIs: `http://localhost:8080/login/oauth2/code/google`
6. Copy the **Client ID** and **Client Secret**.

The Google entry approves `https://oauth2.googleapis.com`, `https://www.googleapis.com` and
`https://openidconnect.googleapis.com` for tokens, signing keys and user info at first import.
An empty `DATAPIPELINES_AUTH_GOOGLE_APPROVED_ORIGINS=` in `deploy/secrets.env` restricts it to the issuer.
For a single-origin provider omit `approved-origins`. The Microsoft example adds `https://graph.microsoft.com`
for user info. See [Configuration §3.4](docs/configuration.md#34-auth).

### 3.2 Microsoft (Entra ID / Azure AD) — optional, single-tenant only in v1

The stock `application.yml` ships **Google only**; Microsoft is a commented-out provider
block you uncomment to enable. Multi-tenant registrations are **not supported in v1**: the
`/common` issuer's discovery metadata carries a `{tenantid}` template the OIDC discovery
client refuses, so it fails startup (auth.md §11.1).

1. Go to [Microsoft Entra admin center](https://entra.microsoft.com/).
2. **App registrations → New registration**.
3. Supported account types: **Accounts in this organizational directory only (Single tenant)**.
4. Redirect URI (Web): `http://localhost:8080/login/oauth2/code/microsoft`
5. Copy the **Application (client) ID** — your `{tenant-id}` is on the same page (Directory/tenant ID).
6. **Certificates & secrets → New client secret** → copy the **Value**.
7. Uncomment the `microsoft` block in `application.yml` (its issuer-uri already points at
   `https://login.microsoftonline.com/{tenant-id}/v2.0` — fill in your tenant id).

### 3.3 Any other OIDC provider (Okta, Auth0, Keycloak, etc.)

1. Register an OAuth2/OIDC client in your provider's admin console.
2. Set the redirect URI to: `http://localhost:8080/login/oauth2/code/{provider-name}`
   where `{provider-name}` is whatever you'll use in the config (e.g., `okta`, `keycloak`).
3. Copy the **client ID**, **client secret**, and the provider's **issuer URI**.

Common issuer URIs:

| Provider | Issuer URI |
|---|---|
| Google | `https://accounts.google.com` |
| Microsoft (single tenant) | `https://login.microsoftonline.com/{tenant-id}/v2.0` |
| Okta | `https://{your-org}.okta.com` |
| Auth0 | `https://{your-tenant}.auth0.com` |
| Keycloak | `https://{host}/realms/{realm}` |

---

## 4. Configure Environment

Two kinds of file, and the split matters: **settings are tracked in this repository, secrets are not** ([Environments §6](docs/environments.md#6-secrets)).

The laptop's settings already exist and need no editing: `deploy/env/defaults.env` is the
one tracked settings file, and it already carries the posture (`development`), the host
ports §2 publishes, console logging and `DATAPIPELINES_ENV=local`. What you create is the
one git-ignored file that holds credentials:

```bash
./app.sh --scaffold            # generates deploy/secrets.env, mode 600, from the template
```

or by hand, which is the same file with the values left to you:

```bash
cp deploy/secrets.env.example deploy/secrets.env
chmod 600 deploy/secrets.env
```

The scaffold fills everything below in for you. By hand, nine lines matter and the rest of
the template is optional:

```bash
# MUST be real base64 of >=32 random bytes; a placeholder here fails startup
# validation (configuration.md §7) by design.
DATAPIPELINES_JWT_SECRET=<paste output of: openssl rand -base64 32>
# MUST decode to exactly 32 bytes.
DATAPIPELINES_DB_ENCRYPTION_KEY=<paste output of: openssl rand -base64 32>

# The infrastructure of §2: the app's database login, its migrations', the database's own
# administrator, and Redis. A different one for each: openssl rand -base64 24.
SPRING_DATASOURCE_PASSWORD=<paste>
SPRING_FLYWAY_PASSWORD=<paste>
POSTGRES_PASSWORD=<paste; for a volume you already have, see §2>
DATAPIPELINES_REDIS_PASSWORD=<paste>

# Local password login (auth §5A) — the zero-setup path, no OIDC client needed.
# The seed is the FIRST ADMIN's one-time credential; you set a new password on
# first sign-in. Delete these three lines to go OIDC-only.
DATAPIPELINES_AUTH_LOCAL_ENABLED=true
DATAPIPELINES_AUTH_LOCAL_BOOTSTRAP_PASSWORD=dev-admin
DATAPIPELINES_AUTH_BOOTSTRAP_ADMIN_EMAIL=dev@example.com
```

**Only for `./app.sh --start --demo nyc`** — fill four more lines in `deploy/secrets.env` (hex, not base64, a different one for each: `openssl rand -hex 24`, as `deploy/secrets.env.example` says):

```bash
# Only for `./app.sh --start --demo nyc` — a different hex secret for each: openssl rand -hex 24.
SAMPLE_PG_PASSWORD=<paste>
SAMPLE_MYSQL_PASSWORD=<paste>
SAMPLE_MYSQL_ROOT_PASSWORD=<paste>
SAMPLE_PG_PROVISION_PASSWORD=<paste>
```

The sample loader's login name (`SAMPLE_PG_PROVISION_USER`, default `dp_sample_loader`) and the sample reader's login name (`SAMPLE_DB_USER`, default `dp_demo_ro`) come from `deploy/env/defaults.env`; uncomment and override either in `deploy/secrets.env` under the same name, as `deploy/secrets.env.example` lists them (see [Deployment §4.1.1](docs/deployment.md#411-the-metadata-databases-logins) for the loader's role rules).

`deploy/env/defaults.env` already points `SPRING_DATASOURCE_URL` and `DATAPIPELINES_REDIS_*` at the infrastructure §2 started, so `deploy/secrets.env` only carries what must not be tracked — the four passwords that stack uses (plus the four sample passwords above when running `--demo nyc`), the app's own secrets, and this box's `DATAPIPELINES_AUTH_BASE_URL`. `deploy/env/defaults.env` is the full reference for everything else: every `DATAPIPELINES_*` variable this build binds, with the value it ships, and `deploy/secrets.env.example` names every one of them again, commented, so you can see what you may override without leaving the file you are editing.

**OIDC secrets** are optional while local login is enabled (§3). For Google — the only provider the stock `application.yml` ships — add `GOOGLE_CLIENT_ID` and `GOOGLE_CLIENT_SECRET` to `deploy/secrets.env`. For Microsoft, uncomment the provider block (§3.2) first; for any other provider, mount your own yml with `SPRING_CONFIG_ADDITIONAL_LOCATION` ([Environments §3](docs/environments.md#3-the-variable-contract)).

**The two variables** ([Environments](docs/environments.md)): a laptop is `DATAPIPELINES_ENV=local` — which `defaults.env` sets, alongside `DATAPIPELINES_POSTURE=development` — and `local` is the one environment that gets its posture for free. Every other environment name must say which posture it wants or the app refuses to start.

The provider list itself (names, issuer URIs, display names) is configured in `application.yml` — see [Auth spec §11.1](docs/auth.md#111-oidc-provider-configuration). Only secrets go in env vars.

**Workspaces:** everything you author (pipelines, templates, executions) lives in exactly one
workspace, and what you may DO there is your membership's role, not a global grant
([auth.md §11A](docs/auth.md#11a-roles)). Workspaces are created by super admins; the one that
ships is `demo`, and a user with no membership joins it as a **viewer** on first login. The
provisioning modes (`auto-per-user`, `self-serve`, `closed`) and `open-join` were removed in
RBAC round 1 and are refused by name at startup — if your `.env` still sets either, delete the
line. See [configuration.md §3.17](docs/configuration.md#317-workspaces) and
[auth.md §5.6](docs/auth.md#56-workspace-resolution--the-dp-workspace-header).

Generate secrets:
```bash
openssl rand -base64 32    # for JWT_SECRET
openssl rand -base64 32    # for DB_ENCRYPTION_KEY
```

---

## 5. Sync the Design System

The design system lives in a sibling project:

```bash
cd ../design-system-starter
npm install
npm run build                # produces dist/
cd ../datapipelines
./scripts/sync-design-system.sh   # copies dist/ → modules/web/src/main/resources/static/vendor/design-system/
```

Run this whenever the design system changes. The script records the version and SHA-256 of every vendored asset in `modules/web/src/main/resources/static/vendor/design-system/vendor-manifest.json` — one manifest for all vendored assets (design system CSS, Cytoscape, dagre, Alpine, the Lucide icon subset, and since 079 the webfonts under `static/vendor/fonts/` — JetBrains Mono since 079, the sans face Noto Sans since 551, before it Inter 079–551). See [Pipeline Editor §12.1](docs/pipeline-editor.md#121-file-structure). `./scripts/sync-design-system.sh --check` verifies the committed assets and the manifest's hashes against `dist/` without writing anything (exit 1 on any drift — including the manifest's sha256 key set *or* `files` array drifting from the curated file list in either direction, 014/F3 + 018/F6).

---

## 6. Build and Run

The one-command path is `./app.sh` at the repo root — fully Dockerized, no local
Java or Gradle: `./app.sh --start` builds the jar with the pinned Gradle wrapper
inside a JDK container (cache in git-ignored `.gradle-docker/`), packages it with
the repo Dockerfile as `datapipelines:local`, and runs the **production-shape
stack** (`deploy/compose.yml` + the `compose.local-build.yml` image
override — the same stack deployment.md Appendix A describes; secrets in
git-ignored `deploy/secrets.env`, scaffolded with generated values on first
run). A checkout also built by a host `./gradlew` has its `modules/*/build` removed by the
next `--start`, once, because the container's build would otherwise package host outputs
whose sources are gone (#281). `./app.sh --stop`
stops it; `--status` / `--logs` inspect it. The rest of this section is the
Gradle-on-host development flow the IDE path also uses:

```bash
# Load the env files, in precedence order — secrets last. `set -a` exports every
# variable they assign; this is exactly what the bare-jar deployment does
# (docs/environments.md §4 "Loaders").
set -a
. deploy/env/defaults.env
. deploy/secrets.env
set +a

# Build (skip tests for speed during dev)
./gradlew build -x test

# Run. The POSTURE selects the Spring profile — do NOT pass --spring.profiles.active
# yourself; a value that disagrees with DATAPIPELINES_POSTURE refuses startup.
./gradlew :modules:app:bootRun
```

Or run from your IDE: main class `co.datapipelines.DatapipelinesApplicationKt`, environment variables from the two files above.

The app starts on `http://localhost:8080`.

**The JavaScript isolate is in the image, never in the jar (#8).** The jar carries the polyglot
API; the GraalJS isolate binary (`org.graalvm.polyglot:js-isolate-community`) is a test-runtime
dependency only, so `bootRun` and a bare `java -jar` report JavaScript unavailable (no product
path selects it before #8's lane 8b). The Dockerfile's runtime stage fetches the `TARGETARCH`'s
isolate jar from Maven Central into `/opt/graaljs` and checks it against the pinned sum
(`GRAALJS_VERSION`, `GRAALJS_SHA256_LINUX_AMD64` / `_AARCH64`; a mismatch fails the build at
`sha256sum -c`), puts it on the class path through `LOADER_PATH=/app/lib,/opt/graaljs`, and runs
`JavaScriptResourcesMain` as root to unpack the isolate's native resources into
`/opt/graaljs/resources`, made read-only for everyone; the ENTRYPOINT names that cache with
`-Dpolyglot.engine.userResourceCache`, so a read-only root filesystem runs it. A GraalVM bump is
three edits that must agree — the catalog's `graalvm`, the version ARG and both sums —
and `DockerfileGraalJsPinTest` stays red until the sums are those of the jars the tests ran.
`./app.sh --start` builds it unchanged; the image build needs network access to repo1.maven.org.

### 6.1 Run from IntelliJ IDEA

1. **Run → Edit Configurations → + → Application.**
2. **Main class:** `co.datapipelines.DatapipelinesApplicationKt`
3. **Module classpath:** the `app` Gradle module's `main` source set (in the module picker this reads as the app project's main source set)
4. **Program arguments:** none. `DATAPIPELINES_POSTURE` (from `deploy/env/defaults.env`) selects the Spring profile; setting `--spring.profiles.active` yourself to a different posture refuses startup.
5. **Environment variables:** the *Environment variables* field has a file-picker icon on the right, and IntelliJ accepts several files — select `deploy/env/defaults.env` and then `deploy/secrets.env`, in that order. Later wins, same as the shell. IntelliJ exports them into the launched process. (Do not paste the secrets into the stored run config.)
6. **Working directory:** the project root (default).

Debug works as usual — set a breakpoint and use the bug icon instead of run. Live reload is not configured; re-run after code changes.

Verify with:

```bash
curl http://localhost:8080/health
```

If startup fails with `datapipelines.auth.base-url must be set…`, your env file is missing `DATAPIPELINES_AUTH_BASE_URL` (§4). If it fails on a `MICROSOFT_*` placeholder, both provider placeholder sets must resolve (§4).

### 6.2 Dependency lockfiles

Every module resolves its dependencies against its committed `gradle.lockfile`
(module-structure.md §7.6). STRICT locking constrains resolution to the committed
versions and refuses unresolved lock state. It does not guarantee that a catalog
version change fails: a lower request can resolve to the locked higher version
(#566). Check the resolved dependency graph and the lock diff when changing the
catalog; a passing build alone does not prove that the requested version took
effect. The catalog/lock agreement guard remains tracked in #694. Do not bypass
lock-state or dependency-verification failures.

**Updating the locks** — the only correct response to a *deliberate* dependency
change:

```bash
./gradlew resolveAndLockAll :buildSrc:resolveAndLockAll --write-locks
```

This resolves every resolvable configuration in every module and rewrites all
`gradle.lockfile` files (plus `buildSrc/gradle.lockfile`). The bare `resolveAndLockAll`
selects the root build's projects only; without `:buildSrc:resolveAndLockAll`, buildSrc's
ktlint and detekt tool configurations (#724) keep their old lock state. Read the resulting
diff like any dependency review — it shows exactly which versions moved — and
commit it in the same commit as the catalog/build-file change that caused it.
A lockfile diff with no corresponding dependency change means something drifted
that you did not intend; investigate, don't commit. A dependency added to a library
module moves the lock of every module that resolves it too: #8's GraalVM API in
`scripting` added sixteen lines to its own lock and the same seven (its runtime class
path's GraalVM jars) to each of the ten locks whose runtime class path reaches `scripting` —
additions only, every one a GraalVM artifact.

- To move a single module (say, bump only SLF4J): change the version, then
  `./gradlew resolveAndLockAll --write-locks --update-locks org.slf4j:slf4j-api`.
- Never edit a `gradle.lockfile` by hand (its own header says why).
- The `-Poracle` / `-Pmysql` drivers are deliberately excluded from lock
  validation — one lockfile cannot validate both flag states; the reason is
  commented in `modules/datasources/build.gradle.kts`. They are the only
  exclusions.
- STRICT mode also fails when a configuration has no recorded lock state, so
  adding a new resolvable configuration (e.g. a new plugin) requires a
  `--write-locks` run before the build goes green again.

### 6.3 Dependency verification (checksums)

Every artifact the build downloads — dependencies AND plugins, for every module
and buildSrc — is verified against a committed SHA-256 checksum in
`gradle/verification-metadata.xml` (Gradle's dependency verification, strict
mode). A download whose checksum differs from the committed one fails the
build naming the artifact: this is the supply-chain twin of the lockfiles
(locks pin WHICH version; verification pins WHAT BYTES).

Invoke buildSrc's tests by root task path (`./gradlew :buildSrc:cleanTest :buildSrc:test`)
so their classpath is verified; `-p buildSrc` makes buildSrc its own root build with
no verification metadata and verifies nothing — never use it where verification matters.

buildSrc's Gradle TestKit probes are root builds of their own too, so each probe copies this
file into its root (`gradle/verification-metadata.xml`, via `ProbeVerification.kt`, #742):
everything a probe downloads from Maven Central verifies against the same committed
checksums as the modules, and a mismatch fails the probe naming the artifact.
`ProbeVerificationTest` plants one wrong checksum to prove it. Gradle re-verifies
artifacts already in a warm TestKit cache, so a laptop run checks them too. CI's
`cold-verify` job runs the probes on a cold TestKit cache every time. A probe that needs an
artifact the modules never resolve fails on the MISSING entry. To add it, remove the cache used by that probe: `buildSrc/build/tmp/test/work/.gradle-test-kit`
for the default TestKit runner, or `build/703-probes/gradle-user-home` for
`KtlintRemovedOnlyTest` (the writer, like the one below, needs a cold cache). Add `"--write-verification-metadata", "sha256"` to that probe's runner arguments for
one local run, and copy the probe root's
`gradle/verification-metadata.xml` out before the test ends. Diff it against this file, copy ONLY
the new `<component>` blocks in at the writer's sorted position, and revert the test edit. Name
each block in the commit, with its sha256 and why the probe resolves it.

PGP/signature verification is deliberately NOT enabled (deferred — key
management for ~500 artifacts is its own project; checksums already close the
"artifact changed upstream / MITM mirror" hole against a trusted first
download).

**Updating the metadata** — required whenever a dependency change is
deliberate, in the same commit as the lockfile update:

```bash
./scripts/verification-metadata-cold.sh write; echo "exit=$?"
```

Read the exit. The three modes of the script (`write` here, `inventory` and `replay` under
"Pruning") share one contract, and the usage text at the top of the script says the same:

- `0` is done.
- `75` means the checkout's verification lock refused (it is busy, or the machine is below the
  lock's memory floor) and nothing was touched, so wait and run it again.
- `2` means the script refused before touching anything and says why on its last lines: a wrong
  argument; it was not started from the top of a checkout; the lock could not be set up; a path it
  uses is reached through a symbolic link; or a file it writes by name is a directory or another
  non-regular file, or has a second name (a hard link).
- `3` and `129`, `130`, `131`, `141`, `143` belong to `inventory` (step 1 of "Pruning").
- Any other value means a step failed after the run was admitted, and the metadata is incomplete.
  The last lines name the FIRST failing step and its exit: the exit of the command that failed in
  it (a copy, a byte comparison, a Gradle call, the daemon helper, the check against `HEAD`), or
  `1` when one of the script's own checks failed (and it says which on its own line). The script
  exits with that value, except when it is one of the values above: then the script exits `1`, so
  a Gradle or helper exit of `2`, `75` or `130` never reads as a refusal or a signal. A later
  failure (putting the committed file back, removing the home) is reported too, with its own
  exit, and never replaces the first.

The script takes the lock of §9.4 ("Focused iteration with existing tasks") before it touches
anything, and holds it until it has removed what it made. It uses ONE cold Gradle home at a time,
`build/verification-cold/`, on disk and never under `/tmp`, empty at the start. Afterwards it stops
the Gradle and Kotlin daemons that run from that home (`scripts/lib/gradle-home-daemons.py`: a
daemon is the home's when its classpath lies in the home, never because the path appears somewhere
on its command line; never `./gradlew --stop`, which stops the daemons of every checkout on the
machine) and removes the home only once nothing runs from it. It writes and removes only inside
the checkout: when `build/verification-cold`, `build/verification-prune`, a TestKit cache, or a
directory above one of them is a symbolic link, it names the path and stops with `2`.

The script runs four writer passes, all in that one home, so what one downloads is recorded once:

- `resolveAndLockAll :buildSrc:resolveAndLockAll help :modules:app:bootJar resolveDependencyVerificationSurface`, with `--write-locks`;
- `-Pmysql :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun`;
- `-Poracle :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun`;
- `-Pmysql -Poracle :modules:app:generateThirdPartyNotices --rerun`.

The first resolves every configuration (the point of `resolveAndLockAll`) and records each artifact's checksum; it is
the only one that writes locks and the only one that asks every project. The other three ask
for the documented driver builds, the jar (`./gradlew -Pmysql :modules:app:bootJar`,
`./gradlew -Poracle bootJar`, [deployment.md](docs/deployment.md)) and the notices task with
both flags (§10, "Third-party notices"), and nothing wider. MySQL is on the default test runtime, so the first
pass already records the driver; its own pass adds what the MySQL JAR's runtime graph and
its notices walk need. Oracle exists only under its flag, so a regeneration without its pass
drops the driver from the file. A flag never goes on the all-project surface
(`resolveDependencyVerificationSurface`, `resolveAndLockAll`): the drivers are excluded from
lock validation only in `modules/app` and `modules/datasources` (MySQL also in `modules/dag`
and `tests/integration-tests`), so in every other project that depends on
`:modules:datasources` a flagged resolution meets a strict lock that does not hold the driver:
it fails there, or under `--write-locks` writes the driver into that lockfile.

**Run it against a COLD `GRADLE_USER_HOME`** (the
empty home the script makes) with the same surface tasks CI's cold-verify job runs: a warm cache
already holds parent POMs Gradle reads off the metadata graph, so the writer never
records them and only CI's cold job finds the gap (2026-09-29, the jackson 2.21.6 bump:
`jackson-modules-java8-2.21.6.pom` was missing on every CI job while the laptop was green). Review the diff like the lockfile diff:
new entries must be exactly the artifacts your change introduced — on every configuration,
test runtime included: #8's test-only isolate aggregator records all four platform binaries
(under both `org.graalvm.polyglot` and `org.graalvm.js`), though none of them ships in the jar.

On a DuckDB bump this command runs after [deployment.md §3.1](docs/deployment.md#31-docker-image)'s
steps 3–5, never between the catalog edit and the Dockerfile `ARG`: its `:modules:app:bootJar`
runs the notices task, which refuses a catalog core ahead of the `ARG` (#936).

The writer adds new components and keeps the ones nothing resolves any more (the old driver's
block stayed in #936). Removing those is a second operation, never mixed with the first:

- A **bump** adds checksums. The writer adds, and you review the additions as above; it is
  committed with its lockfiles.
- A **prune** adds nothing. It runs against the committed, reviewed result of a bump, as
  "Pruning" below says, and only deletes.

Never delete an old version by name, or because no lockfile lists it any more: several versions
of one library resolve at once (buildSrc's lockfile holds five `kotlin-stdlib` versions on
different classpaths), the build tools resolve parent and platform POMs no lockfile lists, and only a
cold resolution shows that nothing asks for one.

#### Pruning

The report `python3 -I scripts/verification-metadata-unlocked.py` tags what to look at; it
decides nothing. Section (a) lists every component no tracked `gradle.lockfile` or
`settings-gradle.lockfile` names, (b) the Kotlin 2.4.20-RC / RC3 components, (c) the part of (a)
whose `group:name` is locked at another version. The sections overlap, and every one of them can
hold an entry the build needs (an unlocked tool classpath, a profile driver, a parent or platform
POM). It only reports and always exits 0; a `REPORT INCOMPLETE` line on stderr means there is
no report, whatever the exit code.

1. Start from a clean tree whose metadata and lockfiles are committed, and take the inventory:
   ```bash
   ./scripts/verification-metadata-cold.sh inventory; echo "exit=$?"
   ```
   It saves the committed file as `build/verification-prune/committed.xml`, that exact file (a
   directory or anything else that is not a plain file at that name is refused with `2` before
   anything is touched), and compares the copy byte for byte; then it empties `<components>` (keeping the lines above it and the two closing lines), runs the four
   writer passes of "Updating the metadata" on an empty home, and saves their output as
   `build/verification-prune/inventory.xml`. Once it starts replacing the working file, the
   script tries to restore it before exit, including when it catches a signal. Two cases can
   leave the working file different from the committed one:
   - A kill that cannot be caught (`kill -9`) can leave the writer's output in place without a recovery message.
   - A copy or a check against `HEAD` fails during restoration. The script prints
     `verification-metadata-cold: RESTORE FAILED. Run: git restore --source=HEAD --worktree -- gradle/verification-metadata.xml`
     once for each attempt that fails. The run tries at its end and again on exit if the file
     still needs restoration or verification. An early signal can leave only the exit attempt.
     If verification never succeeds, the working file may still be the emptied copy or the
     writer's output. A copy can also succeed before its verification fails. The exit stays the
     first failure's, the signal's or `3`. No `inventory.xml` or pending file is left.

   In both cases type `git restore --source=HEAD --worktree -- gradle/verification-metadata.xml`
   (safe when the file is already back), then check `git status --porcelain`. Review any other
   paths it lists, including lockfiles after exit `3`. The next inventory returns `2` while
   the tree is dirty. The inventory is published last, after the committed file is back and the
   cold home is removed. Read the exit before the file:
   - `0` is done: `inventory.xml` is this run's, and no `inventory.xml.part` is left.
   - `75` (the lock refused) and `2` (the script refused: the tree is not clean, a file under
     `build/verification-prune/` is in the way, or as in "Updating the metadata") mean nothing was
     touched, so an inventory from an earlier run is still there, byte for byte, and is still
     that run's.
   - `3` means a pass changed a lockfile: the committed locks are not what this tree resolves, so
     the inventory would describe another graph. Read the diff, restore the lockfiles with
     `git restore`, and prune nothing.
   - `129`, `130`, `131`, `141` and `143` mean a HUP, INT, QUIT, PIPE or TERM reached the script.
   - Any other value is a failed step, named on the last lines, as in "Updating the metadata"
     (`1` when the step's own exit was one of the values in this list).

   Every exit but `0`, `75` and `2` leaves no inventory, an earlier one included, and no pending
   file. If stderr reports `RESTORE FAILED`, follow the recovery steps above. A `kill -9` can
   interrupt cleanup. Never commit the inventory.
2. Compare the inventory with the committed file, artifact by artifact (component coordinate
   and artifact file name). An inventory artifact the committed file lacks, or holds with another
   sha256, is a **STOP**: a prune approves nothing, so that artifact belongs to a bump and its
   review, never to this change.
3. Delete from the committed file only the `<artifact>` blocks the inventory lacks, and each
   `<component>` block left without an artifact, whole. Keep every artifact of the components in
   the hand-verified table below. Nothing is added, reordered or rewritten.
4. Review it mechanically: `git diff --numstat -- gradle/verification-metadata.xml` prints `0` as
   its first field (no added line), and the diff touches no line above `<components>` (the XML
   declaration, the namespaces and the two policy lines).
5. Replay it strictly:
   ```bash
   ./scripts/verification-metadata-cold.sh replay; echo "exit=$?"
   ```
   It runs on a NEW empty home, `build/verification-cold/replay`, with cold TestKit caches (it
   removes `buildSrc/build/tmp/test/work/.gradle-test-kit` and `build/703-probes/gradle-user-home`
   first, under the same lock and daemon check) and no `--write-*` argument anywhere. `75` and `2`
   mean what they mean in step 1: nothing was touched. Any other exit is a failed step: a red row
   prints its own exit in its `replay row <n> exit=<e>` line, and the script exits with it, or
   with `1` when it is one of the values in "Updating the metadata". Its seven rows,
   in order, stopping at the first red one:
   1. `help :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun resolveDependencyVerificationSurface`;
   2. `-Pmysql :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun`;
   3. `-Poracle :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun`;
   4. `-Pmysql -Poracle :modules:app:generateThirdPartyNotices --rerun`;
   5. `:buildSrc:resolveEveryConfiguration`, a task registered by the init script the script writes
      to `build/verification-prune/resolve-all.init.gradle.kts` (buildSrc has no task that
      resolves all of its configurations without `--write-locks`);
   6. `:buildSrc:ktlintCheck :buildSrc:detekt --rerun-tasks`;
   7. `:buildSrc:cleanTest :buildSrc:test`, then `./scripts/test-recount.sh buildSrc/build/test-results/test`.

   The first row is CI's cold-verify surface with the notices walk forced; the next three are
   the driver builds of the writer; the last three are buildSrc's whole graph, its lint tools and
   its TestKit probes (each probe verifies against this file, so a probe-only artifact shows
   here). A `Third-party notices:` line in each of the first four logs says the walk ran. Each
   row's log is `build/verification-prune/replay-logs/row-<n>.log`, and the script prints
   `replay row <n> exit=<e> log=<path>`. These are red: a row 1 to 4 that exits 0 without its
   `Third-party notices:` line, a row 5 without its `> Task :buildSrc:resolveEveryConfiguration`
   line, a recount with a failure or an error, and a replay that changes the file. The logs stay; the home
   and both caches are removed as in "Updating the metadata".
6. A red replay whose `Dependency verification failed` block names an artifact missing from the
   file: copy that `<artifact>` block back from the committed history
   (`git show HEAD:gradle/verification-metadata.xml`), never from a download, and name it in the
   commit message with the replay line that needed it. A changed checksum, or an artifact the
   committed file never had, is the STOP of step 2; any other red (a compile error, a lock
   refusal, a test failure) is diagnosed, not restored. After ANY repair the whole replay runs
   again (the script starts from a new empty home by itself): a replay repaired on the way proves
   nothing about the final file.
7. Run `./gradlew verifyVerificationMetadataDocs`, run the report again, and commit the deletion on
   its own, listing the components it removes.

After editing `scripts/verification-metadata-cold.sh` or `scripts/lib/gradle-home-daemons.py`, run
`./scripts/verification-metadata-cold-test.sh` and
`python3 -I scripts/lib/gradle-home-daemons.py --self-test`; no check runs them automatically yet.

#### Hand-verified entries

The regeneration above **rewrites `gradle/verification-metadata.xml` and drops
any hand-written XML comment in it** — a comment is where a regeneration cannot
carry rationale. The rationale therefore lives HERE, not in the XML: the root
build's `verifyVerificationMetadataDocs` check (wired into `check`, beside
`verifyModuleDependencies`) fails the build when the XML contains `<!--` at all,
and when a component listed in this table is absent from the XML. An entry is
hand-verified when Gradle cannot fetch the artifact itself (a platform POM read
off the metadata graph, never a classpath) and someone computed the checksum by
hand; add one row per component, and never write the reason into the XML.

| Component | Why it is needed | Where the checksum came from | Date |
|---|---|---|---|
| `io.netty:netty-bom:4.2.17.Final` | jsoup 1.23.x's own POM imports netty-bom for ITS integration tests; Gradle reads the platform, which never lands on any classpath (the repo's netty stays locked at 4.1.137.Final) but its POM must verify | computed over the artifact fetched from repo1.maven.org | 2026-09-21 |

---

## 7. Verify

```bash
# Health check (root-level, no auth — not under /api/v1)
curl http://localhost:8080/health

# Should return:
# {"status":"UP","version":"...","components":{"database":"UP","redis":"UP","h2_factory":"UP"}}

# Open browser
open http://localhost:8080/login
```

The health payload shape is specified in [REST API §11.1](docs/rest-api.md#111-health-check).

You should see the login page with the email/password form (local login from §4) — and one "Sign in with …" button per OIDC provider only if you configured any ([Auth §5.3](docs/auth.md#53-login-page-dynamic--renders-buttons-for-each-configured-provider)). Sign in as `dev@example.com` / `dev-admin`; the app asks you to set a new password on first login ([auth §5A.4](docs/auth.md#5a4-forced-password-change)).

---

## 8. Create Test Data

> **Shortcut: use the published sample data instead.** `./app.sh --start --demo`
> brings up the same stack with three real, cross-engine sample databases (NYC
> taxi trips on Postgres, weather on MySQL, reference tables on SQLite) already
> registered, and two working cross-datasource example pipelines seeded into your
> personal workspace — so §8.1–§8.4 below are done for you and §8.5 has something
> to talk to. See [deployment.md Appendix B](docs/deployment.md#appendix-b-demo-quickstart--the-published-sample-data)
> for the quickstart and the MySQL-driver note, and
> [scripts/sample-data/README.md](scripts/sample-data/README.md) if you need to
> build or re-publish the artifacts. Everything below stays the way to create
> data of your own.

### 8.1 Register a datasource (after first login)

```bash
# The REST API is a SIGNED-IN SESSION's surface (#215 B2 — your MCP key reaches /mcp only).
# After logging in, copy the `dp_session` and `dp_csrf` cookie values from the browser's
# dev tools; a state-changing call sends both cookies plus the CSRF value again as
# DP-CSRF-Token (the double-submit, auth.md §8.4). All custom headers use the DP- prefix.
export DP_SESSION='<dp_session value>' DP_CSRF='<dp_csrf value>'
curl -X POST http://localhost:8080/api/v1/datasources \
  -H "Content-Type: application/json" \
  -b "dp_session=$DP_SESSION; dp_csrf=$DP_CSRF" -H "DP-CSRF-Token: $DP_CSRF" \
  -d '{
    "name": "pg-local",
    "display_name": "Local Postgres",
    "dialect": "POSTGRES",
    "jdbc_url": "jdbc:postgresql://localhost:5434/testdb",
    "username": "postgres",
    "password": "postgres"
  }'
```

### 8.2 Create a template

```bash
curl -X POST http://localhost:8080/api/v1/templates \
  -H "Content-Type: application/json" \
  -b "dp_session=$DP_SESSION; dp_csrf=$DP_CSRF" -H "DP-CSRF-Token: $DP_CSRF" \
  -d '{
    "id": "active_users.sql",
    "dialect": "POSTGRES",
    "display_name": "Active Users",
    "description": "Get all active users. Declares no parameters.",
    "imports": [],
    "body": "SELECT id, email, name, created_at FROM users WHERE is_active = true ORDER BY created_at DESC"
  }'
```

Templates declare no parameter schema — the variables a body may reference are exactly the keys of the calling pipeline's `parameters` map, validated by dry-render when the *pipeline* is saved ([Templates §3.2](docs/templates.md#32-field-reference)). `imports` binds library templates to namespace aliases; the body never contains `<#import>` ([Templates §6](docs/templates.md#6-library-templates)).

### 8.3 Create a pipeline

```bash
curl -X POST http://localhost:8080/api/v1/pipelines \
  -H "Content-Type: application/json" \
  -b "dp_session=$DP_SESSION; dp_csrf=$DP_CSRF" -H "DP-CSRF-Token: $DP_CSRF" \
  -d '{
    "schema_version": 1,
    "name": "active_users",
    "display_name": "Active Users",
    "description": "List all active users from local PG",
    "parameters": {},
    "nodes": [{
      "id": "fetch_active_users",
      "description": "Fetch active users",
      "type": "DQL",
      "source": "pg-local",
      "template": {"id": "active_users.sql", "version": 1},
      "depends_on": []
    }]
  }'
```

No `output` block: an omitted `output` on a DQL node defaults to `target: caller`, so this single node **is** the caller node — the one whose rows come back to you. At most one node per pipeline may resolve to `caller`; zero is also legal (a pure write-back pipeline just returns stats). See [Pipeline Contract §16.1](docs/pipeline-contract.md#161-minimal-pipeline-single-source-read).

### 8.4 Execute the pipeline

Open the pipeline's workspace in the browser: `http://localhost:8080/pipelines/{id}` (the old `/editor` URL redirects there)

Click **Execute** — it pins the version the page is viewing. Watch the graph node turn blue → green. Result appears in the preview panel.

### 8.5 Connect an Agent (MCP)

Agents (Claude, CoPilot, OpenCode, Kimi, Cursor, …) talk to the running app through its MCP server — a Streamable HTTP endpoint at `POST /mcp` ([MCP spec §3](docs/mcp-server.md#3-transport--protocol)). The transport is **API-key-only**: no browser cookies, no OIDC session. Create an MCP key on the **Keys page** (keys v2 A15 — no key is minted at sign-in): pick kind `mcp` and the role it should act with — the dialog offers only roles whose permissions are a subset of your own ([Auth §7.4](docs/auth.md#74-issuance)); copy the plaintext once; revoke it from the same page to rotate. The key acts as its own identity holding that role ([Auth §7.5](docs/auth.md#75-key-roles)); it connects an MCP client to `/mcp` and nothing else.

Example client configuration (OpenCode — `~/.config/opencode/opencode.jsonc`, or a project-level `opencode.json`):

```jsonc
{
  "mcp": {
    "datapipelines": {
      "type": "remote",
      "url": "http://localhost:8080/mcp",
      "headers": { "DP-API-Key": "dpk_<id>.<secret>" }
    }
  }
}
```

For clients that can only set the standard Authorization header, `"Authorization": "Bearer dpk_<id>.<secret>"` is equivalent ([MCP §3.2](docs/mcp-server.md#32-auth-headers)). Keep the key out of version control — global config or an untracked file.

Restart your agent client after adding the config (MCP servers are discovered at startup). Once connected, the agent sees 18 tools (`pipelines_create`, `pipelines_execute`, `templates_render`, `datasources_get_schemas`, `datasources_get_tables`, `executions_get_result`, …) plus 3 prompts (`analyze_pipeline`, `create_pipeline_for_question`, `debug_failed_execution`) — the full surface is in [MCP spec §6](docs/mcp-server.md#6-tools).

Notes for agent users:

- `pipelines_execute` is a **single blocking call** — it returns when the execution reaches a terminal state or times out (default 600s). Progress arrives as the `node_stats` array in the final result, not as streamed notifications ([MCP §6.2.3](docs/mcp-server.md#623-pipelines_execute)).
- Results page through `executions_get_result` within the TTL; `has_more: true` means there are more pages.
- To cancel a stuck execution: `DELETE /api/v1/executions/{id}` from REST (no MCP cancel tool in v1).
- `/mcp` shares the per-user rate limiter with `/api/v1` ([REST §12](docs/rest-api.md#12-rate-limiting)).

---

## 9. Run Tests

```bash
# Unit tests (fast)
./gradlew test

# Integration tests (slower — starts Testcontainers)
./gradlew integrationTest

# One module's tests
./gradlew :modules:typesystem:test

# With coverage
./gradlew test jacocoTestReport
```

Integration tests use **Testcontainers** to spin up real Postgres, Redis, and source databases (PG, MySQL, MSSQL) in Docker containers. Docker must be running.

### 9.0 The browser suite and the screenshot driver

Both live in `tests/browser-tests`, download a chromium binary on first use and launch a real
browser. Only the **screenshot driver** is outside `build`/`check`. The **browser suite** is the
module's `test` task, so a local `build` runs it like any module's tests; `browserTest` runs it
alone. **CI's `gate` job no longer runs it (#669):** CI's `browser` job does, in three parallel
shards (`-Pdp.browser.shard=<i>/3`, the partition in `buildSrc/src/main/kotlin/BrowserShards.kt`,
§9.4), and the gate job excludes it exactly as the local gate does. **`scripts/gate.sh` excludes it** from both of its
`build` invocations (`-x :tests:browser-tests:test -x :tests:browser-tests:verifyTestsExecuted`, plus
`:tests:browser-tests:testClasses` requested explicitly because `-x` would drop the compile too;
owner ruling 2026-10-09): the local full gate after a merge runs every other test, and CI's
`browser` job on `next` is the browser suite's only full run; the module still compiles and lints
in the gate, and its `check` runs `verifyBrowserShardPartition` (no browser). (This
section said until #283 that the suite, too, was outside `build`; every gate log says otherwise.
The comments in the root build and the module's build file carried the same claim until #297.)

```bash
./gradlew browserTest      # the Playwright golden-path suite (module-structure §5.12)
```

**A browser test waits on ITS event, never on a position (#283).** After an action, synchronise
on something that belongs to that action: the response it caused (`page.waitForResponse`, and keep
the id it returns), the row carrying that id (`[data-run-id='…']`), the read for that id — never on
"the first row", a fixed sleep or a longer timeout. `SchedulesBindingsBrowserTest`'s shots test
waited on the first run row's state: from its second (dark) iteration on the list already held
the first iteration's run, succeeded, so the wait passed at once, and the click on the first row
could open the NEW run while it was still queued — not prepared, so its §20.11 read had no
`resolved_parameters` and the slot it waited for never appeared (30 s on the box, 90 s on CI).
A loop in a test re-synchronises in every iteration; no iteration inherits the previous one's state.

**A page's FIRST render gets the loaded-box bound, not the action default (#327).** The one wait
that competes with everything else the box is doing — the create-workspace form's appearance after
`navigate("/workspaces")`, the switcher's after the create's reload — has red three gates
(#283/#303/#327) at 30 s while every assertion held, each green on the incremental. Those waits
use `BrowserSuite.FIRST_RENDER_TIMEOUT_MS` (90 s, CI and local alike); every action after them
acts on a present DOM and keeps the ordinary patience (30 s locally, where a 30 s wait IS the
defect; the gates raise that to CI's 90 s per action with `-Pdp.browser.ciPatience=true`, #438).

**A failed workspace switch names the ONE phase that did not finish (#761).**
`BrowserSuite.enterWorkspace` runs seven phases in order: `switcher-render` (the reload and the
switcher's first render), `shell-init` (the `window.__dpShellInit` wait), `select`,
`switch-request` (the 15 s wait for the switch request and its one re-dispatch), `switch-result`
(the response or failure and its `Location`), `dashboard-landing` and `selected-value`. Every red
it raises leads with `phase=<name>` and prints only what that phase can have observed. A shell that
never initialized reads `phase=shell-init`, `request=none`, the document's URL, readiness and flag,
and the subresource loads that failed since the reload (all counted, the first ten listed, origin
and path only). It never claims a switch request the page did not send.
`WorkspaceSwitchOutcomeBrowserTest` pins the init phase with a planted `shell.js` abort, and the
switch-result phase with an aborted, a 403 and a 302 switch.

**Every `BrowserSuite` setup wait names its step (#825).** A timeout in `login`, the workspace
create flow (`createWorkspace`, `createWorkspaceOn`, `createWorkspaceWithoutEntering`),
`openBrowserTree` or `ensureTheme` raises an `AssertionError` from `BrowserSuite.named`, never
Playwright's bare `TimeoutError`: `<the step> timed out — url=<where the page was>`, the step
naming what it waited on (a selector, an address, a family); login steps never name typed credentials. The render
and init waits append the document's facts from the suite's one probe, `shellInitFacts` (URL,
`readyState`, `__dpShellInit`): the login form's fields, the create form's first render and all
four of `ensureTheme`'s waits. The browser tree's root-level wait appends the tree as the wait
left it (mounted families, level count, the root level's status, completion, rows and error
sentence) before those facts. `BrowserSuiteSetupWaitsBrowserTest` pins every wrapper with a
planted failure (a held route, a planted page, a removed control) at a 5 s bound, then runs the
helper's real path with the plant gone. The derived fixtures (`DashboardBrowserSuite`,
`ParameterSetBrowserSuite`, `SchedulesBrowserSuite`, `VisualizationBrowserSuite`,
`RestTreeBrowserFixture`) and the support objects (`OverviewHomeBrowserSupport`,
`EditorRunFixtures`, through the top-level `namedWait`) name their waits
the same way, second sessions sign in through `login(on, …)` and `landOnDashboard(on)`, and
`FixtureSetupWaitsBrowserTest` pins each wrapper (#831); a change to `BrowserSuite` or to any of
these runs the FULL browser suite locally before handback (the #456 rule).

```bash
# The marketing site's screenshots, produced by a script rather than by hand (070 §C).
./app.sh --start --demo nyc                      # the deployment being photographed
./gradlew siteShots -PshotsUrl=http://localhost:8080 \
                    -PshotsEmail=you@example.com -PshotsPassword=…
```

`siteShots` drives a **running demo deployment** and overwrites the PNGs under
`modules/web/src/main/resources/static/site/img/`, which the marketing page serves. It is the
sibling of `websiteExport` (docs/deployment.md §6.7 — the S3 cold fallback that renders the
same page to static HTML): one produces the page, the other produces its pictures.

Why a script and not ten hand-taken images: the editor's layout moves (059 reshaped the graph
into cards, 065 re-homes the dock), and every time it moves, every screenshot on the page
becomes a picture of a product that no longer exists. **Re-run this after any UI round** and
the page catches up. The page's standing rule is that nothing a reader could mistake for a
screenshot may be illustrated, composited or retouched.

| Property | Value |
|---|---|
| Options | `-PshotsUrl` `-PshotsEmail` `-PshotsPassword` (required), `-PshotsFailingPipeline` (the failure shot), `-PshotsPipeline` / `-PshotsHeroPipeline` (photograph a richer pipeline than the seeded defaults — the graph/inspector shots and the hero), `-PshotsInspectNode` (which node the inspector shot opens), `-PshotsOnly=<name[,name…]>` (run only these captures of the `site` set — a two-shot round on its own stack must not overwrite the other PNGs with pixels from a different deployment), `-PshotsOut`, `-PshotsReview` |
| Account | Must have signed in once (its personal workspace carries the seeded examples) and must not still owe a forced password change — the driver fails loudly rather than photographing the change-password form |
| Output | Fifteen PNGs at 1440×900 or taller (the hero is 1440×1000), plus two full-page review captures (1440 and 390) under `build/site-review/` |
| Determinism | Fixed viewport at scale 1, `prefers-reduced-motion`, an injected stylesheet zeroing animations and carets, `document.fonts.ready` awaited, toasts removed, and clocks blanked — timestamps, relative ages (including the release dialog's "just now"), correlation ids and result TTLs |
| Not blanked | **Node run times.** "Run time and rows on each card" is content the page asks for; a card reading `000 ms` would be a retouched screenshot of a product that never ran |
| Reproducibility | Byte-identical across consecutive runs except `graph-cards.png` (its node run times), `executions.png` (the rows the run itself just added), and the release-step dialog's verdict rows (the check's own run stamps them) |
| Seeded state | The release-step capture seeds its own small draft (`nyc/review/release_gate` — one node, one release check) through the REST surface, because no seeded pipeline carries `checks[]`; the dialog is photographed, never submitted (release is a human's verb) |

**The `app` set (076 §E, #602).** `-PshotsSet=app` photographs every top-level screen at both review widths in both themes, plus one Playwright video of the boosted-navigation click-through. The shot list follows the menu — each of the eight families is photographed twice, the overview its rail item links and the flat catalog behind its View all — and the click-through walks the rail by `data-nav-section`, waiting on each anchor's own destination, so a menu re-route cannot strand it. The per-family table lives in the driver's KDoc (`SiteShotsMain.kt`, "The `app` set").

**The `home` set (175, #175).** `-PshotsSet=home` produces the home page's seven capability
figures (`home-*.png`): the same 1440×900 viewport at `deviceScaleFactor = 2` (2880×1800 PNGs),
with `-PshotsTheme=dark|light` (default `light`) driving the account's theme through the
settings select — asserted before the first capture and restored to whatever the account had
when the run started. The set is **read-only**: it never executes a pipeline, publishes an
endpoint, mints a key, probes a datasource or creates a workspace, and it logs every non-GET
request (`WRITE <method> <url>`) so a run against the live deployment can be audited. Six of
the seven captures are the live deployment's own state; `review-release` keeps the release
fixture's seeding and belongs on a throwaway lane instance
(`-PshotsOnly=review-release -PshotsUrl=http://127.0.0.1:<lane port>`). A target missing the
state a figure needs (two workspaces, a SUCCESS execution) fails loudly rather than
photographing an empty screen.

If a screen renders broken, it is **reported, not photographed** — and not edited afterwards.

**Reproducing `failure-detail.png`.** No seeded pipeline fails — a demo whose examples break
would be a bad demo — so the failure shot needs a throwaway pipeline, named with
`-PshotsFailingPipeline`. Without it the driver prints `SKIP failure-detail.png` and produces
the other nine. The state is made honestly (nothing is illustrated); against a `--demo nyc`
stack it is four steps:

```bash
# Load the env files (same idiom as §6) so SAMPLE_PG_PROVISION_USER and SAMPLE_PG_PROVISION_PASSWORD are set.
set -a
. deploy/env/defaults.env
. deploy/secrets.env
set +a

# 1. a login that works, so the datasource passes save-time validation — made by the login that
#    owns the sample database (deploy/secrets.env), not by the app's, which may not create one
docker exec -e PGPASSWORD="$SAMPLE_PG_PROVISION_PASSWORD" <project>-postgres-1 \
  psql -h 127.0.0.1 -U "$SAMPLE_PG_PROVISION_USER" -d dp_sample_trips -c "
    CREATE ROLE demo_probe_ro LOGIN PASSWORD 'probe-initial-secret';
    GRANT CONNECT ON DATABASE dp_sample_trips TO demo_probe_ro;
    GRANT USAGE ON SCHEMA public TO demo_probe_ro;
    GRANT SELECT ON trips_daily TO demo_probe_ro;"

# 2. register it (global datasources are admin-gated; the demo posture disables member ones)
POST /api/v1/datasources  {"name":"probe-trips-readonly","dialect":"POSTGRES","global":true,
  "jdbc_url":"jdbc:postgresql://postgres:5432/dp_sample_trips",
  "username":"demo_probe_ro","password":"probe-initial-secret","readonly":true}

# 3. a two-node pipeline: stage the zone lookup (succeeds), then read through the probe
POST /api/v1/templates   ops/probe/daily_totals.sql   (a SELECT over trips_daily)
POST /api/v1/pipelines   connectivity_probe

# 4. rotate the password out from under it — ONLY this login breaks
psql -c "ALTER ROLE demo_probe_ro PASSWORD 'rotated-out-from-under-it';"
```

The node then fails with the real thing: `pipeline.node.datasource_connection_failed`,
`FATAL: password authentication failed for user "demo_probe_ro"`, the node's facts, the
rendered SQL and the driver's own exception chain. None of this is in `examples.json`; it is
lane-local state and never reaches anyone's demo.

### 9.1 One container per module, not per suite

Each module's integration suites share ONE container per engine for the whole test JVM (a `SharedPostgres` / `SharedRedis` / `SharedE2e` singleton in the module's test sources; `auth` also has `SharedKeycloak`, `datasources` `SharedMysql`, and `SharedE2e` carries the lake suites' MinIO). The container starts on first touch, is reset to an empty state (databases dropped, buckets deleted, Redis flushed), and — in the domain modules — the shipped migrations are applied once; `app` and the E2E module let the first Spring context's Flyway do it, exactly as production boots.

A JVM-static singleton is one container per *fork*: with `dp.test.forks=3` (§9.5) a module's suites are split across three JVMs, so two suites share a boot only when Gradle lands them in the same fork. CI runs `dp.test.forks=1`, where the sharing is certain — and CI's 2-vCPU runner is where a Keycloak or MySQL boot is slowest.

Sharing is safe because of a rule the suites already follow: **each spec cleans the tables it touches** (`TRUNCATE ... CASCADE` plus re-seed) instead of relying on a fresh container, and E2E seeds carry suite-unique identities. When you add an integration suite:

- reference the module's shared container — never declare a per-class `@Container` for Postgres, Redis, MySQL (`datasources`), Keycloak (`auth`) or MinIO (`tests/integration-tests`);
- a per-class container is for a suite whose SUBJECT is the separate instance — a second deployment (`PromotionTwoDeploymentE2eTest`), a fresh-install walkthrough (`SampleDataBootstrapE2eTest`), a private Redis whose pub/sub the suite kills or counts, an engine pinned to the compose stack's exact image — and its KDoc says so;
- a shared Keycloak means the realm fixtures are read-only: a suite that must create or edit users, clients or sessions through the admin API declares its own container;
- clean what you touch, and give your seeds identities no other suite uses (emails, ids, names);
- a person seeded with `SharedE2e.withHumanDirectory` owns a login-directory row; a test that deletes the person deletes that row too (person first), because the next application start in the same test JVM recounts both and holds the directory on a mismatch;
- if your assertions are global (exact-set listings, whole-table counts) or your suite re-seeds the shared `acme`/`globex` fixture world, call `E2eClean.beforeSeeding()` from your first-test seed hook;
- if you need the schema in a partial migration state, take `SharedPostgres.scratchDatabase("your_name")` — a fresh empty database on the same container.

**Pooled or unpooled — pick deliberately.** `SharedPostgres` offers two sources on the one container and they are not interchangeable. (`pooledDataSource()` currently exists in `pipeline-contract`, `templates` and `datasources`, the modules whose suites asked for it; copy the same dozen lines into another module's `SharedPostgres` when a suite there needs it, rather than leaving an unused accessor in every module.) `SharedPostgres.dataSource()` is unpooled: a new *physical* connection per `getConnection()`, so two instances give two genuinely independent sessions. `SharedPostgres.pooledDataSource()` is a four-connection Hikari pool built with the container and closed at JVM exit.

- A suite whose assertion is about **connection or transaction identity** — the concurrency races in `PipelineRepositoryIntegrationTest`, the two-session auth suites (`LocalAuthServiceTest`, `AuthRepositoriesIntegrationTest`, `LocalAdminSeederTest`, `BootstrapActorProvisioningIntegrationTest`) — **must** stay on the unpooled source. A pool may hand both callers the same connection and serialise statements that were meant to race, which turns the guard green without testing anything.
- Every other suite should take the pooled source: an unpooled fixture pays a TCP connect plus a Postgres authentication handshake for *every statement*, which is the whole cost of a fixture-heavy suite (round 060 measured one 602-insert fixture at 19.2 s unpooled, 1.16 s pooled).

### 9.1a Shared application contexts in the integration suite

`tests/integration-tests` retains at most one cached Spring `ApplicationContext` per worker JVM (`spring.test.context.cache.maxSize=1`, #934) and recycles each worker after 64 classes (`forkEvery=64`). Spring keys its context cache on `@DynamicPropertySource` `Set<Method>`, so classes that declare their own `@DynamicPropertySource` never share a context even with identical property values. Instead, shareable integration classes inherit from the 5-tier hierarchy in `SharedIntegrationContexts.kt` (#1259):

- **Tier 1 (`SharedIntegrationContextBase`)**: carries `@SpringBootTest(RANDOM_PORT)` alone.
- **Tier 2 (the three canonical dynamic roots)**: `SharedTwoProviderOidcE2eBase` (`google` + `microsoft`), `SharedOneProviderOidcE2eBase` (`google`), and `SharedLocalAuthE2eBase` (local auth, no OIDC providers). Each declares the single `@DynamicPropertySource` for its auth family using `SharedE2e` containers and per-JVM random `SharedApp` secrets (`jwtSecret`, `encryptionKey`, `oidc`), and puts scalar defaults in `@TestPropertySource`.
- **Tier 3 (shared variant bases)**: named multi-class `@TestPropertySource` variants (`SharedOneProviderNoSchedulerE2eBase`, `SharedLocalAuthHighRateLimitE2eBase`, `SharedLocalAuthMutationsKeyBudgetE2eBase`, `SharedLocalAuthMutationsE2eBase`, `SharedTwoProviderHighRateLimitE2eBase`, `SharedTwoProviderMemberDatasourcesE2eBase`) and the `EndUserStreamCapE2eBase` helper.
- **Tier 4 (concrete shared tests)**: extend a Tier-2 root or Tier-3 variant base and declare **no** `@SpringBootTest`, `@DynamicPropertySource`, `@Import`, `@ActiveProfiles` or `@Mockito*Bean`. Concrete classes on a Tier-3 multi-class variant base declare no `@TestPropertySource`; singletons needing custom scalar overrides extend their Tier-2 root (or `EndUserStreamCapE2eBase`) and declare `@TestPropertySource(properties = ...)` on the concrete class.
- **Tier 5 (allowlisted dedicated contexts)**: concrete `@SpringBootTest` suites that own private containers, scratch metadata DBs, HTTP/SMTP stubs, `@Import` test configurations, `@MockitoSpyBean` overrides, boot-time `LocalAdminSeeder` credentials, temp bootstrap files, per-class managed-lake buckets or non-`RANDOM_PORT` web environments stay outside `SharedIntegrationContextBase` and are listed with their owned-resource reason in `IntegrationContextSharingGuardTest.DEDICATED_CONTEXT_ALLOWLIST`.

**Scheduler default and joining a base:** the scheduler is off (API mode) in every shared context by the module default (`tests/integration-tests/src/test/resources/config/application.properties`). A new integration class joins its auth family's Tier-2 root (`SharedTwoProviderOidcE2eBase`, `SharedOneProviderOidcE2eBase`, or `SharedLocalAuthE2eBase`) unless it needs a scalar property the root does not carry — it needs **no** variant base to keep the scheduler off. A class that needs live scheduler dispatch declares `datapipelines.scheduler.enabled=true` via `@TestPropertySource` on its own concrete class and runs as a singleton.

**State synchronization and scheduling:** `IntegrationSpringTraceListener` clears cross-class in-memory caches (`AuthCache`, `LoginRateLimitFilter`, `EndpointKeyBudgetFilter`, `DatasourceMetadataCache`, `LakeIntrospectionCache`, `PromotionTargetClient`) and reconciles/reaps datasource pools (`reconcilePools()`, `reapRetiredPools()`) once per shared class and after every `E2eClean` truncation. `balanceIntegrationTestForks` (`buildSrc`) and `SharedContextClassOrderer` keep shared-context groups contiguous within each worker JVM and 64-class batch, running clean members before any `@DirtiesContext(AFTER_CLASS)` member. `IntegrationContextSharingGuardTest` enforces the 5-tier ownership rules on every build. The class-boundary trace also checks the shared database's login directory and fails the class that leaves it mismatched or not ready (`[DIRECTORY-BOUNDARY]`).

### 9.2 Reusing test containers across runs (opt-in, OFF by default)

The shared containers declare `withReuse(true)`. This is a **no-op** unless you opt in per machine by adding to `~/.testcontainers.properties`:

```properties
testcontainers.reuse.enable=true
```

With the opt-in, the containers survive Gradle runs, saving their cold starts (Postgres ~4 s; MySQL ~8 s; the auth module's Keycloak ~20 s). The shared objects drop and recreate their database (FLUSHALL Redis, delete every bucket) at first touch of every run, so a reused container behaves exactly like a fresh one — yesterday's rows cannot leak into today's assertions.

**Never enable it on a box running parallel lanes.** Reuse keys a container by its configuration hash, so two worktrees running the same module land on ONE container — and each JVM's first touch drops every database on it, mid-run for the other lane. The opt-in is for a single-lane laptop only.

The one trap: a container left wedged by a **killed** run (Ryuk never reaped it) keeps its old database reset working but may hold stale ports or state. When in doubt, remove it and let the next run start clean:

```bash
docker ps --filter 'name=datapipelines_'   # reuse-enabled containers carry their config hash
docker rm <container>
```

CI never sets the opt-in, so CI behaviour is unchanged.

### 9.2a Test container images: pinned by digest, checked against the registry, never trusted from the cache

Every image the tests start (`postgres`, `redis`, `mysql`, MSSQL, Keycloak, GreenMail, the S3
server for the lake suites) is pinned to an exact tag or digest in the test source that declares
it. Two incidents set the rules (MISTAKES.md, "Green on the Laptop"): on 2026-09-11 MinIO withdrew
a tag from Docker Hub, and on 2026-09-24 MinIO removed EVERY tag from `quay.io/minio/minio` and its
binary downloads (HTTP 410). Both times every local gate stayed green for days because the laptop
had the image cached, while CI failed on every push.

- **The S3 server is `cgr.dev/chainguard/minio`, pinned by digest.** Chainguard rebuilds MinIO
  from source and publishes it under `latest` only (its free tier carries no version tags since
  2023-08-16), so the pin is the digest (`cgr.dev/chainguard/minio@sha256:…`) recorded in `SharedE2e.kt` and
  `LakeConnectivityIntegrationTest.kt` beside the MinIO release it contained when pinned. The image
  runs as a non-root user; the suites' `server /data` command and `/minio/health/ready` wait work
  unchanged (proven 2026-09-24 on `RELEASE.2026-09-22T19-25-18Z`). MinIO is AGPL-3.0; the image is
  used unmodified, in tests only. Digest pins are durable by Chainguard's stated policy ("We don't
  delete images, so old digests will continue to work"; "images pulled by digest … will be
  available without logging in, but will not receive any updates" — chainguard.dev, read
  2026-09-24), which is why a digest and not a mirror is enough here; the guard below is the
  backstop should that policy ever change.
- **The MSSQL server is `mcr.microsoft.com/mssql/server`, pinned by digest (#229).** The
  `2022-latest` tag is a moving target: between 2026-08-20 and 2026-09-25 Microsoft repointed
  it at a different build (`docker manifest inspect`, read 2026-09-25). The suite pins the
  build it has proven on (`16.0.4275.2`, `sha256:97b44885…`) in
  `MssqlConnectivityIntegrationTest.kt` beside the date it was cached. To move the pin:
  `docker pull mcr.microsoft.com/mssql/server:2022-latest`, read the new RepoDigest, run
  `MssqlConnectivityIntegrationTest` and `DialectConnectivityIntegrationTest` against it, and
  land that as its own gated commit. The same suite streams the container's stdout/stderr
  into the test's stderr (a `withLogConsumer`), so a container that dies during startup
  leaves its own errorlog in the JUnit XML — that is how the #229 reds were diagnosed: NOT
  "the listener answered before the engine was ready", but `sqlservr` aborting with the
  fatal error `Unable to create a new asynchronous I/O context. Please increase sysctl
  fs.aio-max-nr` (errno 11, EAGAIN): the gate shape (six test forks booting containers over
  a busy box) transiently exhausts the HOST's AIO context pool, and the engine dies. The
  suite relaunches once on that signature after the pool drains; the durable fix is the
  host's — raise the ceiling (e.g. `sysctl -w fs.aio-max-nr=1048576`, persisted in
  `/etc/sysctl.d/`, a root action), which the 65536 default does not cover a loaded
  multi-container box. CI must carry the same ceiling or the same red can surface there.
- **`./scripts/verify-image-pins.sh` is the guard.** It greps every pin out of the test trees —
  tag pins (`registry/repo:tag`) and digest pins (`registry/repo@sha256:…`, seen since #229;
  the MinIO digests were invisible to the tag-only grep) — and asks each registry for the
  manifest with `docker manifest inspect`, which never reads the local image store. CI runs it
  before the gate's build and before the integration tests, so a withdrawn image fails in
  seconds with the pin named, instead of two minutes per suite into a pull timeout. Run it by
  hand before a dependency review. It exits 2 when its grep finds nothing (a broken grep must
  never read as "all fine").
- **When the guard goes red on the S3 pin:** pull `cgr.dev/chainguard/minio:latest`, read
  `docker image inspect … --format '{{index .RepoDigests 0}}'` and `minio --version`, move both
  pins to the new digest, run `LakeConnectivityIntegrationTest`, `LakeMinioE2eTest` and
  `TaxiVsRideshareFourEngineE2eTest` against it, and land that as its own gated commit. A
  community fallback exists (`alpine/minio:RELEASE.2025-10-15T17-29-55Z`, built from source, last
  updated 2025-10-25 — unmaintained since) if Chainguard ever stops publishing; the last quay.io
  build is also kept as a tarball outside the repo on the orchestrator's box
  (`~/image-cache/minio-RELEASE.2025-09-07T16-13-09Z.tar.gz`, sha256 in the file beside it).

### 9.3 Verifying order independence (shuffled method order)

Suites sharing a container must not depend on test-method order. To verify a module under shuffled ordering (two different seeds, both must be green):

```bash
./gradlew :modules:templates:test \
  -Pjunit.jupiter.testmethod.order.default=org.junit.jupiter.api.MethodOrderer\$Random \
  -Pjunit.jupiter.execution.order.random.seed=202 --rerun-tasks
```

The ordering properties are forwarded to the test JVM by the common conventions plugin; without them, JUnit's deterministic default ordering applies.

### 9.4 The full gate, and how to read it

The gate is two commands and a recount, **in this order**:

```bash
# 1. LINT FIRST — ~90 s, and it is where most rounds actually fail.
./gradlew ktlintCheck detekt --rerun-tasks

# 2. Then the build. --continue so ONE red task does not hide the other nine.
./gradlew clean build ktlintCheck detekt editorJsTest --rerun-tasks --continue

# 3. The verdict. Never the exit code — always the XML.
./scripts/test-recount.sh
```

**Why lint first.** Gradle stops a failing task's dependents, so a ktlint violation in one module
means the tests after it never ran — and the 20-minute build you were waiting on ends having told
you about a missing newline. Ninety seconds up front turns that into ninety seconds. The same
reason gives the standing rule after any lint fix: re-run `ktlintCheck detekt --rerun-tasks` for
the **whole tree**, because the first run stopped at the first red task and never reached the
later ones.

**Why `--continue`.** Without it the build reports the first failure and abandons the rest, so a
round's report says "one thing is broken" when three are. With it every task gets to fail on its
own terms and the recount sees every module's results.

**Why the recount and not the exit code.** A `--continue` build exits non-zero for a lint task
while every test passed; a pipe reports the pipe's last stage; a backgrounded `…; echo $?` reports
the *shell's* last command. `scripts/test-recount.sh` reads the JUnit XML both trees wrote —
`modules/*/` **and** `tests/*/` — plus flat `TEST-*.xml`, browser artifact `test-results/` and
module-only gate artifact `*/build/test-results/` trees — and prints
`files/tests/failures/errors/skipped/unreadable`. The module-only shape is read only when the
root has neither `modules/` nor `tests/`, keeping the repository's separate buildSrc guards out.
It exits 0 regardless of
the counts, 2 for a root that is not a directory, and 3 when no result XML is found. It is committed
rather than retyped so two lanes' numbers are comparable; a modules-only glob under-reported the
total for four consecutive rounds before it existed. A test JVM that HotSpot's own handler kills (the
worker ends with `exit value 134`) leaves its error report in that module's
`build/hs_err/hs_err_pid<pid>.log` (#685), which CI's `gate-reports` artifact keeps; an unhandled SIGSEGV
(`exit value 139`) may leave no report — #685 traced the observed loss to a stray guard page in a
thread stack reused after a GraalJS isolate thread, so every test JVM starts with glibc's stack cache off
(`GLIBC_TUNABLES=glibc.pthread.stack_cache_size=0`, `ThreadStackReuseTest`; see the
[GNU libc tunable documentation](https://sourceware.org/glibc/manual/2.35/html_node/POSIX-Thread-Tunables.html)).

**What the scripts print for a crashed test JVM (#773).** A failed `scripts/gate.sh` step and a
failed `scripts/pregate.sh` stage both call one helper, `gate_crash_explain` in
`scripts/lib/gate-stages.sh`. When the step's log carries `finished with non-zero exit value N`, it
prints `a test worker CRASHED (exit value N) — not a test failure`, then each report under
`modules/*/build/hs_err/` or `tests/*/build/hs_err/` that is not older than the step's own start
marker — the gate's `.gate-logs/<step>.log.started`, the pre-gate's
`.pregate-logs/runs/<run-id>/stage-<id>.start` — as three lines: `crash report  module=<module>
path=<path>`, the report's signal line (`#  SIGSEGV (0xb) …` or `#  Internal Error …`) and the line
after `# Problematic frame:`. An mtime equal to the marker's counts: two files written within one
coarse clock tick share an mtime, so `find -newer` would miss the report. Those lines are all
the helper reads out of a report, each reduced to printable ASCII and cut at 240 characters. The
rest of the report, which includes the JVM's environment variables, is never printed; open the
file for it. With no report, it says why: exit 139 is an unhandled SIGSEGV, which leaves none;
exit 134 is HotSpot's own abort, which writes one under `build/hs_err` only in a module that
applies the conventions' `-XX:ErrorFile` (anywhere else, in the JVM's working directory). Older
reports are counted (`older reports exist, not from this step: N`), never attributed or deleted.
The pre-gate also keeps the lines in `stage-<id>.crash-reports.txt` beside the run's manifest.

**One recount over a CI run (#669, #1308).** The gate, browser, and integration results span
seven artifacts: `gate-reports` (every test task of the gate job), `browser-reports-1` …
`browser-reports-3` (one per browser shard), and `integration-reports-1` …
`integration-reports-3` (one per integration shard). Download each into its OWN directory.
`gh run download` preserves the artifact's member paths under `-D`: the gate's upload paths
share `modules/`, so its XML lands under `app/build/test-results/` and its sibling module
directories; the browser paths share that module's build directory, so its XML lands under
`test-results/test/`; each integration shard uploads `published-shard-results/TEST-*.xml` from
one parent directory, so `gh run download` extracts flat `TEST-*.xml` directly at
`$D/integration-$i/TEST-*.xml`. The recount reads all three artifact shapes natively. Pass
every root to one recount, which prints ONE line over all of them:

```bash
(
  D=$(mktemp -d) || exit
  R=<run-id>
  gh run download "$R" -n gate-reports -D "$D/gate" || exit
  for i in 1 2 3; do
    gh run download "$R" -n "browser-reports-$i" -D "$D/browser-$i" || exit
    gh run download "$R" -n "integration-reports-$i" -D "$D/integration-$i" || exit
  done
  ./scripts/test-recount.sh \
    "$D/gate" \
    "$D/browser-1" "$D/browser-2" "$D/browser-3" \
    "$D/integration-1" "$D/integration-2" "$D/integration-3" || exit
  ./scripts/test-recount.sh "$D/browser-1" "$D/browser-2" "$D/browser-3"             # the browser suite alone
  ./scripts/test-recount.sh "$D/integration-1" "$D/integration-2" "$D/integration-3" # the integration suite alone
)
```

Read every exit: a missing root is exit 2, a root with no XML exit 3, and a real class's
`TEST-*.xml` under two roots (or one physical `TEST-_InterruptedIntegrationShard.xml` root passed
twice) exit 4 with each named — a class counted twice, nothing summed. Distinct interrupted
integration legs each publish their own synthetic `TEST-_InterruptedIntegrationShard.xml`
diagnostic, and the recount sums them all, one error case per interrupted leg. The invariant the
lander checks: each sharded suite's `files=` equals its module's `*Test.kt` count at that SHA
(`find tests/browser-tests/src/test/kotlin -name '*Test.kt' | wc -l`, 153 on 2026-11-13;
`find tests/integration-tests/src/test/kotlin -name '*Test.kt' | wc -l`, 212 on 2026-12-15), the
equality `verifyTestsExecuted` enforced when each suite ran unsharded, and `tests=` equals the
previous unsharded total plus the cases the batch added. For green integration runs, also confirm
no `$D/integration-$i/TEST-_InterruptedIntegrationShard.xml` sentinel and zero `partial="true"`
attributes appear across `$D/integration-*/TEST-*.xml`. The browser legs are 1..`BROWSER_SHARDS`
(`buildSrc/src/main/kotlin/BrowserShards.kt`) and the integration legs are
1..`INTEGRATION_SHARDS` (`buildSrc/src/main/kotlin/IntegrationShards.kt`); if either constant
changes, so does the loop. A browser leg's `browser-reports-<i>` also carries the #698
site-section captures (`reports/site-section-alignment/`), which the recount's globs never match.
Each browser leg is its own runner, so its own Postgres (#933): `BrowserSuite.checkConnectionBudget`
prints the shared server's client count once per class and fails a class above 340 — on the first
run, read each leg's highest printed count against 340.

**The breach suite is a task of its own (#289).** `JsonataBreachTest` and, since #8,
`JavaScriptBreachTest` (with `JavaScriptMeasurementsTest`, the JavaScript engine's costs) live in
`modules/scripting/src/test/breach` and run ALONE in `:modules:scripting:breachSuite`, a 512m test
JVM of its own, never inside the module's `test` (which runs at the conventions' `dp.test.heap`).
It hangs off `check`, so the gate's two `build` stages and CI's build step run it with no stage
of their own; a filtered `:modules:scripting:test` no longer touches it, and
`./gradlew :modules:scripting:breachSuite` regenerates `build/reports/jsonata-breach.md` and
`javascript-breach.md` (the tables dag-executor.md pastes) and `javascript-measurements.md`. Its results land in `build/test-results/breachSuite/` — the
recount's `test-results/**` glob counts them; `verifyBreachSuiteExecuted` is its zero-test
guard. A red there reads one of two ways, both named in the XML and the report: a prediction
that no longer holds (reconcile the doc), or a `SKIPPED` row — the case could not start with the
headroom the calibration needs, an environment verdict to re-run, not a bound. Before either
corpus starts, the harness instantiates the post-bomb exception and row classes and exercises
the report writer once per JVM, preventing their first class initialisation under heap pressure.
The classification and bookkeeping guard records direct `OutOfMemoryError` and
`ExceptionInInitializerError` / `NoClassDefFoundError` whose cause chain contains one as UNBOUNDED
after waiting for headroom; unrelated linkage errors propagate. An OOM inside JUnit itself
remains outside this guard and can still kill the worker.

**Focused iteration with existing tasks.** Run the exact module-qualified test task and
class (or `Class.method`) while editing. For example, this existing auth guard can run alone:

```bash
(
  source scripts/lib/verification-lock.sh
  verification::lock focused-auth "$PWD" || exit $?
  ./gradlew :modules:auth:test \
    --tests co.datapipelines.auth.ScopeMatrixSpecDriftTest \
    -x :modules:auth:verifyTestsExecuted --rerun-tasks \
    --no-parallel --max-workers=1 -Pdp.test.forks=1 -Pdp.test.forks.e2e=1 9>&-
)
# Read the command's exit, then recount this task's XML explicitly.
python3 - <<'PYXML'
from pathlib import Path
from xml.etree import ElementTree as ET

files = sorted(Path("modules/auth/build/test-results/test").glob("*.xml"))
assert files, "no selected-task XML"
suites = [ET.parse(path).getroot() for path in files]
counts = {key: sum(int(suite.get(key, "0")) for suite in suites)
          for key in ("tests", "failures", "errors", "skipped")}
print(f"files={len(files)}", counts)
assert counts["tests"] > 0 and counts["failures"] == counts["errors"] == 0
PYXML
```

Use the shared cache root and coordinate the heavy-work slot before direct Gradle work;
a busy lock exits 75, so wait for scheduling instead of bypassing it. For an existing browser
test, substitute its exact class and `:tests:browser-tests:test` task and exclusion, and add
`-Pdp.browser.ciPatience=true` when reproducing gate action patience. Keep the selected XML
and task log together; an XML file left by a previous run cannot establish this run's result.
A focused result is iteration evidence. In a review-first lane, submit the committed tip with its
focused checks and lint, then run the complete pre-gate on the source-approved tip before merging.
An older gate-first lane keeps its recorded handback order. Under the develop workflow, the final
gate runs on the integrated commit, including the full browser suite locally. A passing commit goes
to `origin/develop` for CI. The owner promotes a release to `main`. During migration, existing lanes
can finish under their saved `next` policy.

**`verifyTestsExecuted` and filtered runs.** The zero-test guard compares result files with
all of a module's `*Test.kt` sources. Exclude that module's exact `verifyTestsExecuted` task
for `--tests` iteration and filtered pregate stages, as above. Gradle's refusal when a filter
discovers no tests stays enabled. Unfiltered module checks and Gate A keep the guard.

**The pre-gate (before the first full gate).** `./scripts/pregate.sh [base]` (default: the local
`main` when it exists, else `origin/main` — lanes are cut from local `main`, which runs ahead of
`origin/main` while a batch waits for CI, so an `origin/main` base would plan that whole batch
too, #757) runs, in a few minutes, exactly what a targeted test run cannot see and the full
gate keeps finding two or three runs late: (0) when the diff (committed, staged, unstaged or
untracked) changes a `gradle.lockfile`, `gradle/libs.versions.toml` or
`gradle/verification-metadata.xml`, Gate A's dependency scan, `scripts/vuln-scan.sh` (§10.2), before
any Gradle stage, with the gate's exit contract: `0` PASS; `1` FAIL, known vulnerabilities, the OSV
table in the run directory's `0-deps-scan.log`; `200` skipped `reason=offline` — fail-soft by design
as in the gate, printed as `!! SKIPPED — offline (… NOT a clean result …)` with the scanner's WARNING
lines, and the outcome is unaffected; any other exit FAIL, no verdict, never a pass. The stage calls
`https://api.osv.dev/`, and when the machine's scanner cache holds no osv-scanner yet it first downloads
the pinned release from `github.com/google/osv-scanner/releases`. It scans the lockfiles git tracks, so
a new lockfile not yet added to git triggers the stage without being scanned. With none of those
files changed, the stage is skipped and says so (`0 deps-scan skipped — no dependency file changed`,
manifest `reason=no-dependency-change`); `--plan` prints the decision (`deps-scan: run — <files>` or
`deps-scan: skip — …`); (1) `ktlintCheck detekt` plus the four root audits
(`composeEnvAudit`,
`composeArgvSecretsAudit`, `verifyModuleDependencies`, `verifyVerificationMetadataDocs` — they hang
off every module's `check`, so the gate's `build` reaches them before any test); (2) `check` of
every module the diff touched — its **unfiltered** `test` (so `verifyTestsExecuted` stays
meaningful), every other test task it carries (scripting's `breachSuite`, web's `editorJsTest`) and
its coverage floor (`koverVerify`), each floor printed as a number beside it (2026-09-28's landing
failed two gates on floors no pregate had run, #297); `editorJsTest` runs one `node --test` process
per test file, each bounded by `EDITOR_JS_FILE_BOUND_SECONDS` (1065 s; see the constant's KDoc) and captured to
`build/editor-js-test/<file>.tap`, so a hung or short-counted file is named in the build log with
its TAP trace beside it (#508); (2b) for the two `tests/*` modules the
changed test classes, focused — where the changed file is not itself a runnable test class (an
abstract base, an interface, an object, a helper), its real runnable consumers run, found through
intermediate bases; when consumers cannot be established — an orphan helper, a deleted or renamed
file, a changed test resource or build file — coverage is **DEFERRED**: the integration module's
to Gate A and CI, the browser module's to CI's `browser` job on `next` only (the gate excludes the browser suite, §9.0).
The selection uses declared class names, never file names. An ambiguous declaration is also
deferred. A change to `templates/layouts/*.html` adds `JarSmokeE2eTest`, `LocalLoginE2eTest` and
`WriteSurfaceStampingE2eTest` to the integration selection to exercise shell rendering and the deferred CSRF cookie.
At most **five exact classes per test module** run; larger selections (including a
shared base affecting most browser classes) are deferred in their entirety, never truncated.
Pregate cannot emit an unfiltered `tests/*:test` task. Deferred modules appear in the console,
the run manifest and the verdict's `deferred=` field; a pregate PASS does not claim those tests
ran. Full browser/integration coverage belongs to CI on `next` — its `browser` and `integration` jobs (and on `main` after the fast-forward).
`./scripts/pregate.sh --self-test` checks the selector, resource limits, evidence and overlap
refusal using isolated fixtures and a refusing Gradle stand-in, including a fixture whose local
`main` is ahead of `origin/main` (a bare run plans only the lane's diff) and one with no local
`main` (the default falls back to `origin/main`); (3) the
cross-cutting guard classes still needed after stage 2, filtered, with the zero-test guard skipped for those modules — the
spec-drift tests, the route and read floors, the coverage scans, the page-count and keyword pins,
the served-manual guards, the config-key drift tests (the list is `GUARDS` in
`scripts/pregate-plan-lib.sh`; a test class that reads beyond its own module — the whole tree, the
docs, the deploy files or another module — is registered there in the same commit, or carries one
line in `scripts/pregate-guard-exemptions.txt`: `own-module` when it reaches the root only to read
its own module, `waived-for-cost` when it starts a container or an application context or takes over
120 s alone (the owner's ruling of 2026-11-14; the merge gate and CI still run it).
`PregateGuardInventoryTest`, itself in `GUARDS`, fails naming every class that is neither). Iterate on its output,
then deliver the lane for the lander's gate. It is not the gate: its exit code decides nothing
about a merge. Every run appends its verdict line — `PRE-GATE PASS|FAIL`, the base, the merge-base, HEAD, the UTC time,
the six stage exits (`scan=` for stage 0, between `at=` and `lint=`; a stage skipped for no
dependency change reads `scan=0`, and `scan=200` reads "scan not done here"), `snap`, `prune`,
deferred work, elapsed time and the run id — to
`.pregate-logs/0-verdict.log`, which is where the lander reads a delivered lane's verdict (the terminal is the only other place it is printed).
Measured need (five lanes, 2026-09-19 to 21): 0–3 extra full gates each, all on lint,
cross-cutting guards or foreign fixtures. This script passes `-Pdp.browser.ciPatience=true` to
every Gradle invocation (#438), so the browser classes inside a pre-gate wait CI's 90 s per action
while a plain `./gradlew :tests:browser-tests:test` keeps 30 s (`scripts/gate.sh` passed it too
until the browser suite left the gate, owner ruling 2026-10-09).

**The pre-gate reads and writes Gradle's local build cache; Gate A and CI never do (#480).**
Every pregate Gradle invocation passes `--build-cache` (`PG_COMMON` in
`scripts/pregate-plan-lib.sh`), so a fresh lane worktree's first pregate takes compile and detekt
outputs from any earlier build on this box with identical inputs instead of recompiling the whole
tree and re-running detekt on every module. What may come `FROM-CACHE`: Kotlin/Java compilation
and `detekt`. What never does: ktlint's `BaseKtLintCheckTask` workers (`runKtlintCheckOver*`) — a worker's stored output is the
last incremental execution's, not a function of its inputs, so a cache hit can name another
checkout's files (#689) — plus every `Test` task (the touched
modules' `test`, `breachSuite`, the stage-3 guards, the focused `tests/*` classes), every Kover
task (the XML/HTML/binary reports and the floor verdict behind `koverVerify`) and
`verifyTestsExecuted` — `CommonConventionsPlugin` sets `cacheIf { false }` on each — and the
ad-hoc and `Exec` tasks (`editorJsTest`, the four root audits, `processResources`), which Gradle
never caches in the first place. `CommonConventionsPluginTest` proves the guard with a probe built
twice around a `clean` (the compile task `FROM_CACHE`, the test and Kover tasks executed both
times). `KtlintCacheBoundaryTest` proves the ktlint boundary (#689) with two probes sharing one
cache: after the first probe lints a violating tree and deletes the file, the second probe's lint
task executes, passes, and carries no path from the first. The separate `GenerateReportsTask`
remains cacheable by the contents of `discoveredErrors`; it does not inherit the worker's
cache exemption. Gradle's up-to-date checks and the worker's in-checkout incrementality still
apply. A removed source forces a full lint of its source set (#703): the lazy, sorted relative
source-path input `ktlintSourceInventory` changes, so Gradle discards incremental history and
the worker rewrites its findings. Content-only edits remain incremental; unchanged inputs stay
up-to-date. Why tests stay out, for two independent reasons: a test verdict must come from this run, and a cached `:test` line is not fresh evidence,
so stage 3 would keep every guard (`pgres::guards_covered`). The cache is the pre-gate's alone:
`scripts/gate.sh` runs `clean` and then `build`, and with the cache on that build would be
served from the cache and stop proving the tree compiles, so neither `gate.sh`, CI's workflows
nor `gradle.properties` may enable it — `pregate.sh --self-test` fails if any of them carries
`--build-cache` or `org.gradle.caching`. Do not pass `--build-cache` through `GATE_GRADLE_ARGS`,
and do not set `org.gradle.caching` in `~/.gradle/gradle.properties`: the self-test cannot see
either, and both would make Gate A warm. Any change under `buildSrc/` changes every task's
implementation hash, so the first pregate after such a change misses the cache once. Location,
cleanup and clearing: §9.5.

**Every test task tracks the repository tree (#718).** Gradle knows a `Test` task's classpath, not
the files its tests open: the spec-drift and source-scan guards find the repo root by walking up to
`settings.gradle.kts` and read docs, the Helm chart, compose and env files, scripts, the
`Dockerfile`, the version catalog, the plugin mirror, other modules' sources as text, and in two
scanners every tracked file. Until #718 a docs-, chart-, script- or comment-only change left those
tasks `UP-TO-DATE` and the previous run's XML stood in for this run's verdict (#712 saw a planted
chart mutation stay green until it forced `--rerun`). `CommonConventionsPlugin` now declares the
whole checkout as the input `repoFilesReadByTests` of every `Test` task (`RepoTestInputs`), hashed
by content under repo-relative paths: a touch alone re-runs nothing, and an edit anywhere in the
tree re-runs every test task the build invokes — by design, because the guards read it (owner
ruling 2026-10-25). The first build after this change, or after any edit, therefore executes the
pregate's stage-3 guards instead of reporting them `UP-TO-DATE`. Not inputs: what `.gitignore`
names — build output and Gradle/Kotlin state, `.claude/` (lane worktrees), IDE and tool
directories, the gate and pregate logs, the sample-data `work/` directories, and the secrets
(`deploy/secrets.env`, `.env` files, keys and keystores, `credentials.*`, `secrets.*`; the tracked
template `deploy/secrets.env.example` stays an input) — plus Git's own directory and the
lander wrapper's root `gate.log`. A secret file never enters Gradle's task history, not even
as a hash. The one thing a guard may do with such a path is assert it ABSENT (for example, a retired
secrets template): `RepoTestInputs.EXISTENCE_ONLY` lists those paths, and a second input,
`repoPathsCheckedForExistence`, carries the names of the listed paths that exist — names from a committed
list, never content — so creating or removing one re-runs every test task while editing one re-runs nothing (#728).
`RepoTestInputsTest` fails when a
`.gitignore` entry lands without its mirror in `RepoTestInputs`, and when a module or integration test
asserts an excluded literal path absent in one of the scan's recognized forms without a listing.
Runtime-built paths and other assertion forms need a manual listing. The `--rerun` #712 needed is no
longer needed for this cause; `modules/parameters` and `modules/templates` carried their own input
lists for it (049), which the convention replaced.

**Preview and failure handling (#479).** `./scripts/pregate.sh --plan [base]` shows the
base with how it was chosen — `(default:main; origin/main is N behind[, M ahead])`,
`(default:origin/main)` or `(explicit)`, also on the run's `Pre-gate base=` console line — the
resolved base, merge-base and HEAD, selected files (including staged, unstaged and untracked
edits), touched modules, exact test classes, deferred coverage, guard candidates, stage order
and intended commands. It also names files selected only by the supplied base or only by the
current local-main comparison when those sets differ. It never narrows the supplied base.
The shared planner feeds execution's argument arrays; printed commands are display records,
never evaluated as shell code. Guard omission is explicitly conditional on stage-2 evidence.
Preview does not take the lock, create evidence, prune runs or invoke Gradle. Unknown refs,
extra bases, unknown flags and incompatible modes fail before mutation.

Default execution captures a failed stage's log and XML, records its original exit and stops
scheduling. Later stages have `status=not-run exit=125` with the failure reason, so they cannot
look like successful zeroes. Mandatory evidence writes, recounts and retention failures also
refuse PASS. `--continue-on-failure [base]` attempts later stages for diagnostics and remains
FAIL after any failure. Skipped stages with no selected module, deferred tests and guards
covered by stage 2 have separate dispositions. Deferred full-suite coverage still belongs to
Gate A (integration) and CI's `browser` job on `next`; it is not a claim that pregate exercised those classes.

**Lint first (#1147).** `./scripts/pregate.sh --lint-only [base]` runs stage 1 alone: the exact command
the plan prints as `stage=1 command=` (one definition, `PG_1` plus `PG_COMMON`), over the whole tree as it
is on disk, uncommitted edits included. `--lint-fix [base]` first runs ONE Gradle call,
`<project>:ktlintFormat` for each Gradle project (`:modules:<m>`, `:tests:<t>`, `:buildSrc`) that owns a
changed `.kt` or `.kts` file, prints every file whose content it changed (and, under a second heading that is
normally empty, any of those outside the lane's changed files), then runs the same stage-1 command; the
formatter's own exit never decides the outcome. Both take the same lock as a full run (exit 75 when busy) and
run under its serial limits; neither runs stage 0, stages 2 to 4 or the temp-hygiene step. Neither creates a
run directory, prunes, or touches `0-verdict.log` or `1-lint.log`: the Gradle output goes to
`.pregate-logs/lint-only.log` (overwritten), and one line is appended to `.pregate-logs/lint-only-verdict.log`:
`LINT-ONLY PASS|FAIL base= merge-base= head= dirty= at= lint= fix= formatted= elapsed_ms=`, where `dirty` counts
the `git status --porcelain` lines when the check started and `formatted` the files the formatter changed. Each
of the two names must be absent or a plain single-link file, or the run refuses before any Gradle call. On a
failure it prints the distinct lines of the log that name a Kotlin source position (`<file>.kt:<line>:<col>`;
at most 200), or the last 24 lines when there is none. A lint-only result describes a working tree, not a
commit: it is never a lane verdict, and is never reported as one (§10.0).

Each run retains `PLAN.txt` (intended commands and selections), `COMMANDS.txt` (actual commands
and dispositions), the completed stage logs, and per-stage plus total monotonic milliseconds
in `MANIFEST.txt`; the verdict includes total elapsed time. Stage timing includes evidence
bookkeeping and guard decisions; total timing also includes work between stages. Compare
observed equivalent runs before claiming faster wall time. Retained task statuses describe
fresh, cached or missing provenance; inventories from different stages are never summed.

**Workstation lane checks.** To configure the verification runner, set the local Git option.

```bash
git config --local datapipelines.pregateRunner <executable>
```

The pre-gate passes `pregate` and its original arguments to that executable, which places the run in its
resource scope and invokes this checkout’s `scripts/pregate.sh` with `DATAPIPELINES_PREGATE_PROFILE=workstation`.
All worktrees share this local Git setting. With at least 112 GiB of available host memory, one lane
can use 12 Gradle workers, six ordinary test forks per task, and two end-to-end JVM forks per task. The web JavaScript task submits its work to Gradle so that
independent JUnit tasks can start while Node runs. The workstation runs up to four JS files at once
(`dp.test.js.forks`) and retains a process, time limit, TAP log and completeness check for each file.
Under that floor it uses the serial limits. On the wide profile, selected browser and integration tests run in the same Gradle invocation as
the touched modules. The manifest records a shared exit status and stage 2 records their combined wall time.
Each group retains its own XML under `2/` or `2b/` before the guard stage decides what remains to run. A web check that includes the fixed-port dashboard relay suite reserves both
verification slots to avoid localhost port collisions across worktrees. On the wide profile that suite runs first; its timing assertions are sensitive to JVM load. After it finishes, ordinary JavaScript files and the selected JVM tests can run together. Both JavaScript groups share one whole-suite deadline and TAP total. Lint and other lanes can share. Inspect the effective command for each stage with `--plan <base>`.

**Local resource protection (#472, #485).** By default pregate runs serial Gradle tasks with
`--no-parallel --max-workers=1 -Pdp.test.forks=1 -Pdp.test.forks.e2e=1 -Pdp.test.heap=2g`: one
test JVM at a time, so its 2g ceiling is not multiplied by forks (#1058, §9.5). Every wrapper takes a
nonblocking `flock` under `${XDG_CACHE_HOME:-~/.cache}/datapipelines/` before touching logs or
starting Gradle, and every refusal exits 75 naming each live holder's slot, kind, PID, checkout
and start time. Two slot files, `verification.slot.0` and `verification.slot.1`, admit two
ordinary holders (a focused lane run, `docsExport` under the lock) at once, in different
checkouts. Lint (`--lint-only`, `--lint-fix`) takes no slot: it conflicts only with work in its
own checkout, so it takes that checkout's `verification.lint.<key>.lock` and runs beside any gate,
pre-gate or lint in another checkout, at most 4 Gradle workers so a gate it runs beside feels
little of it; inside its checkout it is refused by, and refuses, every other holder. An exclusive holder (a gate or fixed-port relay pre-gate) takes both slots and the
pre-#485 `verification.lock`, so it is refused while any holder lives and refuses every contender
while it runs, older script copies included. A second holder for the SAME checkout is refused even
with a slot free: one `build/` and one `.pregate-logs/` per checkout. Before taking anything a
wrapper reads `MemAvailable` from `/proc/meminfo` and refuses below
`DATAPIPELINES_VERIFICATION_MEM_FLOOR_MB` (default 10240 MB: the estimate from the recorded JVM peaks rounded up to the GB (Gradle daemon 2000 MB + Kotlin daemon 3738 MB + the test JVM 4468 MB at its 2g heap; the terms are peaks from separate observations of the daemons and web test JVM; the separate 6g integration heap and container memory are outside this estimate, and the floor follows the gate's precedent of omitting a 1.5 × margin); `0` turns the floor off, a
non-integer falls back to the default with a warning). A pregate-class holder keeps its slot on
fd 9 only, which is why a hand-typed run such as the focused example above needs exactly `9>&-`
on its `./gradlew` line: an idle daemon that inherits the descriptor would hold the slot after the
wrapper exits. Use the same cache root across sessions; never remove a slot or lock file. The
kernel releases a slot when its holder exits. Standalone Gradle commands do not participate, and
older script copies only through `verification.lock`: a new wrapper refuses while an old one holds
it and a gate keeps old ones out, but an old gate or pregate does not see new pregate-class slots; update
lane copies before their next verification run and coordinate direct tests. This limits new
wrapper runs; it does not change already-running builds or host OOM policy.

**Per-stage evidence survives the run (#441).** Stage 3 may rerun guard classes FILTERED in
modules stage 2 already ran, and Gradle deletes a test task's result directory before it writes:
by the end of a pre-gate the touched modules' stage-2 XML is gone, so a post-run `test-recount.sh`
used to read only the guards and under-report the bulk of the tests. Every run now gets its own
directory, `.pregate-logs/runs/<run-id>/` (run-id = UTC stamp + short HEAD + PID), holding a
`MANIFEST.txt` (base, merge-base, HEAD, timestamp, each stage's executed/skipped status and its
original exit) and one `<stage>/` mirror of that stage's XML (`2/modules/<m>/build/test-results/…`,
`2b/tests/<m>/…`, `3/modules|tests/…`, and `2|3/buildSrc/build/test-results/test/…`). buildSrc's
tests that read the repository run in every stage 3 (`:buildSrc:test --tests <class>…`, the
`:buildSrc` row of the registry, #1004); a diff that touches `buildSrc/`, `gradle/libs.versions.toml`
or `gradle/verification-metadata.xml` runs the whole buildSrc test task unfiltered in stage 2, and
stage 3 then skips the classes that run covered. Each test-producing stage is snapshotted immediately after
it returns — before the next stage can overwrite it, and even when the stage failed, because the
failing XML is the evidence. `2b` snapshots only the modules its own invocation actually ran.
Other task directories copied from those modules retain explicit provenance, including
missing-status annotations. Read one stage at a time; `--with-buildsrc` says the root is a stage
snapshot, so its `buildSrc/` mirror is counted beside the modules (without it, a stage that also
holds `modules/` or `tests/` trees leaves buildSrc's XML out of the count):

```bash
./scripts/test-recount.sh --with-buildsrc .pregate-logs/runs/<run-id>/2   # that stage's inventory only
./scripts/test-recount.sh --with-buildsrc .pregate-logs/runs/<run-id>/3
```

**Covered guards (#479, exact provenance #468).** Stage 3 omits a product module's guards
only when this invocation's successful unfiltered stage 2 retained sufficient XML for every
one of those classes and exactly one fresh `> Task :modules:<module>:test` status line.
`testClasses` does not match `test`; cached, missing or ambiguous status, missing/malformed
XML, inconsistent guard case counts, failed or skipped guard cases, a failed stage 2, and stage-2b filtered tests keep guards
scheduled. `GUARD-COVERAGE.txt` names the omitted classes, covering stage and relative evidence
path. All remaining module guards run. If all guard candidates are covered, stage 3 records
`status=covered` without launching an empty Gradle command. No cross-run reuse is enabled.

The stages are never summed: a guard class may legitimately run in stage 2 and in stage 3, so each
root's counts stand alone and there is no "unique tests" total across stages. Each stage dir also
carries `PROVENANCE.txt`, the stage log's test-task status lines: a task Gradle marked `UP-TO-DATE`
or `FROM-CACHE` means the copied XML is a previous execution's — neither that status nor a copied
XML file alone proves a fresh run. The same file names the gap rather than leaving it silent: for
every copied task directory with no exact `> Task :…` line in the stage log it emits
`# NO-STATUS-LINE <repo-relative-task-directory>` (a missing log annotates every copied directory,
and similarly-prefixed task names such as `test` and `testExtra` stay distinct), while the status
lines themselves are preserved. A copy, provenance or manifest write failure refuses a PASS
(`snap=1` in the verdict line, beside the unchanged six stage exits) even when every Gradle stage
exited 0; it never turns a Gradle failure into success. A stage that ran but produced no XML is
recorded (`files=0`): the recount searches `modules/*/build/test-results/**/*.xml`,
`tests/*/build/test-results/**/*.xml`, and `TEST-*.xml` directly at the root, and exits 3 when
these shapes find no XML. The capture accepts exit 3 and retains the recount's counts and
diagnostic in the stage's `RECOUNT.log`; every other nonzero recount exit refuses a PASS.
Malformed XML or non-integer counts are preserved and named by the recount (`unreadable=`), and a
skipped stage is recorded as skipped rather than counted as an empty pass. `./scripts/pregate.sh
--self-test` drives the real orchestration over isolated fixtures with a recording, refusing Gradle
stand-in and asserts per-stage counts and paths, a failing stage's retained XML, the NO-STATUS-LINE
annotations, and that a second invocation cannot reuse the previous run's results.

**Run snapshots are retained, not accumulated (#447).** Each run leaves a directory under
`.pregate-logs/runs/`; once per invocation, after this run's own directory exists, `scripts/pregate.sh`
keeps the newest `PREGATE_KEEP_RUNS` (default 10, a positive decimal integer) and deletes only the
older, over-bound candidates. Ordering is deterministic `LC_ALL=C` byte order of the run id — its
UTC-stamp prefix makes that chronological and collision suffixes keep ids unique — and the newest N
include the current run. Only immediate, non-symlink children of `.pregate-logs/runs` whose name
matches the run-id grammar `scripts/pregate.sh` emits, and whose canonical path stays under that runs
root, are ever deleted; unrelated directories and files, a symlinked runs root, and a symlinked
candidate are left alone. The current run and any run whose embedded PID is still alive are never
deleted, so a checkout with concurrent invocations may briefly hold more than N — the explicit cost
of not deleting active evidence. An invalid `PREGATE_KEEP_RUNS` fails before any deletion, and a
refused prune is carried into the verdict as `prune=1`, refusing a PASS exactly as `snap=1` does;
failure-run snapshots are retained under the same policy.

**A tooling crash is neither green nor red.** An OOM-killed daemon, `Could not write XML test
results` (two builds sharing one `build/`), a corrupted result store — re-run before drawing any
conclusion. `scripts/gate.sh` classifies these for you and is the scripted form of all of the
above. A word such as `EOFException` that a test prints is a test failure when a fresh failed
JUnit XML of that step carries it; with no such XML the log is still classified as a crash. Known
lines are left out of that read: a line that `GATE_CRASH_IGNORED_LINES` in
`scripts/lib/gate-stages.sh` matches whole, from its first character to its last, counts as no
crash word at all, with or without a result file. Today the list holds one line, the script
sandbox's retained-size thread refusing at its bounded heap (`Exception in thread "Sandbox [n]
Retained Size Computation Thread-n" java.lang.OutOfMemoryError: …`), which the breach suite
prints in passing runs too; every other line that carries a crash word still counts. That read is
whole or not at all: when any part of it fails, the step is classified on the raw log with nothing
left out, and the gate stores, with each failed step's class, how many known lines that verdict
left out, which is the number the summary prints. Under each failed step the summary shows the crash
word from a counted line and says how many known lines it left out. A new entry needs the line read
from a kept log and a case in `scripts/pregate-safety-test.sh`. The gate decides all this right
after each Gradle invocation, because the next one rewrites the result files.

### 9.5 Sizing the build for your machine

The gate's wall time is decided by three knobs and one budget. All three live in
`gradle.properties` (repo defaults, sized for the 96-thread dev box) and can be overridden per
machine in `~/.gradle/gradle.properties` or per run with `-P`. CI is the worked example: every
job in `.github/workflows/ci.yml` first writes that file for GitHub's 2-vCPU runner (workers 2,
no forks, 2 GB daemons) — at the repo defaults the runner is oversubscribed and load-sensitive
UI assertions lose their race. One gate step stands outside these knobs entirely:
`./scripts/helm-check.sh`, the pinned-helm lint and render of the reference Helm chart
(deployment.md §6.4), runs before the build.

| Knob | Default | What it buys | What it costs |
|---|---|---|---|
| `org.gradle.workers.max` (or `--max-workers=N`) | 6 | tasks running at once across modules — compile, lint and test tasks overlap | one JVM per running test task; Docker load when several are integration modules |
| `dp.test.forks` | 3 | test classes of an ordinary module split across N JVMs | N × `dp.test.heap` per test task that is running |
| `dp.test.forks.e2e` | 2 | the same for `tests/integration-tests` and `tests/browser-tests` (CI's browser shards run one JVM each) | each fork boots its **own** containers, Spring contexts and Chromium — the expensive one |
| `dp.test.heap` | 1g | the ordinary test JVM's `-Xmx`. Integration tests use 6g. `:modules:web:test` defaults to 1536m and honors a command-line `-Pdp.test.heap`. Pregate passes `-Pdp.test.heap=2g` because one JVM runs a touched module's whole suite (#1058) | RAM, only when the JVM actually needs it |
| `versionLifecycle.sequences` | 2000 (no property passed) | sizes `VersionLifecycleModelTest`'s random sweep; the pregate passes `-PversionLifecycle.sequences=200`, cutting that case from ~100 s to ~10 s | fewer random sequences in that pregate — only Gate A/CI run 2000 and are the bank |

With more than one fork, both e2e suites also share their classes out by measured time
(`balanceTestForks`, `buildSrc/src/main/kotlin/BalancedTestForks.kt`): Gradle deals classes to the
forks in turn and never rebalances, so without it a few forks keep the long classes and the rest sit
idle. The times are each module's `test-class-seconds.txt`. They are hints: a new class weighs the
median and an old file costs minutes, never a test. After a green full gate,
`scripts/test-class-seconds.py` rewrites both files.

Both e2e suites pin their test-class order to alphabetical
(`junit.jupiter.testclass.order.default=org.junit.jupiter.api.ClassOrderer$ClassName`, the default
their build files set; any `-Pjunit.jupiter.testclass.order.default=…` you pass still wins — the
§9.3 shuffle included), so the box and CI see the same suite sequence; reproduce CI's exact
one-fork order with
`./gradlew :tests:integration-tests:test :tests:browser-tests:test -Pdp.test.forks.e2e=1 -Pjunit.jupiter.testclass.order.default='org.junit.jupiter.api.ClassOrderer$ClassName'`.

**CI's gate job: the budget and the report step (#290, #669).** The gate job's budget, as dated
history: 90 minutes at #290 (the integration job's figure), its build step 70 of them; 2026-10-21
(#669's stopgap): 120, step 100, as the serial browser suite grew the step to 60–68 min; 2026-11-13
(the serial stopgap's last form, 9c22b3404): 170, step 150 — run 43354061464 had reached the
100-minute build ceiling with 11,796 unit tests passing and browser cases still passing, without
completed browser XML, and the dependency-graph tip's separate local serial browser run took 83
minutes for 735 cases. Since #669 the browser suite is the `browser` job's. Its first sharded
run on `next`, [43574307936](https://github.com/msabiransari/datapipelines/actions/runs/43574307936)
at `c3c1dad1a` (2026-11-14), measured the successful gate build step at 32.48 minutes and the
whole gate job at 35.80. The build step's limit became 50 minutes: 1.5 times the observation,
rounded up to five minutes. The job's 70 minutes kept another 20 for setup, reports and
uploads. These replace the initial 60/80 projections; at that time the serial integration job
retained its own 90-minute budget (since #1308, integration runs across three parallel
`integration-shard` legs with a **60-minute** test-step ceiling and **75-minute** job ceiling,
summarized by the 5-minute `integration` verdict job). 2026-11-28: step 50 → 70, job 70 → 90, when the build step of run 46102983573
exceeded 50 minutes. 2026-12-10 (#1230): step 70 → 95, job 90 → 115, by the same rule from the
60 min 31 s of run 48279815646's successful build step. The build step's limit is **95 minutes**
and the job's is **115 minutes**. One cold run is the measurement; the headroom is a sizing choice.

Before #290 the four green jobs took
48–57 min, and 19–23 of those were the coverage-report step RE-RUNNING tests: Kover 0.9.9's report
tasks depend on every instrumented test task, a task that failed is never up to date, and neither
was anything downstream of `modules/app`, whose build-info stamped a new `build.time` on every
Gradle invocation until #292 made the time opt-in — so each run's report step replayed the whole
browser suite, and a
red run's report step ran into the 60-minute cancel and read "cancelled". The step now runs
`koverXmlReport` with an init script that disables every `Test` task **by type** (a new test task
needs nothing added there) and `-x :tests:integration-tests:koverXmlReport` (the build step never
compiled that module's tests, and `--offline` cannot resolve them); it fails as itself, never behind
`|| true`. A following step names every failing test on the run's summary page, and the
`gate-reports` artifact now carries every test task's XML and the breach report. Before #669 the
browser suite ran in the gate job, as the build step's long pole (20.4 of 29.5 min on run
36334831413 — a measurement that predates the suite's growth to 735 cases), and one job of its
own, compiling the app first, would have finished no sooner (#290). Three parallel shards change
that: on run 39689954314 (2026-10-21) the build step took 56.9 min, and for its last 41 it waited
on the browser suite alone (126 classes, 585 tests, 46.9 class-minutes, serial in one JVM); the
serial stopgaps raised the ceilings to 100 (step) and 120 (job), then to 150/170 (2026-11-13,
9c22b3404). Since #669 the gate job excludes the suite (§9.0) and CI's `browser` job runs it as
three legs: of the 2026-11-13 serial run's 82.3 class-minutes (153 classes, 735 tests), the sorted
round-robin gives 23.3 / 28.5 / 30.5 min per leg (51 classes each); a fourth leg would put the
slowest at ≈ 24 class-minutes — under the `integration` job's 50–55 — so it would cost a runner
and shorten nothing. Each leg is its own runner and its own Postgres (#933);
`BrowserSuite.checkConnectionBudget` prints the shared server's client count once per class and
fails a class above 340. The first sharded run on `next` (43574307936, above) measured successful
browser build steps of **23.58 / 26.40 / 31.72 minutes**, whole jobs **24.13 / 26.93 / 32.42**.
Every browser leg gets a **50-minute step / 65-minute job**: 1.5 times the slowest observed step,
rounded up to five minutes, plus 15 for setup, the summary and uploads. The gate gets **50/70**,
as above. `browser-verdict` is red unless every leg succeeded: the one check name the `main`
ruleset requires for the suite.

**Measured on 2026-09-12** (2 × 24-core Xeon, 96 threads, 64 GB, NVMe, native Docker, Ubuntu
26.04) — the numbers to size against:

- The old settings (`workers 4`, no forks, `--max-workers=3` out of habit): **14 m 35 s**, CPU
  85 % idle, three worker JVMs alive. 1,765 class-seconds of tests fit in an 865 s span; the
  browser suite alone was a serial **680 s** tail (25 classes in one JVM), `modules/web` 312 s,
  `pipeline-contract` 171 s. One gate peaked around **16 GB** (JVMs 10.4 GB, Chromium ≈ 5 GB
  proportional, containers < 1 GB) and ~4 busy cores.
- The defaults above are sized for **two full gates at once on that box**: about 24 logical
  CPUs and up to ~28 GB each (build daemon 3 GB, a share of the single 4 GB Kotlin daemon,
  ordinary forks ≈ 3 modules × 3 × 0.7 GB, the two e2e suites at 2 forks ≈ 10 GB), leaving
  the OS, Docker and a demo stack their ~8 GB.

**Sizing for N concurrent gates.** Per gate, budget roughly `3 GB + workers × forks × 0.7 GB`
for ordinary modules and `5 GB × dp.test.forks.e2e` for the browser and integration suites at
their peak, then add 8 GB for the machine. Four fast gates (`workers 8`, `forks 4`, e2e `4`)
need about 150 GB; on 64 GB run two, or four at `forks 1` / e2e `1`. CPU is rarely the limit
below 24 threads per gate. Past the RAM or Docker ceiling the build does not slow down
gracefully — it goes **red** on wall-clock assertions (see the 6381 s run in
`gradle.properties`), so lower the knobs before you see that.

**The single-gate profile.** The defaults leave a lone gate on the 96-thread box using about a
quarter of it (measured 2026-09-18: 21 min for the three invocations, load under 8). When nothing
else is building, run `scripts/gate.sh` with the knobs doubled through `GATE_GRADLE_ARGS`, which
the script appends to every invocation:

```bash
GATE_GRADLE_ARGS="-Pdp.test.forks=6 -Pdp.test.forks.e2e=4 --max-workers=12" ./scripts/gate.sh 1
```

By the budget above that is roughly 45 GB at peak — one such gate, not two, on 64 GB. Only `-P`
works for the fork knobs: a `-D` system property or an `ORG_GRADLE_PROJECT_*` variable loses to the
repo's `gradle.properties` (measured 2026-09-19 with an init-script probe), so the profile is
arguments, not environment. Since #1165 the gate chooses numbers of this kind by itself when
the machine has the memory (the wide tier, below); the command line remains the way to force
them or to choose others.

**The gate picks its own integration forks (#974).** A gate is exclusive (#485), and
`scripts/gate.sh` spends that exclusivity: it appends `-Pdp.test.forks.e2e=4` for the integration
suite by itself, and a value in `GATE_GRADLE_ARGS` still wins when it already pins one. Four forks
need memory: when `MemAvailable` at the gate's start is below `GATE_E2E_MEM_FLOOR_MB` — default
24576 MB (24 GB), the gate's own measured peak footprint (java 21822 MiB + containers 2261 MiB,
#974 run of 2026-11-13; the brief's 1.5× formula of 36 GB would refuse the machine the run was
measured on, whose quiet start peaks near 28 GB available — owner ruling 2026-11-13) — the gate
runs the repository default (`dp.test.forks.e2e=2`) instead and prints a header line saying so: a
short machine gives a slower gate, never a red one. `GATE_E2E_FORKS` overrides the count upward or
downward (garbage or a value below 1 falls back to 4 with one stderr line). The header always
names what was chosen.

**The wide tier (#1165).** When `MemAvailable` at the gate's start is at least
`GATE_WIDE_MEM_FLOOR_MB` — default 46080 MB (45 GB), the measured footprint of the run below
rounded up to the GB, by the same rule as the four-fork floor — the gate gives the integration
suite eight forks instead of four and also appends `-Pdp.test.forks=6` and `--max-workers=12`.
When the four-fork floor is set above the wide floor, the larger of the two governs both. Below
the wide floor nothing changes: four integration forks from 24 GB, the repository default below
that. The caller still wins, one argument at a time: `-Pdp.test.forks.e2e=`, `-Pdp.test.forks=`
and `--max-workers` (or `org.gradle.workers.max=`) in `GATE_GRADLE_ARGS` each suppress only the
argument they name. `GATE_E2E_FORKS` keeps its meaning: that count, judged against the four-fork
floor, and garbage falls back to 4 on a wide machine too — a step down, never up. The header
carries a second line, ` module forks: 6, workers: 12 (MemAvailable 104 GB, floor 45 GB)` (a
caller-set value reads `caller-set`), or ` module forks and workers: repository default (…)`
with the reason. The pregate, the repository defaults in `gradle.properties` and CI are unchanged.

Measured on the lane (#974, 2026-11-14): all three runs passed at four integration forks
(M1 pinned by the caller; M2 and M3 chose four automatically and printed the new header).
Gate wall times were 48.0 / 42.7 / 43.2 min. Integration wall times were 26.1 min in M1 and
26.2 min in M3, with 2.0× aggregate parallelism; M2's phase split was not preserved. The
three recounts matched: 1564 files, 13346 tests, 0 failures, 0 errors, 15 skipped. A separate
start at 22 GB demonstrated the two-fork fallback header; no final verdict for that start was
preserved. Another run started at 25 GB with four forks and failed its cycle; the lane reports
full-`/tmp` native-library extraction failures (#983), but did not retain that cycle's detailed
logs. Since #983, test JVMs extract into their checkout's own temp root, which the gate and
pregate empty after the lock, and the shared `/tmp` leftovers are swept (§9.7).
Cleanup between M1 and M2 is a confound, so the wall-time improvement is not attributed to
the fork feature. Observed MemAvailable troughs were 6–8.5 GB
from starts of 27–34 GB; they do not guarantee 8 GB of headroom at the 24 GB admission floor.
Since #982 the managed-read suite is four classes; their suite times in one one-fork focused run
on 2026-11-15 were `ManagedLakeReadsE2eTest` 282.0 s, `ManagedLakeReadsTrickleE2eTest` 207.1 s,
`ManagedLakeReadsPausedMetadataE2eTest` 141.5 s and `ManagedLakeReadsStuckCloseE2eTest` 111.9 s.
The four-fork integration wall time after the split is not measured yet. Eight forks were
measured once (below); more than eight were not. Do not lower either floor without re-measuring.

Measured for the wide tier (#1165, 2026-11-29, one gate on `21c2572c0`, the box at 123 GiB, the
three values passed by the caller): the build step took 24 min 33 s, against 50 min 15 s for the
same code at two integration forks (the gate of 2026-11-27, which started with 17 GB available
and fell back). 1787 result files, 16222 tests, 0 failures, 0 errors, 16 skipped. The integration
task ran 14.0 min of wall time for 73.6 suite-minutes (175 classes, 1275 tests) and started
10.0 min into the build step. The highest java + containers line, net of what ran before the
gate, was 45297 MiB; `MemAvailable` fell from 103.9 GB to 59.5 GB at its lowest. Highest 1-minute
load 42, CPU in use at most 68 %, memory pressure 0, no out-of-memory kill. The whole gate took
35 min 7 s and ended FAIL on the pregate self-test alone (#1164, fixed since).

The gate choosing the tier by itself (2026-11-30, no environment, on the commit that added the
tier, started with 91 GB available): GATE A PASS in 37 min 9 s, build step 27 min 35 s, the same
1787 result files and 16222 tests, 0 failures, 0 errors. `MemAvailable` fell from 90.3 GB to
58.4 GB at its lowest; highest 1-minute load 50, CPU in use at most 69 %, memory pressure 0, no
out-of-memory kill. Its java + containers figure is not a footprint: Gradle daemons left by the
run before it were already counted at the start, so the floor stays on the 45297 MiB reading.
The run before it and a later one (2026-11-30, 22:56 UTC), both at the automatic choice, went red
on one assertion of the scripting breach suite (`array-fill 1e9`, #846): the wall clock ended the
bomb where the test predicted the heap limit. That is two reds in four gates with six module
forks, each stopping its build step after about 21 minutes. Since #846 the suite accepts either
stop for that one case; why the heap limit can lose under load is #1176.

Eight integration forks with the module forks and workers left at their defaults (2026-11-30,
`GATE_E2E_FORKS=8` alone, before #846): GATE A PASS in 41 min 51 s, build step 31 min 23 s, the
same 1787 result files and 16222 tests. So the integration forks carry most of the saving, and
six module forks with twelve workers are worth about four to seven minutes of the build step.

Not measured: more than eight forks; a four-fork gate on this code, so what eight integration
forks add over four is not known.

**The pre-gate's build cache (#480).** Only `scripts/pregate.sh` uses it (§9.4). It is Gradle's
local directory cache, `~/.gradle/caches/build-cache-1` (under `GRADLE_USER_HOME` when that is set),
shared by every worktree and every build of this user on the machine; there is no remote cache and
nothing leaves the box. Gradle bounds its size itself: an entry unused for 7 days is deleted by
the background cleanup that runs at most once every 24 hours (Gradle 9.7.0 defaults; they can only
be changed by an init script in `~/.gradle/init.d`, and this repo ships none). To start from cold,
or after a suspected bad entry: `rm -rf ~/.gradle/caches/build-cache-1` while no build is running;
the next pregate repopulates it. A single pregate can also skip it with `--no-build-cache` on its
stage commands (copy them from the run's `PLAN.txt`). A fresh worktree's first pregate is now mostly
cache hits for compile and detekt, as long as some build on the box has compiled the same
inputs since the last `buildSrc` change. Ktlint worker outputs cannot be restored from the
build cache (#689); up-to-date and incremental behavior still apply. Deleting the shared cache
was the former workaround for a poisoned entry naming another checkout's files. For a retained
in-checkout finding after a deletion (#703), use the forced affected-task check above instead.

**Three more things worth a minute on a dedicated Linux box.**

- **The CPU governor.** Ubuntu ships `powersave`; `sudo cpupower frequency-set -g performance`
  helps the serial tails (a 146 s model test cannot be forked).
- **IPv6 on Docker's veth interfaces.** Every container start adds a `veth` on the host with a
  link-local IPv6 address; Chromium sees an IP-address change and aborts whatever the browser
  suite was loading (`net::ERR_NETWORK_CHANGED`, docker/for-linux#914). With forked test JVMs
  starting containers throughout the run this is no longer rare. Stop new interfaces from
  getting one — the host's own NIC keeps its addresses:

  ```bash
  echo 'net.ipv6.conf.default.disable_ipv6 = 1' | sudo tee /etc/sysctl.d/60-docker-veth-no-ipv6.conf
  sudo sysctl --system
  ```

  The CI gate job applies this new-interface default before its build and browser suite
  (#696). `scripts/ci-browser-network-check.sh` brings up a temporary veth pair, checks that
  both peers inherit `disable_ipv6=1` and have no IPv6 addresses, then removes the pair.
  A missing setting or failed probe fails the job. The runner's existing interfaces,
  including loopback, keep their settings; no browser assertion, timeout or retry changes.

- **`--profile`** on any gate writes `build/reports/profile/` with per-task times — that
  report, plus `scripts/test-recount.sh`, is how to tell whether a knob helped; never the feel
  of it.

### 9.6 Capturing log lines in a test

A test that asserts on log output captures it through the shared `SnapshotListAppender` of the
test-only module `modules/log-capture` (#756; module-structure §5.23): the module declares
`testImplementation(project(":modules:log-capture"))` — never another configuration, which
`verifyModuleDependencies` refuses — and the test imports `co.datapipelines.logcapture.SnapshotListAppender`,
`capturingLogEvents` or `capturingLogs`. It reads `events()` or `messages()`, detached copies taken
under the list's own lock. The block helpers start, attach, detach and stop around a block:
`capturingLogEvents(logger) { … }` for one logger, or `capturingLogs { … }` over the root logger.
No module keeps its own copy of the helper or its test; the guard below refuses one. Logback's raw
`ListAppender.list` is a plain `ArrayList` that every logging thread appends to — a pool, a
scheduler, a coroutine dispatcher, Hikari's housekeeper, a Spring context — so reading it while any
of them can still log is a `ConcurrentModificationException` or a torn read on a slow runner
(#362, #391). A raw `ListAppender` is allowed only when the test thread is
the sole writer between attach and the last read, and it then says so on its construction line, or
alone on the line directly above it when the construction line would pass 120 columns:
`// raw-list-appender: synchronous — <the fact that makes it safe>`. `RawListAppenderGuardTest`
(buildSrc, run by the gate, CI's cold job and every lane check's stage 3) refuses any other raw construction, naming it
`path:line` (#484), and refuses a `SnapshotListAppender.kt` or `SnapshotListAppenderTest.kt`
outside `modules/log-capture` (#756).

### 9.7 Test temp files: each checkout's own root, and the sweep

Before #983 every test JVM wrote to the shared `/tmp`. A worker that was killed, or that the gate
abandoned, left its extracted `libduckdb_java*.so` (about 60 MB each) and its Tomcat work folders
there. On the tmpfs these copies added up until native-library extraction failed. Two things now keep
temp files bounded.

**Where test temp files go.** Every test JVM — each module `Test` task, buildSrc's own `test` task,
and the module `Test` tasks of the TestKit probe builds that buildSrc's tests start — runs with

```
java.io.tmpdir = <base>/dp-test-tmp-<uid>/<checkout key>/<project path>/<task name>
```

The derivation rule is written once, here. It is followed by `TestTempRoot` in
`buildSrc/src/main/kotlin/CommonConventionsPlugin.kt`, by `buildSrc/build.gradle.kts` and by
`scripts/lib/temp-hygiene.sh`. `CommonConventionsPluginTest` pins the script's `--print-root` to the
plugin's root.

- **base**: the real path of `$TMPDIR` when it names an existing absolute directory, else the real path
  of `/tmp`. There is no filesystem check: when `$TMPDIR` points at a disk, the disk is used. A run
  under another `$TMPDIR` has another base, and only the runs that use a base clean it. Do not point
  `$TMPDIR` inside the repository: the repository-tree input of the TestKit tests (#718) would then
  see the temp files, and buildSrc's `test` would never be `UP-TO-DATE`.
- **checkout key**: the first 16 hex digits of the SHA-256 of the UTF-8 real path of the OWNING
  checkout. For the main build, that is the root project. For buildSrc, it is the checkout that
  contains it. For a probe, it is the checkout whose buildSrc test started it: buildSrc's `test` task
  hands that path to the probe in `DP_TEST_TMP_OWNER_CHECKOUT`. The key is never derived from the
  probe's own temporary directory.
- **project path**: the Gradle path with `:` turned into `/` (`:modules:staging` → `modules/staging`;
  the root project is `_root`). buildSrc's own JVM uses `buildSrc/test`. A probe's JVM uses
  `testkit/<project path>/<task name>`.
- `dp-test-tmp-<uid>` and the root are created mode `0700`. Before any JVM directory is made below
  them, each is checked: a real directory, not a symbolic link, owned by the current uid, and not
  writable by group or others. A failed check fails the test task with the reason ("Refusing the test
  temp parent …"). It never falls back to the shared temp directory.
- Beside each root, `dp-test-tmp-<uid>/<key>.checkout` records the checkout's real path. It is written
  atomically and lives outside the root.
- The path is passed through a JVM argument provider. It is not a task input, so a moved base never
  makes a test task out of date or misses the build cache.

**Child JVMs that tests start (#998).** A JVM that a test starts with `ProcessBuilder` does not
inherit the rule: a system property is not inherited, and a JVM ignores `$TMPDIR`. Without its own
flag a child extracts `libduckdb_java*.so` and makes its Tomcat folders in the JVM's default temp
directory (`/tmp` on Linux), outside every root, where the sweep may not look. So every child JVM is
started with `-Djava.io.tmpdir=<the parent's java.io.tmpdir>/<child name>` as the FIRST argument after
the `java` executable. An option after `-jar <file>`, after the main class or after a source file is a
program argument and configures nothing. The child name is a fixed literal per launch site
(`[a-z0-9-]+`, unique within its test class), and the launch site creates the directory before the
launch; a directory that cannot be made fails the test. No child gets the parent's own directory: a
file that parent and child both use travels as an explicit path. `JAVA_TOOL_OPTIONS` is not used: the
JVM announces it on stderr, which tests read, and some tests clear the child's environment.
`ChildJvmTempDirectoryGuardTest` (`modules/app`, run by every lane check) reads every tracked test
source and fails a JVM launch without the flag in that position, naming its `path:line`.

**What the step removes.** `gate.sh` and `pregate.sh` call the step right after
`verification::lock` succeeds, so no gate or pregate of this checkout is running at that point. The
step prints one summary line into the header, `temp-hygiene: mode=… base=… root=… …`, and writes the
full list to `temp-hygiene.txt` in the run's log folder. A failure of the step only warns: it never
fails the run.

1. **This checkout's root is emptied, with no age limit.** A leftover that is one second old is
   removed.
2. **Shared sweep: named families only.** Only entries directly in the base qualify. Each entry must
   be on the list below, owned by the current uid, and STRICTLY older than
   `VERIFICATION_TMP_SWEEP_AGE_S`. Age is measured from one clock reading for the whole pass against
   the entry's own `lstat` mtime. An entry with an mtime in the future is kept.
3. **Roots of checkouts that are gone.** A root whose record names a path that no longer exists is
   removed under the same conditions. The root goes first; its record goes LAST, and only once the
   root is completely gone. A removal that stops part-way leaves the record, so a later run finishes
   it. The sweep only tests whether the recorded path exists; it deletes nothing through it. A root
   with no readable record is kept and counted (`roots-unrecorded=`). A root whose checkout still
   exists is never touched by another checkout's run.

How things are removed:

- **Files** go only under a kernel write lease (`fcntl(F_SETLEASE, F_WRLCK)`, in
  `scripts/lib/temp-hygiene-helper.py`). Linux refuses that lease while any other process has the
  file open or mapped. A loaded `.so` is mapped, not held open, so `/proc/<pid>/fd` alone would miss
  it. A refused lease, or one that cannot be tried (no `python3`, a filesystem without leases, any
  error), keeps the file.
- **Directories** are decided before anything below them is touched. One process scan per pass reads
  every process's `cwd`, open handles and command line. A directory that a live process references,
  itself or through any path below it, is kept whole: there is no descent and no lease attempt below
  it. A reference is matched by what it resolves to, never by how it is spelled. The helper resolves
  it the way the kernel does for that process, from the process's own root and `cwd`: `.`, `..`,
  repeated slashes, symbolic links anywhere in the path, procfs links such as `/proc/<pid>/cwd`, and
  another mount namespace. Containment is then judged in the candidate's own filesystem tree, not in
  the process's view: the object's parents are compared by device and inode with every candidate,
  and at every mount root on the way (a bind mount of a candidate's descendant, a process root inside
  a candidate) the mount tables give that root's path inside its filesystem, which is compared with
  each candidate's path inside the same filesystem. A reference counts as outside every candidate
  only when that is proved; anything not proved is doubt. A command-line argument is text, and where a path inside it starts and ends cannot be
  known (a space, a newline, `:`, `,`, `;`, `=` and quotes are legal in a name). So every `/` may
  start an absolute path; from a readable `cwd`, every place where one of that directory's names
  appears may start a relative one; and a path may end at every place inside a component.
  `--dir=<base>/x,y` keeps both `x` and `x,y`. Only an exact `..` component is a step out:
  `<root>/live/../other` keeps `other`, not `live`. **Doubt keeps:** a reference that cannot be
  resolved or placed for certain (a refused lookup, a link loop, a component that vanished while it
  was read, a mount no table names, an object on a filesystem that may keep its data in another
  tree, such as overlay, a network filesystem or a type the helper does not know) keeps the
  candidates the object could be in: every candidate on the object's filesystem, or every candidate
  when that filesystem is unknown. Every summary line counts those processes
  (`processes-in-doubt=`), and one stderr line names at most five of them. A few extra directories
  are kept; none is lost. Any other directory is walked through descriptors (`O_NOFOLLOW`, no
  crossing of a filesystem boundary) and removed once it is empty. Resolving a reference reads
  symbolic links; the removal walk never follows one.
- **Symbolic links** are removed as links; their targets are never followed.
- Entries owned by another uid, and sockets, fifos and devices, are kept.
- The one budget is checked for every entry reached, kept or removed, while listing a directory and
  before every removal; record cleanup is under it too. Once it ends, nothing more is visited or
  removed; a partly removed root keeps its record.

**The live-process check and its limits.**

- A gone process holds nothing, and neither does a zombie.
- **The unreadable-process assumption (owner ruling 2026-11-14).** A live process whose `cwd` or
  `fd` cannot be read keeps no directory. This covers other uids' daemons, container processes and
  some of the user's own helpers; on the development machine that is 170–230 processes. The
  assumption is that such a program does not sit in an empty test temp folder. It reaches EMPTY
  directories only, because every file still needs the lease. If it is ever wrong, the program finds
  an empty folder gone and no data is lost. Every summary line counts these processes
  (`unreadable-processes=`), and one stderr line names at most five of them by PID and name.
- **The FUSE assumption (owner ruling 2026-11-15).** An object on a FUSE filesystem (type `fuse` or
  `fuse.*` in the kernel's mount table) is judged in that filesystem's own tree, like a filesystem
  that holds its own data, so a reference to it keeps no directory and is not doubt. Without this,
  the desktop's always-running FUSE helpers (the document portal, gvfs) would keep everything and
  nothing would ever be removed. The cost: a FUSE program that takes its source from a configuration
  file, not its command line, and serves a file from inside a test temp folder would have that
  folder's closed files swept. A FUSE program's own command line, `cwd` and handles are judged like
  any process's, so one that names its source keeps it. Every summary line counts these processes
  (`fuse-processes=`), and one stderr line names at most five of them by PID and name.
- These two, unreadable processes and FUSE, are the only exceptions to "a reference of a live
  process keeps"; each is counted on the summary line.
- A program that has a directory only as a path held in memory is not seen. It uses no `cwd`, no open
  handle and no argument under the base. Only an empty folder can go that way, under the same "no data
  is lost" reasoning.

**Variables.**

| Variable | Default | Meaning |
|---|---|---|
| `VERIFICATION_TMP_SWEEP` | `real` | `real`: steps 1–3 remove. `dry-run`: step 1 removes and steps 2–3 only list what they would remove. Any other value runs as `dry-run`, with one stderr line. |
| `VERIFICATION_TMP_SWEEP_AGE_S` | `3600` | The age a shared entry must strictly exceed. Must be a whole number ≥ 0; any other value uses the default, with one stderr line. |
| `VERIFICATION_TMP_BUDGET_S` | `60` | One time budget over the scan, step 1, the sweep and the counting. Must be a whole number ≥ 1; any other value uses the default, with one stderr line. At the budget the step removes nothing more and the summary line ends `stopped at budget`. |

No variable switches off or redirects the lease test or the process scan.

**The manual command.** Run `./scripts/lib/temp-hygiene.sh --dry-run` from a checkout to print what
all three parts would remove; it removes nothing. Run `./scripts/lib/temp-hygiene.sh --print-root` to
print this checkout's root. There is no manual real run: the real step runs only inside the wrappers,
after the lock.

**The families** (`TH_FAMILIES` in the library). Each one was traced to the code that creates it, and
none of them is mounted into a container. Since #983, the JVM-created families below land in a
checkout's root. Copies in the shared base come from runs before #983, from child JVMs a test starts
(the jar smoke test's `java -jar` app writes to its own `java.io.tmpdir`), or from a checkout that does
not yet have #983.

| Family | Created by |
|---|---|
| `libduckdb_java<digits>.so` (file) | the DuckDB JDBC driver's native-library extraction into `java.io.tmpdir` |
| `tomcat.<port>.<digits>`, `tomcat-docbase.<port>.<digits>` | Spring Boot's embedded Tomcat work and docbase folders, for every test or child app that starts a web server. Either folder is kept when its port is non-zero and listening (`/proc/net/tcp`, `/proc/net/tcp6`), and also when that list cannot be read. |
| `legacy-row-e2e`, `endpoint-migration-e2e`, `demo-api-key-e2e`, `keys-v2-e2e`, `bootstrap-e2e`, `sweep186-roots`, `dp845-egress` + digits | `Files.createTempDirectory` in the integration tests `LegacyEndpointRowE2eTest`, `EndpointVersionMigrationE2eTest`, `DemoApiKeyE2eTest`, `KeysV2E2eTest`, `SampleDataBootstrapE2eTest`, `DatasourceInProcessRegistrationE2eTest` and `ManagedLakeEgressProxyE2eTest` |
| `lake-(connectivity\|minio\|790\|778\|mi2\|browser)-it` + digits | `LakeConnectivityIntegrationTest`, `LakeMinioE2eTest`, `LakeReferenceIndexE2eTest` (790, 778), `LakeRegistryTwoInstanceE2eTest` and `LakeDatasourceDetailBrowserTest` |
| `dp-roots`, `dp-roots-(real\|outside\|gone\|l4\|l4-narrow)`, `dp-outside-l4`, `dp-(h2\|l2)-pool` + digits | `DatasourceFileRootsTest`, `ConnectionPoolManagerTest` and `H2InProcessPoolTest` (modules/datasources) |
| `h2-session` + digits | `H2RestrictedSessionTest` (modules/typesystem) |
| `jar-smoke-(no\|enabled)-isolate` + digits; `jar-smoke`, `jar-smoke-agreement`, `jar-smoke-js-timeout` + digits + `.log` (files) | `JarSmokeE2eTest` |
| `entry-inventory-app` + digits + `.log` (file) | `EntryInventoryE2eTest` |
| `pregate-safety.XXXXXX`, `pgres-selftest.XXXXXX`, `temp-hygiene-test.XXXXXX` | the `mktemp -d` of `scripts/pregate-safety-test.sh`, `scripts/pregate-results-lib.sh` (its self-test) and `scripts/temp-hygiene-test.sh` |

**Never touched, checked before the list:**

- dot entries (`.X11-unix` …)
- `claude-*` and `com.google.Chrome*`
- `hsperfdata_*` and `systemd-private-*`
- `playwright-java-*`
- `opencode`
- `dp-test-tmp-*` (reached only through step 3's records)

**Not swept**, because they could not be traced to this repository alone or are shared with other
tools. They are listed here instead of being guessed in:

- `kotlin-daemon.*` and other `kotlin-*`
- `junit-*` (JUnit's `@TempDir`; inside a root since #983)
- `mockk_boot*.jar`, `snappy-*` and `.java_pid*`
- `lander-*`, `cadence-*`, `lane*` and `probe*` (agent and operator scratch)
- `pregate-*` outputs other than the self-test folder above
- `dp*-sqlite*` and `dp*-runtime-style*.log`
- `playwright-java-*` (never touched, above)

A family that any code mounts into a container is never added.

**Self-test.** `scripts/temp-hygiene-test.sh` runs from `./scripts/pregate.sh --self-test`, which is
the gate's "pregate self-test" stage. It covers cases 1–47 of #983 on fixture directories only and
prints how many cases it ran. Every fixture run of a copied wrapper, in this self-test and in the two
existing ones, sets its temp base to a fixture directory. Each self-test fails when a summary line it
captured names a base outside its fixtures.
`TH_DOUBT_LOG=<file>` records why a reference was uncertain; the self-test prints that record when a case is red.

---

## 10. Linting and Formatting

```bash
# Kotlin linting (ktlint)
./gradlew ktlintCheck

# Static analysis (detekt)
./gradlew detekt

# Auto-fix ktlint issues
./gradlew ktlintFormat
```

CI runs all three. No code merges with violations.

`buildSrc` is linted too, since #724, with the same ktlint engine and the repo's
`config/detekt/detekt.yml` (no baseline). It is a separate build that the root
`ktlintCheck`/`detekt` never reach, so it is run by task path:
`./gradlew :buildSrc:ktlintCheck :buildSrc:detekt` (`:buildSrc:ktlintFormat` to fix). The
pre-gate's stage 1 and a CI step run that; `scripts/gate.sh`'s buildSrc stage combines
those task paths with `:buildSrc:cleanTest :buildSrc:test --continue` (see §6.3).

### 10.0 Lint first: what the lint enforces

**The working agreement (#1147).** Before the lane check, run `./scripts/pregate.sh --lint-fix <base>`.
When it passes, commit, then run the lane check (`./scripts/pregate.sh <base>`). A lint-only pass is never a
lane verdict and is never reported as one: it judges the working tree, writes its own files and leaves
`.pregate-logs/0-verdict.log` alone (§9.4, "Lint first").

The limits below were read at detekt `1.23.8` and the ktlint engine `1.8.0` (Gradle plugin 14.2.0). A number
sourced from `detekt.yml` is a deviation set in `config/detekt/detekt.yml`; one sourced from the default is
detekt's own, read from `default-detekt-config.yml` inside the pinned `detekt-core` jar
(`unzip -p "$(find ~/.gradle/caches/modules-2 -name 'detekt-core-<version>.jar' | head -1)" default-detekt-config.yml`).
`LintLimitsDocTest` (buildSrc) fails when this table and `detekt.yml` disagree, and when either version above
is no longer the pinned one: after an upgrade, re-read the defaults with that command. A limit in
`config/detekt/detekt.yml` is written as `key: <integer>` under its rule; the test refuses a number written any
other way (quoted, in braces, through an anchor), because it could not compare it with the table. Read from detekt
1.23.8's bytecode: for `LongMethod`, `LargeClass`, `CyclomaticComplexMethod`, `ComplexCondition` and
`NestedBlockDepth` reaching the number is already a finding; for `MaxLineLength`, `ReturnCount` and
`ThrowsCount` the number itself is allowed and one more is a finding.

| Rule | Setting | Limit | Source | What it counts |
|---|---|---|---|---|
| `MaxLineLength` | `maxLineLength` | 140 | `detekt.yml` (default 120) | characters on one line; ktlint's own line-length rule fires at the same width on a code line, not on a comment-only line |
| `LongMethod` | `threshold` | 60 | default | lines of one function |
| `NestedBlockDepth` | `threshold` | 4 | default | blocks nested inside one function |
| `CyclomaticComplexMethod` | `threshold` | 15 | default | the cyclomatic complexity of one function: one, plus one for each branch point |
| `ComplexCondition` | `threshold` | 4 | default | conditions joined in one `if`, `while` or `when` test |
| `ThrowsCount` | `max` | 2 | default | `throw` statements in one function |
| `ReturnCount` | `max` | 4 | `detekt.yml` (default 2) | `return` statements in one function |
| `LoopWithTooManyJumpStatements` | `maxJumpCount` | 1 | default | `break` and `continue` in one loop |
| `LongParameterList` | `functionThreshold` | 8 | `detekt.yml` (default 6) | parameters of a function; defaulted ones are not counted (`ignoreDefaultParameters`) |
| `LongParameterList` | `constructorThreshold` | 10 | `detekt.yml` (default 7) | parameters of a constructor; defaulted ones are not counted |
| `LargeClass` | `threshold` | 620 | `detekt.yml` (default 600) | lines of one class |
| `TooManyFunctions` | `thresholdInClasses` | 20 | `detekt.yml` (default 11) | functions in a class; private ones are not counted (`ignorePrivate`) |
| `TooManyFunctions` | `thresholdInObjects` | 20 | `detekt.yml` (default 11) | functions in an object; private ones are not counted |
| `TooManyFunctions` | `thresholdInFiles`, `thresholdInInterfaces`, `thresholdInEnums` | 11 | default | functions in a file, an interface or an enum |

Rules with no number that fail often:
- `InjectDispatcher` — `Dispatchers.IO`, `Dispatchers.Default` or `Dispatchers.Unconfined` named in code; inject the dispatcher instead.
- `SwallowedException` — a `catch` that drops the exception it caught (set active in `detekt.yml`); pass it on as the cause.
- `UnreachableCode` — a statement after a `return`, `throw`, `break` or `continue`.
- `VarCouldBeVal` — a `var` that is never reassigned.

**What the formatter fixes.** `ktlintFormat`, and so `--lint-fix`, rewrites ktlint's layout findings: wrapping,
indentation, trailing commas, chain continuations. It fixes no detekt finding, and it does not shorten a line
longer than 140 characters. On a code line ktlint itself reports that as one it cannot auto-correct
(`Exceeded max line length (140)`); a comment-only line is reported by detekt's `MaxLineLength` alone. Those are
yours to fix.

### 10.1 Documentation audit

Any change under `docs/` (or to this file) must pass the documentation audit:

```bash
./scripts/docs-audit.sh    # must exit 0
```

It mechanically checks cross-document links and anchors, error codes against the
[Pipeline Contract §13 catalog](docs/pipeline-contract.md#13-error-code-catalog), configuration keys
against [configuration.md](docs/configuration.md), forbidden legacy spellings (superseded header
names, removed entity fields), and every cited `<Name>Test.kt` file against the tree (#527). CI runs
it alongside the Kotlin checks — **exit 0 is required before merging**. See [Validation Discipline](docs/enums.md#validation-discipline) in enums.md.

### 10.1a The agent manual (the served docs)

The manual an agent reads is not a file in the repo any more — it is **rendered at boot**
(`DocRenderer`, `modules/mcp-server/src/main/kotlin/co/datapipelines/mcp/docs/`) from three
inputs, then served over MCP tools, MCP resources and plain HTTP (`/skill.md`). To edit it:

- **Narrative prose** lives in `modules/mcp-server/src/main/resources/skill/*.md` (flat names —
  the file is the document's name plus `.md`; three layers): the core (`core` — orientation,
  the universal rules stated ONCE, the area index; bounded at 8,000 characters), one area guide
  per functional area (`pipelines`, `executions`, `templates`, `scripts`, `datasources`,
  the lake guide, `endpoints`), and per-topic references (`<area>-<topic>`) holding the
  judgment each guide points at. Each file carries exactly three front-matter keys — `area`,
  `layer`, `purpose`. **A rule lives in one document**: an area guide cites the core's rule by
  name instead of restating it (the same sentence in two documents is a defect). Prose that
  quotes a configuration value writes a `${placeholder}` (e.g. `${execution_timeout_seconds}`);
  the typed `DocContext` supplies it, and an unknown key fails the render. The reserved areas
  (`scheduling`, `reporting`, `dashboards`) are not named in any document until the lane that
  ships the capability adds the area — a guard fails the build otherwise.
- **How to add an area** (the lane that ships the capability follows this): add the enum value
  to `DocArea` with its tool-prefix mapping in the same commit as the first tool; write the
  guide (`<area>.md`, `layer: guide`, concepts / workflow / prerequisites / common mistakes /
  its references with "open when"); list it in the core's area index with one "open this
  when…" line; add the area to `docs_list`'s schema description and mcp-server.md §3.2's
  catalog. The reserved-name guard stops refusing the name the moment the area exists.
- **Catalog content is generated, never typed**: the per-area tools references, the error-code
  reference and the calculator catalog are rendered from `McpToolCatalog`, `PipelineErrorCodes`
  and `CalculatorRegistry` — editing those means changing the catalog, not the docs.
- **See the rendered set**: `./gradlew :modules:mcp-server:docsExport` writes it to
  `build/skill-docs/` (this directory is also `scripts/docs-audit.sh`'s input — run the export
  before the audit).
- **Golden expectations**: the rendered narrative must equal the checked-in files under
  `modules/mcp-server/src/test/resources/docs-golden/`. A deliberate prose or placeholder
  change turns that test red; regenerate, read the printed diff, and re-run green:

  ```bash
  DOCS_GOLDEN_REGENERATE=true ./gradlew :modules:mcp-server:test --tests 'co.datapipelines.mcp.DocSetGoldenTest'
  ./gradlew :modules:mcp-server:test --tests 'co.datapipelines.mcp.DocSetGoldenTest'   # green again
  ```

The design record is
[docs/superpowers/specs/2026-09-25-agent-docs-by-area-design.md](superpowers/specs/2026-09-25-agent-docs-by-area-design.md);
`docs/mcp-server.md` §15 is the normative description of the deliveries.

### 10.2 Quality tooling

Guards beyond lint/static analysis. Each tool below is pinned exactly, and every
guard has been proven able to fail — the buildSrc guard tests in-tree are
those proofs, and a new guard lands with its own.

`ElvisBoundMatcherGuardTest` scans Kotlin test sources under `modules`, `tests` and
`buildSrc` (excluding build output and its own fixture source), and runs in pregate
stage 3. It rejects Kotest matchers bound to an Elvis fallback: group the resolved
value, `(count ?: 0) shouldBe 0`, or assert on a local value. The text scan masks
line and nested block comments, escaped and raw strings, character literals,
and backtick identifiers, keeping literal value placeholders to preserve statement
boundaries. It ignores regex-group punctuation `(?:` and SQL casts `?::`, joins lines
starting with `.`, `?:`, `?.`, `&&`, `||` or a `should…` matcher, and tracks
parentheses, braces and brackets. Semicolons separate statements. Its birth
inventory held 1,558 test files, 851 Elvis-bearing lines (including 237 regex-group
and 54 SQL-cast lines), and 29 same-line matcher candidates: one bypass, 27 grouped,
and one safe qualified call. Floors require 1,400 files, 700 raw Elvis occurrences
and 20 classified grouped forms; the birth tree had 919 raw occurrences. Raw
counts include masked text, while grouped
counts come from code. Detection limits: reflection, aliased or backtick-escaped matcher names,
string template expressions, and following lines without a continuation prefix
are unsupported. These are lexical checks, not a Kotlin precedence parser.

#### Coverage (Kover)

```bash
./gradlew koverHtmlReport   # per-module reports + aggregated root report
./gradlew koverXmlReport    # XML (Cobertura) equivalents, for tooling
```

Kover is applied to every module by `CommonConventionsPlugin`; the root project
additionally aggregates all modules into one report
(`build/reports/kover/index.html`). `check` depends on `koverVerify`, so a
coverage regression fails the build.

Each module has a minimum **line coverage** floor — the module's measured
baseline from the first Kover run (2026-08-15) minus 2 points, rounded down.
The floors live in `COVERAGE_FLOORS` in
`buildSrc/src/main/kotlin/CommonConventionsPlugin.kt`. They exist to catch
regressions, not to force new tests: raise a floor only when a module's
coverage has genuinely improved, and never lower one to make a build pass.
`tests/integration-tests` has no floor (no main sources of its own).

The floors guard itself is tested (`buildSrc/src/test`, Gradle TestKit — a
project missing from the maps fails configuration; `-Pkover.off` drops the
floor rule). A main build only builds buildSrc through its jar, so its tests
never run automatically: `./gradlew :buildSrc:cleanTest :buildSrc:test` runs them, and
`scripts/gate.sh` runs that as a stage, with buildSrc's `ktlintCheck` and `detekt`
in the same invocation (`--continue`, since #724) — forced to execute (`cleanTest`;
the catalog file's content is a declared test input, so a
`gradle/libs.versions.toml` edit re-runs the guards even without the gate).
CI's `cold-verify` job runs the same test command with its fresh `GRADLE_USER_HOME`
after the root dependency-verification surface, covering buildSrc's test classpath (§6.3).
The TestKit probes those tests drive verify their own downloads against
`gradle/verification-metadata.xml` too (#742, §6.3).
The stage is attempted even when the network preflight says offline (a warm
TestKit cache passes offline). The fail-soft offline skip is earned only by
a dependency-resolution failure — evidenced in the stage log **or the JUnit
XML test results** (Gradle's default `SHORT` console format never prints
the exception message, which is where the TestKit probes' resolution errors
surface) — with **no other genuine test failure** among the results; a
tooling crash (OOM, dead daemon) classifies as "no verdict, re-run" *ahead*
of any skip, and skipped stages are counted and named in the gate's summary
line — a PASS never hides an unrun guard (014/F4, 018/F1+ F2).

#### Third-party notices

```bash
./gradlew :modules:app:generateThirdPartyNotices
./gradlew :modules:app:bootJar  # generates and packages the same notices automatically
./gradlew -Pmysql -Poracle :modules:app:generateThirdPartyNotices
```

Added 2026-10-24 (#677). The task writes
`modules/app/build/generated/third-party-notices/THIRD-PARTY-NOTICES` from the
resolved `productionRuntimeClasspath` graph, including its platform POMs,
Spring Boot's jar-mode tools, both image isolate coordinates and the four
bundled DuckDB extensions with every component statically linked into each binary
(#747): the full vcpkg port closure, direct and transitive, the DuckDB core
`third_party` code each extension links through `duckdb_static`, and third-party code
vendored inside a port. It follows
POM parents when licences are inherited. The isolate version is read from
`Dockerfile`'s `GRAALJS_VERSION` ARG. Internal project modules are excluded.
The DuckDB core version and extension names come from the Dockerfile; checksums
and per-name footer commits come from `deploy/duckdb-extensions.sha256`; each
extension's closure comes from `deploy/duckdb-extension-ports/<name>.tsv`. A closure
file opens with `# <name> commit=<footer> baseline=<vcpkg> overlays=<repo@sha,...>
features=<port[feature,...];...>` and lists one sorted row per component:
`port`, version, licence expression, source URL and kind, tab-separated, LF, no
timestamp. Kind is `linked`, `header-only` (no compilable upstream source) or
`build-only`, and every `build-only` row follows a `# why: <port> — <reason>` line.
`DuckDbExtensionLicenses.kt` binds each extension's MIT licence, copyright and
reviewed component licences to that exact commit. A closure file bound to another
commit fails as `DuckDB closure commit mismatch for <name>`. A `linked` or
`header-only` row with no reviewed inventory component fails as `DuckDB closure entry
without a reviewed licence for <name>: <port>`, and one whose expression or source
differs from the review as `DuckDB closure entry differs from its reviewed licence`.
An inventory component the file lacks fails as `DuckDB inventory component not in
closure for <name>: <port>`. A missing or extra closure file, an unsorted, duplicate
or malformed row and a `build-only` row without its `# why:` line fail too. Each
extension's section names the direct port that pulls a transitive component (`via`)
and ends with a `Build-only (not distributed)` line; build-only ports get no licence
row and no text. Combined terms (`AND`) and alternatives (`OR`) retain every declared
licence text.

**Re-pinning a core or extension version refreshes the closure** in the same commit
as the sums (docs/deployment.md §3.1). Start from the build workflow for each
published binary and its footer commit. DuckDB 2.0 builds extensions in different groups.
For the bundled v2.0.1 set, Avro uses the core group, HTTPFS and Iceberg use
the cloud group's manifests and overlays, and AWS uses its own distribution build.
Record each group's input commits, vcpkg baseline, overlays and enabled features. The
AWS checkout used as a group overlay can differ from the AWS binary's footer commit.
Use that group's combined manifest to resolve every port's `vcpkg.json` at its baseline
or overlay commit. Evaluate `platform`
for `linux & x64` and `linux & arm64` separately and honour top-level
`"default-features": false`. A port reached only through `"host": true` edges, and a
`vcpkg-*` script port, is `build-only`: it is built for the host triplet and nothing
of it is compiled into the binary. Everything else is `linked`. Then run `nm` on both
platforms' binaries. Add every DuckDB core `third_party` directory whose namespaced
symbols survive in both, and every library vendored inside a port that its symbols
witness. Inlined header code is witnessed through its caller's symbol. A library the
binaries witness that the closure lacks is a finding, as is a platform difference.
Use the symbols and embedded version strings to resolve a version when the two targets
differ. Check libraries built into the binary as well as ones named in the port closure.
Before writing a row, read the port's upstream `LICENSE` at that version. Write the
expression and source into both the TSV and `DuckDbExtensionLicenses.kt`, and vendor
any new SPDX text from the allowlist's snapshot. A notice SPDX does not list is a
`LicenseRef-` text, vendored verbatim from upstream, with its own `source(id)` URL.
Derive the closure from retained inputs: a second offline run must reproduce the four
files byte-identically before they are committed.

`processResources` puts the file at `META-INF/THIRD-PARTY-NOTICES` in the boot
jar; the Dockerfile copies it to `/app/THIRD-PARTY-NOTICES`. Generate the jar
before building the image, with the same optional-driver flags.

`buildSrc/src/main/kotlin/ThirdPartyLicenseAllowlist.kt` maps exact POM
licence names to SPDX identifiers/expressions and records canonical source
URLs. Its comments explain each mapping's intended adopters. For a new
spelling, inspect the actual resolved POM and its upstream licence, add a
mapping with that intent, and vendor the canonical text once as
`gradle/licenses/<SPDX-id>.txt`. Licence exceptions get separate text files.
The allowlist records the SPDX text snapshot used; Oracle FUTC uses the
local SPDX identifier `LicenseRef-Oracle-FUTC` and its Oracle source URL.
No plugin or dependency is added, and licence texts are never downloaded
by the build. POMs are resolved through Gradle's checksum verification;
if the task first resolves a new POM artifact, regenerate verification
metadata from a cold cache using §6.3, then review the added checksums.
After warming resolution, `./gradlew --offline :modules:app:bootJar` works.

The guard reports `Unresolved licence for <group:name:version>: raw POM
license=...` for an unknown name, or `raw POM licenses=<none>` after the
parent walk finds none. An unused mapping fails as `STALE licence
allowlist entries (matched no POM)`. The MySQL and Oracle mappings are
active only with their corresponding flags; the generated notice lists
all declared alternatives and includes each licence/exception text once.
It has sorted coordinates and text sections, UTF-8 output, and no time or
git stamp. The task always revalidates POMs and mappings; tests under
`buildSrc` exercise missing, unknown, inherited and stale licences, XML
hardening, the isolate pin and deterministic output:

```bash
./gradlew :buildSrc:cleanTest :buildSrc:test
```

DuckDB validation fails closed with these message prefixes (details name the
extension, path or identifier): `DuckDB checksum coverage mismatch:`,
`Invalid DuckDB checksum entry for core v<version>:`, `Duplicate DuckDB checksum entries:`,
`DuckDB commit annotations mismatch:`, `Invalid DuckDB commit annotation:`,
`Duplicate DuckDB commit annotation:`, `DuckDB licence inventory mismatch:`,
`DuckDB licence commit mismatch for <name>:` and `Unknown DuckDB component licence:`.
Malformed Dockerfile declarations fail as
`Dockerfile must declare exactly one DUCKDB_CORE_VERSION`,
`Invalid DUCKDB_CORE_VERSION:`,
`Dockerfile must declare exactly one DuckDB extension loop` or
`Duplicate or empty DuckDB extension names:`.
The version catalog's `duckdb-jdbc` is the one hand-edited DuckDB version (#781); the
read refuses any other site that disagrees with it as
`Invalid catalog duckdb-jdbc version:`,
`DUCKDB_CORE_VERSION <arg> is not the core of the catalog's duckdb-jdbc <jdbc>` (the ARG
must be the catalog version's first three components),
`DuckDB reviewed licence tag is not core v<version> for <name>:` (the inventory's
`duckdb/duckdb/tree/v…` tag) and
`DuckDB closure row names core <x>, not v<version>, for <name>:` (a `duckdb` or
`duckdb/*` closure row).
A needed text absent from `gradle/licenses` fails as `Missing vendored licence text:`.
Re-pin the core ARG, checksum/commit manifest and reviewed licence inventory together;
see [Deployment §3.1](docs/deployment.md#31-docker-image).

Build-generated notices describe the graph that was packaged. Drivers
mounted later through `lib/` require their own notices.

#### Vendored browser-asset notices

```bash
./gradlew :modules:web:generateVendoredAssetNotices
```

The offline task reads `modules/web/src/main/resources/static/vendor/design-system/vendor-manifest.json`
and each third-party block's `license_file`, relative to `static/`. It writes
`modules/web/build/generated/vendored-asset-notices/THIRD-PARTY-NOTICES.txt`.
Web `processResources` packages this at `static/vendor/THIRD-PARTY-NOTICES.txt`,
served at `/vendor/THIRD-PARTY-NOTICES.txt` by the existing public static-resource
handler. `websiteExportAssets` also copies it to
`modules/web/build/website-export/vendor/THIRD-PARTY-NOTICES.txt`.
These browser notices supplement the Maven/image notices above.

The inventory and full upstream licence sections are sorted by manifest block,
UTF-8, with no time or git stamp. Sections preserve upstream text after CRLF-to-LF
normalisation and trimming. The owner-authored `design-system` starter and
`datapipelines-dashboard-runtime` are listed separately as own code; their exemption
is an explicit task input in `modules/web/build.gradle.kts`.

To vendor another asset, add its manifest block and upstream licence file; the
inventory and sections update automatically. Record the exact release source in
`source`. Fetch the licence from the exact pinned upstream release's URL, run
`sha256sum` on that file, and write `license_file_source` and `license_file_sha256`
together in the same edit when adding or refreshing the licence; the build refuses a
third-party block without it. The checksum is
lowercase hexadecimal SHA-256 of the raw file bytes, before CRLF normalisation or
trimming; the build verifies it offline and never fetches the licence. Preserve
copyright lines and existing bundle hashes. MIT, ISC, 0BSD and OFL-1.1 are the
currently used allowlist; a new licence family requires an inspected phrase check
and offline fixtures in `VendoredAssetNotices`, with no download during the build.

The guard refuses these conditions (the block name identifies the input to fix):

- `Missing <key> for vendored block <block>`: a required `license`, `license_file`,
  `version` or `source` is absent or blank.
- `Missing license_file_sha256 for vendored block <block>`: no licence checksum is declared.
- `Missing license_file_source for vendored block <block>`: no upstream licence URL is recorded.
- `Invalid license_file_source for vendored block <block>: <value>`: the value is not an
  absolute `https://` URL with a host; the build parses it as a string and never fetches it.
- `Licence checksum mismatch for vendored block <block>: <path> expected <declared> actual <computed>`:
  the raw file bytes differ from the declared lowercase checksum.
- `Unknown licence <id> for vendored block <block>`: an unreviewed licence family.
- `Missing or blank licence text for vendored block <block>: <path>`: no usable file.
- `Wrong licence text for vendored block <block>: expected <id>`: the distinguishing
  licence phrase is missing (ISC also requires its copyright condition).
- `Invalid license_file for vendored block <block>: <path>`: the path is not under
  `vendor/`, or has empty, dot or parent segments; filesystem escapes, including
  symlinks, fail as `Licence path escapes vendor directory: <path>`.
- `STALE vendored licence allowlist entries (matched no block): <ids>`: remove an
  unused allowance deliberately rather than silently retaining it.
- `STALE first-party blocks: <blocks>`: an own-code exemption no longer exists.

Offline renderer fixtures live in `buildSrc/src/test/kotlin/VendoredAssetNoticesTest.kt`;
`VendoredNoticesAuditTest` checks the generated classpath file against every real
third-party manifest block and licence text. The buildSrc command above runs its
fixtures; the web tests exercise the packaging boundary.

#### Dependency vulnerabilities (OSV-Scanner)

```bash
./scripts/vuln-scan.sh    # scans every committed gradle.lockfile
```

Exit codes — the contract callers script from (the scanner's own codes are
remapped INSIDE the script, never propagated raw; the offline sentinel is
shared with `gate.sh` via `scripts/lib/scan-tools.sh`):

- `0` — scan ran, no findings
- `1` — scan ran, vulnerabilities found
- `2` — scan did NOT reach a verdict, cause named: scanner error while
  online; preflight classified the environment as broken (curl missing,
  TLS/CA failure); install-side failure of the pinned scanner (download
  failure, missing checksum entry, **SHA256 mismatch — a tampered binary is
  a supply-chain failure, never a scan result**); unsupported platform; or
  no committed lockfiles. (These paths must never exit 1, which means
  "findings".)
- `200` — skipped: offline (fail-soft; connection-level failures only —
  connection refused, DNS — and a curl *timeout* only after one retry at a
  longer budget, so a slow-but-online box cannot silently skip the scan)

osv-scanner (pinned in the script, downloaded into the **machine-level scanner
cache** and SHA256-verified against the release manifest) checks the
resolved dependency set — the lockfiles, direct and transitive — against
the OSV database. Ignores live in `osv-scanner.toml`; every entry needs a reason +
date comment and an `ignoreUntil`. `scripts/gate.sh` runs the scan as its final
stage; exit 200 warns and does NOT fail the gate (the scan is meaningless
without osv.dev — the skip is printed with the script's own WARNING lines,
never silent); exits 1 and 2 fail it.

**Where the scanners live (#193).** All five tools (osv-scanner,
gitleaks, trivy, helm, kubeconform) install through `scan_tools_dir` in `scripts/lib/scan-tools.sh`:

- `SCAN_TOOLS_DIR` (env), when set — an absolute path, or a path relative to
  the repo root. `SCAN_TOOLS_DIR=./.tools` is the pre-#193 per-checkout layout
  (still git-ignored), for anyone who wants a checkout-private copy.
- otherwise `${XDG_CACHE_HOME:-$HOME/.cache}/datapipelines/tools/<tool>/` —
  ONE cache per machine, shared by every checkout and worktree. A lane
  worktree no longer starts cold, so a GitHub outage cannot turn a green build
  into a red gate once the machine has downloaded the pinned version once.
  CI sets nothing and caches under the runner's `$HOME`.

Installs are serialized and reader-safe (828b, corrected in #828 round 4):
every install runs under a per-tool lock (`flock -w 120`: the wait for ONE
acquisition is bounded, a timeout exits `2`, no verdict; nothing bounds how
long a holder keeps the lock, and waiters are not served in order), so
concurrent pre-gates on a cold cache cannot download over each other (#836).
An installer that waited for the lock RE-CHECKS its cache predicate under it
and skips the redundant reinstall when a concurrent installer already
published the tool. A binary is runnable the moment it is published: the mode
is set on the download's private part file before the rename that publishes
it, and tar-extracted binaries are chmod 0755 and renamed into place by
`scan_tools_publish_binary` together with a per-binary `.sha256` sidecar that
names the PUBLISHED file (the versioned name the per-run check asks for, not
the extracted `gitleaks`/`trivy`). Every `scan_tools_ready` call, warm or
cold, verifies INSIDE the per-tool hold and the scan itself runs outside it:
the ready call takes the lock, only then evaluates the cache predicate (a miss
is cold; a predicate that errors exits `2`), and on a warm cache runs the
per-run verification in that hold — osv-scanner: pin + manifest (below);
gitleaks and trivy: the per-binary sidecar, a check they did not have before
828b; helm/kubeconform: pin + tarball manifest. On a miss it releases the
hold and calls the installer, which takes the lock itself, re-checks and
verifies in its own hold. The cost of a warm run is one lock acquisition per
ready call and, inside the hold, the predicate (two file tests) plus the
tool's own hooks: OSV, Helm and kubeconform hash a manifest against its
in-repo pin and then the payload against the manifest; gitleaks and trivy hash
the binary against its sidecar. A cold call takes the lock twice (so it can
wait twice), and `helm-check.sh` makes two ready calls in a run. Every hook
runs in its own subshell through `scan_tools_run_hooks`, whose first failure
exits `2`: a ready call returns 0 or the script exits, even when a caller
tests the call. Two limits remain. A binary and its manifest or sidecar are
published by two renames, so the pair is not atomic: only a reader that goes
through `scan_tools_ready` is protected, and a process that executes a cached
path without it is outside the guarantee. And between a ready call's return
and the execution, an installer of ANOTHER version of the same tool may prune
this one (`scan_tools_prune`). `scripts/lib/scan-tools.sh`'s self-test pins
each behavior with seven named cases (concurrent-installs,
reader-outside-lock, publish-is-runnable, verify-under-lock,
publish-stops-at-rename, warm-ready-holds-lock,
sidecar-names-published-file) and a final assertion that the run's fallback
cache root is private and empty; they force their interleavings with
fixture-server parks and handshakes observed on the lock, not timing races,
and the mode is observed at the rename itself, not by sampling. They run
under `./scripts/pregate.sh --self-test`, which `scripts/gate.sh` and CI
call; a bare `./scripts/pregate.sh` does not run them.

osv-scanner's release manifest is cached beside the binary
(`osv-scanner-<version>-<os>-<arch>.SHA256SUMS`) and the binary is
**re-verified against it on every run**, not only at install. Since #198 the
manifest's own SHA-256 is **pinned in the script** beside
`OSV_SCANNER_VERSION` (`OSV_SCANNER_SUMS_SHA256`, computed from a fresh
download of the release page) and the manifest is checked against that pin
before it is used — every run — closing the trust-on-first-use hole a
compromised release page used to have: a swapped binary fails the manifest
verify, a swapped manifest fails the pin, and either refusal is exit `2`.
The three outcomes, each proven from a fresh worktree (lane 188's evidence):

| situation | result |
|---|---|
| cache warm (binary + manifest present, hashes match) | the scan runs — no download at all, online or not-GitHub-only |
| offline, cache cold | exit `200` (`skipped-offline`), with a WARNING naming the missing binary path and the release URL it would have fetched; `gate.sh` counts the skip and prints those lines |
| cached binary does not match its manifest (corrupted, swapped) | exit `2` — both hashes printed, the binary deleted so the next online run re-installs; never a skip, never `1` |
| cached or downloaded manifest does not match the in-repo pin (#198) | exit `2` — the pinned and actual hashes printed, the manifest deleted so the next online run re-downloads it; never a skip, never `1` |

Offline with a warm cache still exits `200`: the preflight is against osv.dev,
which the scan needs; the cache only removes the *GitHub* dependency.

**Bumping osv-scanner (§10.2's procedure, #198).** One commit carries BOTH
edits: the new `OSV_SCANNER_VERSION` and the refreshed
`OSV_SCANNER_SUMS_SHA256`. To compute the pin: download the new release's
`osv-scanner_SHA256SUMS` from
`https://github.com/google/osv-scanner/releases/download/<version>/osv-scanner_SHA256SUMS`,
run `shasum -a 256` on it, and record the value (with the date) beside the
version. Never bump the version alone — the pin would refuse every manifest
the new release serves, and the scan would fail as exit `2` until the pin is
refreshed.

**Bumping helm (#411).** `scripts/helm-check.sh` pins its helm binary the same
way — one commit carries BOTH edits, the new `HELM_VERSION` and the refreshed
`HELM_SUMS_SHA256`. To compute the pin: download the new release's checksum
file, `https://get.helm.sh/helm-<version>-linux-amd64.tar.gz.sha256sum` (helm
publishes one `.sha256sum` PER PLATFORM ASSET, not one combined manifest like
osv-scanner), run `shasum -a 256` on it, and record the value (with the date)
beside the version. Never bump the version alone — the pin would refuse every
checksum file the new release serves, and the chart render would fail as exit
`2` until the pin is refreshed. helm-check is NOT a fourth scanner script: it
borrows the install helpers below and their exit-`2` tooling contract, but its
own exit `1` means a chart check failed (a render verdict), never a scan
finding.

**Bumping kubeconform (#712).** `scripts/helm-check.sh` validates every
successful render with a pinned kubeconform. As with helm, one commit carries
BOTH edits: the new `KUBECONFORM_VERSION` and the refreshed
`KUBECONFORM_SUMS_SHA256`. To compute the pin, download the new release's
`CHECKSUMS` from
`https://github.com/yannh/kubeconform/releases/download/<version>/CHECKSUMS`
(one multi-platform manifest, like osv-scanner's), run `shasum -a 256` on it,
and record the value (with the date) beside the version. The schemas are pinned
separately, by commit, in `KC_SCHEMA_CORE` (yannh/kubernetes-json-schema) and
`KC_SCHEMA_CRDS` (datreeio/CRDs-catalog), with `KC_KUBERNETES_VERSION`. Bump them
together: read each repository's current commit, confirm that
`v<k8s-version>-standalone-strict/networkpolicy-networking-v1.json` and
`monitoring.coreos.com/servicemonitor_v1.json` exist at that commit, then run
the script. A schema that cannot be fetched exits `2` (tooling), never a chart
verdict.

The shared install helpers in `scripts/lib/scan-tools.sh` (download, SHA256
verify) exit `2` on failure for **all five** tools —
secret-scan (`1` = leaks found) and container-scan (`1` = trivy finding)
publish the same distinction between a findings verdict and a tooling
failure, so an install-side breakage can never masquerade as a scan result
in any consumer's branching. Each script's ERR trap (`set -E`) is inherited
by its shell functions, so the same `2` covers unhandled failures inside
the install functions too (mkdir/tar/mv/chmod — a full or read-only disk
is "no verdict", not "leaks found"; 014/F2).

#### Secret scanning (gitleaks)

```bash
./scripts/secret-scan.sh            # full-history scan
./scripts/secret-scan.sh --staged   # staged changes only (what the hook runs)
./scripts/install-hooks.sh          # one-time: point git at .githooks/
```

gitleaks (pinned in the script, same verified-download pattern) scans the full
history or just staged changes. `install-hooks.sh` sets plain git
`core.hooksPath` to the committed `.githooks/` directory — no hooks framework —
so the pre-commit hook blocks staged secrets. The allowlist is `.gitleaks.toml`;
entries are SECRET-targeted and path-scoped with `condition = "AND"`
(suppression requires the triaged file AND the extracted secret, so a real
secret co-located with an allowlisted token still fires), each with a reason +
date comment, and the config EXTENDS the gitleaks default ruleset (a bare
custom config silently replaces it — that mistake was made and caught here).
CI runs the full-history scan and `scripts/secret-scan-selftest.sh` on every
push to `main`/`next` and every pull request (`.github/workflows/secret-scan.yml`);
`secret-scan` is the required check on `main` (the owner adds it to the ruleset
before the first promotion). The pre-commit hook remains the local staged-change
check. Full-history scans use Git mode only (#686): directory scans can skip an
entire path despite an AND allowlist. The self-test proves default-rule detection,
admission of a triaged fixture, and detection of a different generated value on
the same line at the same path. A finding in a committed test fixture is triaged
with a path + exact-value allowlist entry, never by reshaping the fixture's history.

#### Container scanning (trivy)

```bash
./scripts/container-scan.sh                  # Dockerfile config scan + production image scan
./scripts/container-scan.sh --config-only    # Dockerfile config scan only
```

trivy (pinned in the script, same verified-download pattern) scans the
Dockerfile for misconfigurations and the locally-built production image for
package CVEs, then the egress proxy image deploy/compose.yml pins. Baseline
exceptions live in `.trivyignore` (the production image and the config scans)
and `.trivyignore.egress-proxy` (the proxy image only, so one image's triage
never suppresses the other's findings), each with a reason + date
comment AND an `exp:` expiry per entry — an expired entry fails the scan
again, so baselines get re-triaged instead of rotting (same discipline as
`osv-scanner.toml`'s `ignoreUntil`). Anything NOT ignored exits 1, so new
findings fail. trivy's findings verdicts are captured and re-exited
deliberately (`0` clean / `1` findings; anything else is a trivy error →
`2`, no verdict) — a bare invocation under the script's ERR trap used to
convert a real finding into "tooling failure" (014/F1); note trivy itself
exits 1 for FATAL errors too, so its output is the tiebreaker. We do not
chase base-image CVE zero — record the count, fix what a base-image bump or
an obvious Dockerfile change resolves cheaply.
trivy 0.74 has no docker-compose scanner, so `deploy/*.yml` is not covered.
First run needs network (vulnerability DB download); the image scan needs a
Docker daemon.

#### Architecture guards (Konsist)

Layering rules as ordinary unit tests (module-structure.md §7.8):
`RequiredScopeKonsistTest` in `modules/web` and `ArchitectureGuardTest` in
`tests/integration-tests` (no field injection; `@Transactional` only on
`@Service`-stereotyped types, interfaces included). They run with the normal
`test` task — no separate command.

Since #217, `ArchitectureGuardTest` also holds the transports to approved entry
points: a web controller or MCP tool reaches a repository only through the
inventoried direct reads in the test (new pairs fail by name, stale ones too,
so the list only shrinks), never opens raw JDBC, and never names a scheduled
job's service; `@Scheduled` lives only in the three approved scheduling files.

#### Security assurance: the gate's stage and the mutation runner

The [security-assurance record](docs/superpowers/specs/2026-09-24-security-assurance-design.md)
(#217, ratified 2026-09-24) makes the local merge gate its enforcement point (owner
decision P1: direct push). Its tests and its mutations are two separate instruments.

**The gate's `security-assurance` stage** (`scripts/gate.sh`, after the buildSrc
tests). It runs four classes of `tests/integration-tests` alone, forced (`--rerun`),
with their own log (`.gate-logs/security-assurance.log`) and a verdict line of their
own:

- `EntryInventoryE2eTest` — every registration the running app holds matches auth.md
  §8.6's inventory, both ways, and every handler is placed on §7.6 or §8.6.2;
- `PublicContractE2eTest` — every `PublicPaths` glob's row, probed anonymously;
- `PermissionSeamE2eTest` — one permission at a time through the test-only resolver seam;
- `PackagedResolverTest` — the built jar packages exactly one `PermissionResolver`.

The verdict is read from the JUnit XML, not the exit code. A class with no result file,
zero tests or a skip fails the stage: Gradle exits 0 when one `--tests` filter of
several matches nothing, and the XML is the only thing that notices. The full build
has already run these classes; the stage gives them a line nobody can lose among
thousands. CI's sharded integration legs (`integration-shard` 1..3, summarized by the
`integration` verdict job) re-run them cold.

**The mutation runner** (`scripts/security-mutations/`). Ten curated defects (record §9,
B6), each a literal sed pair in one production file, and each naming the ONE test that
must go red:

```bash
# From a disposable worktree under .claude/worktrees/, on a branch that is not main,
# with a clean tree (the runner refuses anything else):
./scripts/security-mutations/run.sh --self-check   # it fails a mutation no test detects
./scripts/security-mutations/run.sh                # all ten; or: run.sh 03 07
```

For each mutation it applies the pair and runs the class alone. It demands RED on the
named test; a compile error or a missing result file counts as no verdict, never as a
detection. It then reverts with the inverse pair, never `git checkout --`, demands a
byte-identical tree and runs the class GREEN. `build/security-mutations/summary.md`
records the base SHA, the patch hash, the failing assertion, the load and the duration.
A class that stays green fails the run with `mutation NN not detected`.

When it runs: **never per PR.** The `security-mutations` workflow runs it weekly and on
demand. Run it by hand when a change touches `modules/auth`, `ScopeInterceptor`, the MCP
dispatcher or `PublicPaths`. The ten took about three minutes on the dev box
(2026-09-24). A new guard still ships with its own falsification when it is written;
the mutations re-prove the existing guards over time. Between weekly runs,
`SecurityMutationAnchorsTest` (in `modules/auth`) guards the anchors themselves at every
build — each mutation's FROM still matches its target exactly once and its named test
class and test still exist; it runs no mutation, so a green guard is not a detection
claim.

The ASVS 5.0.0 Level 2 evidence index — which guard stands behind which requirement
family, and which rows are manual or outstanding — is
[security-assurance.md](docs/security-assurance.md).

---

## 11. Project Structure

```
datapipelines/
├── DEVELOPMENT.md              ← you are here
├── settings.gradle.kts
├── build.gradle.kts
├── gradle/libs.versions.toml   ← dependency versions (single source of truth)
├── docs/                       ← specifications — see docs/README.md for the index
│   ├── README.md               ← spec index (start here)
│   └── SPEC-REVIEW-2026-08.md  ← ratified cross-doc decisions D1–D15 (permanent record)
├── deploy/
│   ├── compose.yml             ← reference production compose
│   ├── compose.local-build.yml ← override: build the image from this checkout
│   ├── compose.laptop-infra.yml ← local dev infra only (Postgres + Redis)
│   ├── env/defaults.env        ← TRACKED settings: every non-secret variable, one file
│   ├── secrets.env.example     ← TRACKED template: names every variable you may set
│   └── secrets.env             ← git-ignored credentials (scaffolded by app.sh)
├── scripts/
│   ├── sync-design-system.sh   ← copies design system CSS from ../design-system-starter (§5)
│   ├── docs-audit.sh           ← mechanical doc consistency check (§10.1); must exit 0
│   ├── gate.sh                 ← Gate A: clean/build/build cycles (browser suite excluded — CI's) + buildSrc guard tests + security-assurance + vuln-scan + docs audit (242a: docsExport first)
│   ├── install-hooks.sh        ← one-time: point git's core.hooksPath at .githooks/
│   ├── secret-scan.sh          ← gitleaks secret scan (full history / --staged for the hook)
│   ├── vuln-scan.sh            ← OSV-Scanner over the committed lockfiles (§10.2)
│   ├── container-scan.sh       ← trivy config + image scan (§10.2)
│   ├── compose-env-audit.sh    ← env contract: application.yml ⇄ compose ⇄ the two env files (on every build)
│   ├── compose-argv-secrets-audit.sh ← no secret VALUE on any compose service's argv (#196; on every build)
│   └── lib/
│       └── scan-tools.sh       ← shared pinned-scanner install/verify machinery (sourced)
├── modules/
│   ├── typesystem/             ← canonical types, per-dialect mappers
│   ├── pipeline-contract/      ← pipeline model, validation
│   ├── templates/              ← Freemarker integration
│   ├── datasources/            ← connection registry, dialect adapters
│   ├── staging/                ← H2 per-request lifecycle
│   ├── dag/                    ← DAG data structure + executor
│   ├── auth/                   ← OIDC, JWT, API keys, scopes
│   ├── mcp-server/             ← MCP transport + tools
│   ├── web/                    ← REST controllers, Thymeleaf UI, SSE
│   └── app/                    ← Spring Boot main, config, Flyway migrations
└── tests/
    └── integration-tests/      ← cross-module integration tests
```

---

## 12. Common Issues

### "Port 8080 already in use"

Another process is using port 8080. Either kill it or change the app port:
```bash
./gradlew bootRun --args='--server.port=8090'
```

### "Flyway migration failed"

First look at what the log says, because two different failures end here.

**"Invalid configuration — startup refused", or "Metadata database logins refused before any
migration ran".** Nothing was migrated and nothing was lost: the app stopped before touching the
database, because a login it needs is missing, wrong or not set up yet. The message names it. Fix
the credentials in `deploy/secrets.env` (§4) and run the provisioning step (§2), then start again.
The same goes for `password authentication failed`: the credentials are wrong, the data is fine.

**"Migration of schema … failed", "Detected failed migration", a checksum mismatch.** This one is
a dirty migration state, usually from switching between branches. On a throwaway dev database,
and only there, start over. **This deletes the dev database and everything in it:**
```bash
docker compose -f deploy/compose.laptop-infra.yml down -v
docker compose -f deploy/compose.laptop-infra.yml \
  --env-file deploy/env/defaults.env --env-file deploy/secrets.env up -d
```

### "OIDC login redirect_uri mismatch"

The redirect URI in your Google/Microsoft app registration must exactly match:
- Google: `http://localhost:8080/login/oauth2/code/google`
- Microsoft: `http://localhost:8080/login/oauth2/code/microsoft`

### "Design system CSS not found"

You haven't synced the design system:
```bash
cd ../design-system-starter && npm install && npm run build && cd -
./scripts/sync-design-system.sh
```

### "Testcontainers tests fail"

Docker must be running. Testcontainers spins up containers for each integration test:
```bash
docker info    # should return server info, not "Cannot connect to the Docker daemon"
```

---

## 13. Git Workflow

```bash
# Create a feature branch
git checkout -b feature/add-duckdb-staging

# Make changes, commit
git add .
git commit -m "Add DuckDB as staging engine option"

# Run full verification before pushing
./gradlew verify         # lint + test + build
./scripts/docs-audit.sh  # required if the change touches docs/ or DEVELOPMENT.md (§10.1)

# Push and create PR
git push -u origin feature/add-duckdb-staging
gh pr create --title "Add DuckDB staging" --body "..."
```

**No AI attribution in commits** (per project rules). Commit messages follow conventional format or the existing repo convention.

---

## Appendix: Quick Start (One-Liner Setup)

For someone with just Docker running — no OIDC client needed (local login, [auth.md §5A](docs/auth.md#5a-local-password-accounts-optional)):

```bash
git clone <repo-url> datapipelines && cd datapipelines && \
./app.sh --scaffold && \
nano deploy/secrets.env && \                   # your DATAPIPELINES_AUTH_BOOTSTRAP_ADMIN_EMAIL (§4)
docker compose -f deploy/compose.laptop-infra.yml \
  --env-file deploy/env/defaults.env --env-file deploy/secrets.env up -d && \
cd ../design-system-starter && npm install && npm run build && cd - && \
./scripts/sync-design-system.sh && \
set -a && . deploy/env/defaults.env && . deploy/secrets.env && set +a && \
./gradlew :modules:app:bootRun
```

Then sign in at `http://localhost:8080` as the address you put in `DATAPIPELINES_AUTH_BOOTSTRAP_ADMIN_EMAIL`, with the `DATAPIPELINES_AUTH_LOCAL_BOOTSTRAP_PASSWORD` the scaffold generated (one-time — you set a new password on first login). Edit the address BEFORE the first boot: the seed fires once, at row creation. To use an OIDC provider instead, put its credentials in `deploy/secrets.env` (§3).

Sign-in asks for no authenticator here, because the app is local, in the `development` posture and on a loopback
`DATAPIPELINES_AUTH_BASE_URL`. To test the authenticator steps, set `DATAPIPELINES_AUTH_MFA_REQUIRED=true` in
`deploy/secrets.env` and restart ([auth.md §5B](docs/auth.md#5b-management-authenticator-mfa-1237)). Test JVMs always
require it: `CommonConventionsPlugin` sets that variable for every test task, and a test of the local case overrides it.

Then open `http://localhost:8080/login`.
