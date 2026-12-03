# The dashboard relay in Kotlin and Spring

This folder is a **dashboard relay** for a host application written in Kotlin on Spring WebFlux: the backend that
relays the four dashboard runtime routes, and (optionally) the client's public files, to Datapipelines behind a key
the browser never sees. The contract it follows is `docs/dashboard-relay.md` in the Datapipelines repository. It is
**an example, not a product**: a team copies the folder, sets its own settings, and replaces the two marked places
below with its own sign-in and its own per-dashboard authorization. The Node example (`examples/dashboard-proxy/`)
is the same relay in JavaScript, with the same settings.

It is built and tested on **Spring Boot 4.1.3** (Spring Framework 7.0.11, Reactor Netty 1.3.9), Kotlin 2.4.21,
Gradle 9.7.0 and JDK 21. Its Spring Framework must stay at **7.0.9 or later**: the public advisories
GHSA-j9f9-w8pj-32f8 and GHSA-9qf2-26p9-2q2q affect `spring-webflux` below it. The Datapipelines repository's own
checks refuse a lock file of this folder that holds an older `spring-webflux`.

## First: who may call, and which dashboards

The two places a host replaces are interfaces in `CallerAndAccess.kt`, wired in `RelayApplication.kt`. Both are
`suspend` functions, so a host can await its own sign-in and its own lookup without blocking an event loop:

- **`CallerResolver.caller(exchange)`**: who is calling, once, when the request arrives (R22). It is given the whole
  `ServerWebExchange`, so it can read the person the host's sign-in put on it (`exchange.getPrincipal()`, below). The
  example's `ExampleHeaderCallerResolver` has two modes (set `RELAY_SIGN_IN`): `header` reads the caller from the
  `X-Example-User` request header; `none` admits every caller. **This is not security**: anyone can send that header.
  A real host replaces it with its own sign-in and returns null when nobody is signed in. The example adds no Spring
  Security of its own, so that nothing here looks like a real sign-in.
- **`DashboardAccess.mayOpen(caller, dashboardId)`**: whether this person may open this dashboard. The example's
  `AllowListDashboardAccess` checks the `RELAY_ALLOWED_DASHBOARDS` list. A real host replaces it with its own lookup.
  A refusal is the same 404 as an unknown id (R4).

## Your sign-in and forged requests

- **A sign-in that rides a cookie needs forged-request protection on the POST routes (R5).** When your sign-in is a
  session cookie, a browser can send that cookie with a request another site's page starts (how far the cookie's
  `SameSite` attribute stops it differs between browsers: do not rely on it alone), so that page could make a
  signed-in person's browser send the relay's three POST routes (`parameters`, `visualizations` and a refresh's
  `abort`). Protect them with your application's usual check against forged cross-site requests (a token your own
  pages send, as Spring Security's CSRF protection does). **The relay does not supply this check.**
- **This example's header sign-in does not need it.** The caller is read from the `X-Example-User` request header. A
  page of another site cannot make the browser add that header to a request the page starts: a plain form or link
  sends no custom header, and a script's cross-origin request with one is refused by the browser's preflight unless
  the relay answers it, which it does only for `RELAY_ALLOWED_ORIGIN` (R25). (The header is still not a sign-in: see
  above.)
- **Where your sign-in and that check run: before the relay.** By default the relay's filter is first of all, before
  any filter of yours, so your sign-in would run after the relay has already answered. A host whose sign-in or
  forged-request check is a filter sets **`relay.filter-order`** in its own configuration to a number after that
  filter's order. Spring Security's filter chain in a WebFlux application is registered at order **-100**
  (`WebFluxSecurityConfiguration.WEB_FILTER_CHAIN_FILTER_ORDER`, read in the sources of `spring-security-config`
  7.1.3, the version Spring Boot 4.1.3 manages, from Maven Central on 2026-12-03), so with it `relay.filter-order: 0`
  puts the relay after it. Your `CallerResolver` then reads the person your filter established, for example
  `exchange.getPrincipal<Principal>().awaitSingleOrNull()?.name`.
- **What stays yours, and what stays the relay's.** Yours: the sign-in itself, the forged-request check on the three
  POST routes, and the per-dashboard rule (`DashboardAccess`). The relay's, whatever order you give it: the four
  routes' answers are still never compressed, cached or wrapped by your stack (R15), and the key never leaves the
  server. A request your filter refuses never reaches the relay: no upstream call, no stream place, and no line in the
  relay's request log (your own log has it).

`HostSignInOrderTest` runs each of these: a host filter at -100 that refuses a POST without its token (the host's
answer reaches the browser; the relay makes no upstream call and takes no place), a host sign-in that puts a person
on the exchange and a `CallerResolver` that reads it, and the same host with the default order, where the relay
answers before either filter runs.

## Settings

Every setting is read from the environment variable of the same name as the Node example's, through
`src/main/resources/application.yml`, and checked when the application starts. A missing or invalid setting ends the
start with Spring Boot's failure report, whose description names the setting and never its value (R6).

| Setting | Required | Default | What it does |
|---|---|---|---|
| `DP_BASE_URL` | yes | — | The Datapipelines origin to serve from (an `http://` or `https://` origin). |
| `DASHBOARD_KEY` | yes | — | The `dashboard`-kind API key (minted on the Keys page). Sent server-side only, never printed. |
| `RELAY_SIGN_IN` | yes | — | `none` (every caller admitted) or `header` (read the caller from `X-Example-User`). |
| `RELAY_ALLOWED_DASHBOARDS` | yes | — | A comma-separated list of dashboard ids, or `*` for every dashboard the key covers. |
| `PORT` | no | `8080` | The port to listen on; `0` lets the system pick one. (Spring Boot's `server.port`.) |
| `RELAY_BASE_PATH` | no | (empty) | The mount path `B` the relay is served under, e.g. `/dp`. |
| `RELAY_ALLOWED_ORIGIN` | no | (unset) | One exact HTTP(S) origin for cross-origin pages; unset = no cross-origin answer at all. |
| `RELAY_CLIENT_FILES` | no | `off` | `off` (the client's files stay the relay's 404) or `on` (serve them, below). |
| `RELAY_MAX_STREAMS` | no | `100` | The most open streams at once; beyond it the relay answers 503. |
| `RELAY_MAX_BODY_BYTES` | no | `262144` | A POST body above this is refused 413 before any upstream call. |
| `RELAY_CONNECT_MS` | no | `5000` | How long the upstream may take to connect (TLS handshake included). |
| `RELAY_HEADERS_MS` | no | `60000` | How long the upstream's answer may take to send its headers. |
| `RELAY_ANSWER_MS` | no | `60000` | The whole-answer deadline for the three non-stream routes and the files. |
| `RELAY_SILENCE_MS` | no | `60000` | The stream's silence limit, and how long a browser may take a written piece. |
| `RELAY_UPSTREAM_CA_FILE` | no | (unset) | A PEM file of the certificates to trust for an `https` upstream, instead of the JDK's own trust store. Verification is never turned off. |

One more setting is not read from the environment, because only a host application has filters to order the relay
among: **`relay.filter-order`**, set in the host's own Spring configuration. Empty (the default) puts the relay's
filter first of all; otherwise it is a whole number, the filter's order (lower runs earlier). Anything else ends the
start naming `relay.filter-order`. See "Your sign-in and forged requests".

## Running it

From the Datapipelines repository, with its Gradle wrapper:

```
DP_BASE_URL=https://dp.example.co DASHBOARD_KEY=<the dashboard key, from your secret store> \
RELAY_SIGN_IN=header RELAY_ALLOWED_DASHBOARDS='*' \
./gradlew -p examples/dashboard-relay-spring run
```

After copying the folder elsewhere it is a complete Gradle project with no wrapper of its own: run
`gradle wrapper --gradle-version 9.7.0` once in it (any installed Gradle 9 makes the wrapper), then `./gradlew run`.
Its dependencies are pinned by `gradle.lockfile` and their checksums by `gradle/verification-metadata.xml`; to change a
dependency, run `./gradlew dependencies --write-locks` and
`./gradlew --write-verification-metadata sha256 help` from an empty Gradle user home, and read the change.

## In your own application

The relay is one `WebFilter` (`RelayFilter`) and the beans in `RelayApplication.kt`. Copy the package, register the
beans in your own configuration with your own `CallerResolver` and `DashboardAccess`, and set `RELAY_BASE_PATH` to the
path the relay is mounted under. Requests under that path are the relay's; every other request goes on to your own
handlers untouched. By default the filter runs before your other filters (`relay.filter-order`, above, moves it after
your sign-in), and it answers the relay's paths itself, so none of your filters, compression, caching or error pages
touch the relay's answers (R15). `RelayExceptionHandler` answers an unexpected error under the base path with
`proxy.failed`, never with your error page.

## What the relay answers by itself

The relay's own answers use the product envelope in its smallest form
(`{"error":{"code":…,"message":…,"details":{}}}`), with these codes and no others (`RelayContract.kt`):

| Code | Status | When |
|---|---|---|
| `proxy.not_found` | 404 | a path or method outside the four routes, a non-UUID id, a query string, or a dashboard outside the allow-list |
| `proxy.unauthenticated` | 401 | nobody is signed in |
| `proxy.body_too_large` | 413 | a POST body above `RELAY_MAX_BODY_BYTES` |
| `proxy.busy` | 503 | at the open-stream limit (with `Retry-After: 1`) |
| `proxy.upstream_unreachable` | 502 | Datapipelines cannot be reached, or its certificate did not verify |
| `proxy.upstream_invalid` | 502 | Datapipelines answered a redirect (the relay never follows one) |
| `proxy.upstream_timeout` | 504 | Datapipelines did not send its answer's headers in time, or a plain answer did not finish in time |
| `proxy.failed` | 500 | an unexpected relay failure |

## The client's files

With `RELAY_CLIENT_FILES=on` the relay answers `GET` and `HEAD` for exactly `B/js/datapipelines.js`,
`B/css/datapipelines.css`, the theme sheets and the fonts, and forwards them to Datapipelines **with no key** and no
sign-in: they are public and the same for everyone. Off by default. The files are never copied into the host's build:
the script and the server are one release.

## How it is built

The relay is written with Kotlin coroutines (`kotlinx-coroutines-reactor`): one request is one coroutine, from the
filter's entry to its one ending, and everything that runs beside it is a child of it that ends with it.

- `RelayFilter.kt`: a `CoWebFilter`, whose `filter` is a suspending function. The steps of the document's section 5,
  in its order, on the raw request target: the route, the caller and the access (both awaited), the stream place, the
  body (awaited, at most the limit), then the call. The request's coroutine runs on the event loop of the browser's
  connection, so its steps and its clocks never run at the same time as each other.
- `RelayRequest.kt`: the one ending (the document's "One ending"). The claim is one synchronous step under the
  request's own lock: the first claim wins, decides there between an envelope and a cut by whether the headers were
  sent, and cancels the request's work; every later claim does nothing. The winner's effects run in one `finally`
  that every exit reaches, a cancellation included, under `NonCancellable` and bounded (5 s for each wait): the
  upstream call is closed, the stream place is given back, the answer (envelope, preflight or cut) is sent, the
  pending writes are waited for, the release is reported with the bytes still held, and the one log line is written,
  even when the answer failed. So a request that ends while its body is still being read, or whose body fails, gives
  its place back and writes its line like any other (`EndingLifecycleTest`).
- `RelayCall.kt`: one relayed answer, from the upstream call to its ending. The headers are flushed when the
  upstream's headers arrive (R14); each piece is written to the channel and flushed alone. The next piece is read
  while the browser's channel is writable (its outbound buffer under Netty's high-water mark, 64 KiB by default); when
  it is not, the writer pauses: no read until every pending write has completed (R18). While paused, each completed
  write restarts the paused-writer deadline, the silence limit from that completion, so a browser that keeps taking
  pieces is never cut and one that takes nothing is cut one silence limit after its last completed write. Progress is
  counted per completed piece. At the resume the silence clock starts again from zero. After the upstream's end the
  same rule holds until every write is taken. The release reports the relay's own count of bytes written but not yet
  taken. The five clocks of the document's section 4 are coroutine time limits on the event loop: the connect,
  headers and answer clocks are child coroutines that wait (`delay`) and then claim the ending; the silence limit and
  the paused-writer deadline bound each read and each wait for a write (`withTimeoutOrNull`). When the
  browser leaves, a child coroutine watching the connection claims the ending, and the upstream call is closed at
  once (R16).
- `Boundaries.kt`: the thin adapters where a library is not suspending, each a small named function or class: the
  browser's channel (a write's Netty future as a `Deferred`, the connection's close as a suspending wait), the
  upstream body (a Reactor publisher read one piece per request, a request asked for before the subscription arrives
  kept), and the answer of `WebClient` awaited with its late body released.
- `UpstreamClient.kt`: `WebClient` on Reactor Netty, awaited. Redirects are not followed, nothing is decompressed,
  the certificate and the host name are verified. The client reports the dial and the usable connection (TCP
  connected, or the TLS handshake verified) to the call that asked for it, so the relay runs the connect clock itself.
- `RelayTaps.kt`: an observation seam that does nothing by default. The tests use it to write the checking tool's
  observation records.

Four things Spring and Reactor Netty do by default that this relay changes, each found on this build
(Spring Boot 4.1.3, Spring Framework 7.0.11, Reactor Netty 1.3.9, 2026-12-02) and each pinned by a test:

- Reactor Netty's client adds `User-Agent: ReactorNetty/1.3.9`, and an `Accept` for every type when none is set. R7
  allows neither, so `UpstreamClient` removes both on each request (`UpstreamRequestTest`).
- Reactor Netty's server takes a single `ByteBuf` sent after the headers as a whole answer and drops it. The relay
  writes each piece to the channel itself (`StreamTest`).
- A `HEAD` request's Spring response is a decorator; the relay unwraps it to reach Reactor Netty's own response
  (`ClientFilesTest`).
- `server.compression.enabled=true` compresses JSON answers by default. The relay turns compression off on each of
  its own answers, so a host may keep it on for its own pages (`HostStackAndCorsTest`).

## Tests

`./gradlew -p examples/dashboard-relay-spring check` runs every test. Each rule of the contract that this relay
implements has its test, against a stand-in Datapipelines on a local port and a plain socket as the browser:
`RoutingAndAccessTest` (R1 to R4, R22), `UpstreamRequestTest` (R7, R8), `UpstreamFailureTest` (R9, R10, the
certificate), `AnswerTest` (R11 to R13, R20, R21), `StreamTest` (R14, R16 to R19, R23), `ClientFilesTest` (S2 to S6),
`HostStackAndCorsTest` (R15, R25), `HostSignInOrderTest` (R5, the filter order), `EndingLifecycleTest` (R19 and R24 on
every ending, a body read that is cancelled or fails included) and `LogAndKeyTest` (R6, R24, and the key that never
shows). `PausedWriterTest` holds the paused writer's cases (R18, R10, R16) with a browser channel the test controls
and the coroutine test library's virtual time, so no case waits a real silence limit; it also measures the most one
stream holds against the 1 MiB bound.

`RelayCheckIntegrationTest` runs the checking tool (`examples/dashboard-relay-check/check.mjs`) against this relay
twice: the full profile with the tool's observation records, both certificate pairs, the client's files and an
origin; then the connect-limit probe. It needs Node 18 or later, the tool, and `openssl`; a missing one **fails** the
build, naming it. The tool's full profile can never exit 0, by its own design (the full run always owes the connect
probe's row, and the probe run always says it stopped after the probe), so each round is judged from the tool's JSON
by `RelayCheckJudge` (tested on its own by `RelayCheckJudgeTest`): no `FAIL`; every row `PASS` or `MANUAL` except the
connect timer; R16 passed **at once**; the backpressure, release and pause rows `PASS`; exactly the one incomplete
reason each round's design leaves.

**A copy of this folder outside the Datapipelines repository** has no checking tool beside it. There, and only there,
run `./gradlew check -PrelayCheckStandalone=true`: the integration class is skipped with that reason and every other
test runs (`openssl` is still required, for the certificate tests). Inside the repository the switch is refused: the
tool is here, so its rounds are required. Nothing in the repository sets it. `RelayCheckPrerequisitesTest` holds each
case.

## Running the checking tool against it

The tool's README (`examples/dashboard-relay-check/README.md`) is the guide. For this relay, with fast timers:

```
DP_BASE_URL=http://127.0.0.1:9361 DASHBOARD_KEY=relay-check-fake-key \
RELAY_SIGN_IN=header RELAY_ALLOWED_DASHBOARDS='*' RELAY_CLIENT_FILES=on \
RELAY_CONNECT_MS=100 RELAY_HEADERS_MS=300 RELAY_ANSWER_MS=300 RELAY_SILENCE_MS=300 \
PORT=18080 ./gradlew -p examples/dashboard-relay-spring run > /tmp/relay.log 2>&1

RELAY_CHECK_PROFILE=fast node examples/dashboard-relay-check/check.mjs --relay http://127.0.0.1:18080 \
    --sign-in-header 'X-Example-User: person-1' --log /tmp/relay.log --expect-client-files
```

The tool prints the rules a browser-side check cannot judge as `MANUAL` (the refusals and access decisions); this
relay's own tests above hold them.

## If you are on Spring MVC

This example was not built or run on Spring MVC, so this README gives no advice for it; the document's section 7.2
lists what was read about Spring MVC's asynchronous answers.

## Dependencies

Every version comes from Spring Boot 4.1.3's dependency management except Kotlin's, which follows the Kotlin plugin;
`gradle.lockfile` holds what was resolved. Release dates and the newest releases were read from Maven Central on
2026-12-02, and for the two coroutine libraries on 2026-12-03.

| Dependency | Version | Released | Newest release on the day read | Why |
|---|---|---|---|---|
| Spring Boot dependency management (`spring-boot-dependencies`) | 4.1.3 | 2026-11-19 | 4.2.0 | Every Spring, Reactor, Netty and test library version. 4.1.3 is the newest 4.1 release. |
| `spring-boot-starter-webflux` | 4.1.3 | 2026-11-19 | 4.2.0 | Spring WebFlux 7.0.11 on Reactor Netty 1.3.9, the server and `WebClient`. |
| `spring-boot-starter-webflux-test` (tests) | 4.1.3 | 2026-11-19 | 4.2.0 | JUnit Jupiter, AssertJ and Spring's test support. |
| Kotlin plugin, `kotlin-bom`, `kotlin-reflect` | 2.4.21 | 2026-10-08 | 2.5.0-RC2 (2.4.21 is the newest stable) | Spring Boot 4.1.3 manages Kotlin 2.3.21, whose plugin is documented for Gradle up to 9.3.0; this build runs on Gradle 9.7.0, so the plugin is 2.4.21 and the Kotlin BOM pins the libraries to it. |
| `kotlinx-coroutines-reactor` | 1.10.2 | 2025-04-08 | 1.11.0 | One request is one coroutine: `CoWebFilter`, and awaiting Reactor's types. 1.10.2 is the version Spring Boot 4.1.3 manages. |
| `kotlinx-coroutines-test` (tests) | 1.10.2 | 2025-04-08 | 1.11.0 | Virtual time for the paused writer's clocks. |
| `junit-platform-launcher` (tests) | from the Boot BOM | — | — | Gradle's test runner for JUnit. |

No version is overridden: the advisory database listed nothing for the resolved versions on 2026-12-02, nor for
the coroutine libraries at 1.10.2 on 2026-12-03.
