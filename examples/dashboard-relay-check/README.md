# The dashboard relay check

`check.mjs` is the **relay checking tool**: it drives a relay you configured — yours, written in
any language — through every transport rule of the dashboard relay contract, and prints one line
per rule. `stand-in.mjs` plays Datapipelines behind it, with one fixed behavior per dashboard id,
so the check runs with no Datapipelines instance, no real key, and no data. Dependency-free
Node >= 18. **An example, not a product**: it is run from a checkout of this repository or a copy
of this folder — it is not published to a registry and has no version number of its own.

Two safety facts about the stand-in, before anything else: it listens on `127.0.0.1` only (unless
you pass `--stand-in-host`), because it accepts any key and answers any dashboard id; and the key
it expects is the literal `relay-check-fake-key` — fake on purpose, so a real key is never asked
for and can never leak through the check. If you paste a `dpk_…` value into any sign-in option the
tool refuses to run with one line telling you not to. Run it against your own relay only: the tool
sends hostile-looking paths and headers to the address you name, follows no redirect, and calls no
address other than `--relay` and its own listeners.

## How a team uses it

**Who proves what.** The refusals and access decisions (the rows the rule-to-check table below
marks fixture-owned: R2, the rejections of R3, R4, R8's over-limit 413, S2's negatives) are
proven by the team's own automated tests, on its own fixture. Run against a configured relay,
the tool reports the transport outcomes it observes and prints the rest as `MANUAL`; a `MANUAL`
line is never a pass. That holds in every profile. A run's result is about the one relay and
build it ran against.

A relay mounted under a path `B`: pass the address without the path in `--relay` and the path
in `--base-path`; the tool builds every request path from `--base-path`.

Three steps, in this order.

**1. Print the setup.** `node check.mjs --print-setup` prints the stand-in's address, the fake
key, and every dashboard id the tool will ask for (each with a fixed behavior) — this is the
real output, untrimmed:

```
dashboard relay check — setup

1. Point your relay at the stand-in. The tool starts the stand-in itself when you run a check;
   your relay's upstream (the Datapipelines address) must be:
     http://127.0.0.1:9361
   (start it by hand only for your own wiring: RELAY_CHECK_PROFILE=full node examples/dashboard-relay-check/stand-in.mjs --port 9361)

2. Give your relay this fake key (fake on purpose: it must never appear in an answer or a log):
     relay-check-fake-key

3. Configure your relay's sign-in and allow-list as you normally would, and — to check the
   client's files — serve them under the same base path (the reference: RELAY_CLIENT_FILES=on).

4. Run the check:
     node examples/dashboard-relay-check/check.mjs --relay http://127.0.0.1:8080 \
         [--base-path /your/base] --sign-in-header 'X-Example-User: person-1' [--log your-relay.log] \
         [--origin https://your-page.example] [--slow] [--json]
   (the end user's id your relay sends is not checked here: R7.end-user is MANUAL — your relay's
   own tests hold it; see the README's section on the end user's id)

5. Three subchecks are invisible from the browser side and need more than the run above:
   - the relay's TLS handshake and dial timer upstream (R9.tls, R9.connect-timer): run the check
     with --observations <dir> --relay-build <sha256> against an instrumented relay (set that up
     with --print-setup --observations <dir> --relay-build <sha256>), or point your relay at a
     TLS stand-in (the tool starts one with --stand-in-tls-cert <pem> --stand-in-tls-key <pem>;
     your relay then needs DP_BASE_URL=https://127.0.0.1:9361 and to trust the certificate).
     R9.tls has two halves: handshakes with the certificate you trust, and a refusal of one it
     was NOT given. Pass a second pair — --stand-in-tls-untrusted-cert <pem>
     --stand-in-tls-untrusted-key <pem> — and the check itself swaps the stand-in onto it for
     one exchange and requires the refusal before any HTTP byte. Two throwaway certificates:
     `openssl req -x509 -newkey rsa:2048 -nodes -keyout keyA.pem -out certA.pem -days 2 -subj
     '/CN=127.0.0.1' -addext subjectAltName=IP:127.0.0.1` (run it twice, A and B; the relay's
     trust store must hold A only);
      - the connect ceiling itself: point your relay's upstream (DP_BASE_URL) at the tool itself and
        run with --expect-pending-connect <port> — the tool hosts the pending listener on that port
        (a loopback server whose accept queue it fills and holds), so the relay's dial stays
        pending on any network and the duration is measured from the relay's own observation
        record (dial_start → released), never from wall time — and that record is held to the
        same evidence discipline as every other one the check consumes: its event measurements
        must be finite nonnegative numbers before the duration is read (a lying byte count
        certifies no deadline), a record whose dial actually completed is refused as not
        evidence of a pending dial, and the record must BE one pending dial — exactly one
        dial_start and one released, nothing between and nothing after (a dial that never
        connected has no writer to pause and no stage that may sit between the two or follow
        the release; a second dial_start, a second release or a stage a pending dial cannot
        carry makes the record not judgeable in any direction). The TLS walk holds its records
        to the exchange the token was minted for: each token is published bound to the one
        exchange the check is about to drive, so a record wearing another exchange's genuine
        token — its own correlation, its own fields, shape-perfect throughout — is refused
        before any handshake is read.
   - the backpressure bound (R18.retained) and the file's pause-resume (S5.pause-resume): the
     instrumented round above covers them.

The dashboard ids the tool will ask for (each with a fixed behavior):
  main answer and 20-frame stream: aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa01
  statuses 400 403 404 409 429 500: aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa10 aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa11 aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa12 aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa13 aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa14 aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa15
  streams: headers-delay aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa20, silent aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa21, destroy aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa22, end aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa23,
           heartbeat aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa24, big 48 MiB aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa25, long aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa33, hop heartbeat aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa35
  upstream timing: redirect aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa30, no-headers aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa31, trickle aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa32, idle-reset aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa34
  twenty held together: aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa40 .. aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa59
  pending-connect probe (--expect-pending-connect): one fresh v4 UUID per run (allow '*' on the test relay)
The client's files the tool will ask for: /js/datapipelines.js, /css/datapipelines.css,
  /css/datapipelines-theme-dark.css, /vendor/fonts/inter/inter-regular.woff2

Profiles: RELAY_CHECK_PROFILE=fast (about 10 s, for the self-test) or full (the default). Without
--slow the full profile skips the four 60-second checks (a quick but incomplete run); with --slow
they run and the round takes about 4 minutes.
```

The stand-in's default port is a setting (`--stand-in-port`, default `9361`) so the address is
stable between the two commands; it sits below every common ephemeral-port start so a plain run
cannot race some other process's outbound connection for it.

**2. Start your relay** pointed at that address with that key, allowing those ids, with the
sign-in and allow-list you normally use. With the reference relay (fast timers, so the example
runs in seconds):

```
DP_BASE_URL=http://127.0.0.1:9361 DASHBOARD_KEY=relay-check-fake-key \
RELAY_SIGN_IN=header RELAY_ALLOWED_DASHBOARDS='*' RELAY_CLIENT_FILES=on \
RELAY_CONNECT_MS=100 RELAY_HEADERS_MS=300 RELAY_ANSWER_MS=300 RELAY_SILENCE_MS=300 \
PORT=18080 node examples/dashboard-proxy/proxy.mjs > /tmp/relay-stdout.log 2>&1
```

(The relay's request log — R24's evidence — is its stdout, one JSON line per request, so it goes
to the file the check's `--log` will name. The port is 18080 because that is the port the pasted
session below actually ran against; use any free port of yours.)

**3. Run the check.** This session is the real output of exactly those two commands — the
reference relay with the fast timers above, the check in the fast profile (the env var rides the
command because the CLI's default is the full profile), one line per rule family shown (the
report is one `PASS`/`FAIL`/`MANUAL`/`SKIP` line per rule, one indented line per subcheck):

```
$ RELAY_CHECK_PROFILE=fast node check.mjs --relay http://127.0.0.1:18080 \
      --sign-in-header 'X-Example-User: person-1' \
      --log /tmp/relay-stdout.log
PASS R1
  PASS R1.config the sign-in you gave: GET config answered 200; the stand-in saw GET /api/v1/dashboards/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa01/runtime/config
  PASS R1.parameters the sign-in you gave: POST parameters answered 200; the body passed byte for byte
PASS R7
  PASS R7.closed-set 48 upstream requests carried exactly DP-API-Key, Accept, Content-Type, Accept-Encoding: identity, DP-Correlation-Id (fresh each time) and the transport framing; a relay may also send DP-End-User-Id, and this tool does not check where its value comes from (R7.end-user); nothing the browser sent traveled
  MANUAL R7.end-user on every one of the four routes the relay sends the signed-in person's own id, taken from its own sign-in record — never anything the browser sent, and none when nobody is signed in; this tool sends no end user's id and did not check this — each relay's own tests do: for the Node example modules/web/src/test/js/dashboard-proxy.test.mjs, for the Spring example examples/dashboard-relay-spring/src/test/kotlin/com/example/dashboardrelay/EndUserIdentityTest.kt; for another relay, that relay's own tests or a person
PASS R10
  PASS R10.non-stream-total a drip that outlives the total-answer deadline: the read ended error at 300.67404399999987 ms (expected 300 ± 10/100); 32 bytes arrived
  PASS R10.stream-idle a stream that goes silent after its headers: the read ended error at 301.810246 ms after the headers (expected 300 ± 10/100)
  PASS R10.idle-reset a stream that writes one frame and falls silent: the read ended error at 301.4693910000001 ms after the last write (expected 300 ± 10/100; a relay that armed the timer on the headers alone would cut about 100.48014700000022 ms early)
PASS R13
  PASS R13.stream-hash the main stream's byte hash matches on both sides (frames, the split frame, the coalesced pair and the comment line; 857 bytes)
PASS R16
  PASS R16.heartbeat-arrival 2 heartbeat comment lines reached the browser while the stream was open
  PASS R16 at once
SKIP R18
  PASS R18.backpressure the reader blocked 200 ms; the relay took 11796480 bytes upstream in that window (bound 33554432)
  UNVERIFIED R18.retained retained bytes need the instrumented build (--observations with --relay-build); run the self-test's instrumented round
MANUAL R19 (served 20 of 20 together) a person checks the relay's own stream-limit policy — an open stream must not occupy a scarce worker; the relay may refuse beyond its limit with 503 proxy.busy and Retry-After
PASS R23
  PASS R23.abort-open-stream with a stream of the same caller open, the abort was answered in 6 ms (limit 2000); the stream was still open
PASS R24
  PASS R24.log-hygiene the fake key and the marker text are in no line of /tmp/relay-stdout.log
SKIP R25
  SKIP R25 no --origin given: a same-origin page needs none of this
PASS S2
  PASS S2.allowed-paths GET and HEAD of the js, the css, a theme sheet and a font answered with the stand-in's bytes and headers, Cache-Control: no-cache included
…
RESULT: 19 rules PASS, 0 FAIL, 7 MANUAL, 4 SKIP — INCOMPLETE: R18.retained is unverified without --observations; R18.release is unverified without a claimable observation run; S5.pause-resume is unverified without --observations
```

Exit `1` — and that is the honest baseline, not a failure: even the reference relay cannot exit
`0` from outside. The three memory subchecks (`R18.retained`, `R18.release`, `S5.pause-resume`) are `UNVERIFIED` without the instrumented
observation interchange (below; the same relay with it wired closes them and exits `0`), and R25
skipped because no `--origin` was given. A relay that does not serve the client's files prints
the record's `SKIP` lines for S2–S5 — with `--expect-client-files` their absence is a FAIL
instead.

## Every option

| Option | What it does |
|---|---|
| `--relay <base-url>` | The relay to check, e.g. `http://127.0.0.1:8080`. Required (or `--print-setup`). |
| `--base-path <B>` | The mount path the relay is served under, e.g. `/dp`. |
| `--print-setup` | Print the stand-in's address, the fake key and the dashboard ids; exit. With `--observations <dir> --relay-build <sha256>`: write that run's manifest and print the two start lines instead. |
| `--stand-in-port <N>` | The stand-in's port (default `9361`, see step 1). |
| `--stand-in-host <H>` | The stand-in's host (default `127.0.0.1` — it accepts any key, so it never listens wider than the loopback unless you say so). |
| `--sign-in-header 'Name: value'` | The header your relay reads the caller from. One sign-in option is mandatory for a full-profile run. |
| `--second-sign-in-header 'Name: value'` | An optional second, different caller for the transport walk: a route that works for one sign-in only fails R1. It is not evidence about the end user's id (below). |
| `--sign-in-cookie 'name=value'` | The session cookie your relay reads the caller from. |
| `--anti-forgery-header 'Name: value'` | The header your host's cross-site protection reads (sent on every POST). |
| `--origin <origin>` | The page's origin, when the page is cross-origin to the relay: checks the R25 CORS answers. Without it R25 prints `SKIP no --origin given: a same-origin page needs none of this`. |
| `--log <file>` | A file your relay writes its request log to (R24 reads it after the run). |
| `--only R14,R16` | Run only these rules; a partial run — the RESULT line says so and the exit code is 1. |
| `--slow` | The full profile's four 60-second checks (R9.no-headers and R10's three cuts) run only with this; without it they SKIP and the run is INCOMPLETE. |
| `--through-hops` | The hop check (below): only the hop-relevant exchanges — routes, main stream, statuses, upstream timing, frames, the heartbeat disconnect case and the hop check's own heartbeat-only stream — through a real proxy chain. Partial by definition. |
| `--json` | The same report as one JSON document (rules array, `incomplete_reasons`, `exit_code`). |
| `--expect-client-files` | The relay must serve the client's files; without it their absence is the record's SKIP, with it a FAIL. |
| `--observations <dir>` | The observation interchange directory (below) for the three memory subchecks (`R18.retained`, `R18.release`, `S5.pause-resume`). |
| `--relay-build <sha256>` | The build identity the observation manifest must expect; both together, or neither. |

A `dpk_…`-shaped value in any sign-in option is refused (exit 2, one line) before anything is
contacted: this tool never needs a real dashboard key, and the relay under test holds its own.

## What the lines mean, and the exit code

One line per rule in rule order: `PASS R14 …`, `FAIL R16 …`, `MANUAL R4 …`, `SKIP R25 …`, each
followed by one indented line per subcheck. A `FAIL` line says what was sent, what was expected
and what was seen, in words a person who did not write the tool understands. `UNVERIFIED` marks a
subcheck that needs the instrumented observation interchange. `MANUAL` marks what this tool cannot
see — the fixture's and the person's obligations, listed separately at the end of the report; a
manual or unverified result never becomes a pass. Exit codes: `0` every mandatory check passed;
`1` a FAIL, or a mandatory check skipped or unverified, or a partial run (`--only`,
`--through-hops`); `2` usage or setup failure — the relay could not be reached, the stand-in could
not start, a `dpk_`-shaped value was given.

## The rule-to-check table

The rules are the relay document [`docs/dashboard-relay.md`](../../docs/dashboard-relay.md). What
each check sends, observes and prints:

| Rule | What is sent | What is observed | The line it prints |
|---|---|---|---|
| R1 | one request per route: config GET, parameters POST (262,144-byte at-limit body), visualizations POST (stream), abort POST; also the same under `B` | the stand-in's record of method, path (minus `B`) and body hash, byte for byte | `R1.config`, `R1.parameters`, `R1.visualizations`, `R1.abort` |
| R2 | nothing — fixture-owned (hostile path, method, query, non-UUID id) | — | `MANUAL R2 …` |
| R3 | every request carries the sign-in you gave | the run itself: a sign-in that does not work stops the run at its first request (exit 2); rejection is the fixture's | `MANUAL R3.fixture …`; no sign-in resolvable: `SKIP R3 your relay has no sign-in, or you did not tell the tool how to sign in` + exit 1 |
| R4 | nothing — fixture-owned (not-allowed id) | — | `MANUAL R4 …` |
| R5 | nothing — the host's own cross-site protection | — | `MANUAL R5 …` |
| R6 | the fake key is the relay's configured key | no answer header or body contains it | `R6.headers`, `R6.bodies` (+ `MANUAL R6.startup`) |
| R7 | one rich request: cookie, origin, referer, forged `DP-` headers other than `DP-End-User-Id`, forged `x-forwarded-for` | the upstream header set is closed: `DP-API-Key`, `Accept`, `Content-Type`, `Accept-Encoding: identity`, fresh `DP-Correlation-Id`; a relay may also send `DP-End-User-Id`, and the tool does not check where its value comes from | `R7.closed-set` (+ `MANUAL R7.end-user`: the end user's id is the relay's own tests', below) |
| R8 | 262,144-byte POST twice: declared and chunked (the body embeds R24's markers) | the stand-in's body hash, both times; the over-limit 413 is fixture-owned | `R8.at-limit-declared`, `R8.at-limit-chunked` (+ `MANUAL R8.over-limit`) |
| R9 | a 302 (with a second listener as the target), an accept-never-answer, the stand-in's port closed then back | 302 → 502 `proxy.upstream_invalid`, target asked 0 times; silence → 504 within the headers deadline; closed → 502, then a normal request succeeds | `R9.redirect`, `R9.no-headers`, `R9.port-closed`; `R9.tls` SKIP in the fast profile, judged in the full profile from the observation records once they are validated and bound to the exact token this run published (not merely a case the manifest names — a forged UUID under a genuine case prefix is refused before any handshake is read, and so is a record wearing another exchange's genuine token: the check mints each token for exactly one exchange — its request, route, dashboard, stream, and once that exchange is done the correlations it traveled under (the driven untrusted-certificate dial's correlations come from the relay's own log line for that one dial — the stand-in never sees it — and a missing binding is refused as not judgeable, never skipped; corrected 2026-11-28, round 10; the binding pairs the one log line that completed with the status the driven exchange's own request earned — a concurrent line of a different status never enters its scope, and two lines of its own status are an ambiguous association, refused as not judgeable rather than guessed; corrected 2026-11-28, round 11) — so the token's scope, not the record's shape, says whose evidence it is; a TLS upstream: `--stand-in-tls-cert`/`--stand-in-tls-key` plus the untrusted pair `--stand-in-tls-untrusted-cert`/`--stand-in-tls-untrusted-key` when you use the stand-in — the check drives the refusal half itself); `R9.connect-timer` is the check-hosted pending-connect probe (`--expect-pending-connect`) — SKIP in the fast profile, and in the full profile owed its verdict: without the probe it records UNVERIFIED and the run is INCOMPLETE; with it, the record is judged under the full evidence discipline (measurement schema first, then the pending lifecycle — exactly one dial_start and one released with nothing between and nothing after) before the duration certifies the ceiling |
| R10 | a drip that outlives the answer deadline; a stream silent after its headers; a stream that writes one frame and falls silent again | each cut within its deadline (+ tolerance), the idle timer re-armed on the last write, not the headers; the 60-second production deadlines run only with `--slow` | `R10.non-stream-total`, `R10.stream-idle`, `R10.idle-reset` |
| R11 | statuses 400, 403, 404, 409, 429, 500 | the browser sees each status the stand-in sent | `R11.statuses` |
| R12 | every answer of the run | pass-through headers (`Content-Type`, `Retry-After`, `DP-Correlation-Id`), the set headers (`Cache-Control: no-store, no-transform`, `X-Accel-Buffering: no`, `X-Content-Type-Options: nosniff`), forbidden absent (`Set-Cookie`, `Content-Encoding`, `Content-Length` on the stream) | `R12.pass-headers`, `R12.set-headers`, `R12.forbidden-absent` |
| R13 | the main stream: 20 frames, a comment line, one split frame, one coalesced pair | the byte hash of what the browser received equals the stand-in's | `R13.stream-hash` |
| R14 | headers-delay id; frames stamped in-band `{"seq":N,"sent_ms":…}` | headers first, then the first body byte; every complete frame within 150 ms of its stamp, split and coalesced included | `R14.headers-first`, `R14.frame-latency` |
| R15 | (by R14 and R12) | the same observations | `R15.report` |
| R16 | a healthy heartbeat stream the browser leaves at a recorded moment | the stand-in's socket closed by the relay within the cap (3 s fast / 10 s full); "at once" or on the next write | `R16.heartbeat-arrival` + `R16 at once` / `  FAIL R16 the relay never closed the upstream within …` |
| R17 | an upstream that ends normally; one destroyed mid-stream | end: normal 200 end, hash matches; break: the browser's connection cut, nothing after | `R17.normal-end`, `R17.upstream-break` |
| R18 | a 48 MiB stream; the browser blocks 200 ms mid-read, then consumes; a second stream is left mid-stream | accepted upstream in the window (bound 32 MiB), ordered completion to the last byte, judged after the stream's end, which the check waits for up to 10 s after the last byte (1 s in the fast profile), the upstream released; retained ≤ 1 MiB through `--observations` | `R18.backpressure`, `R18.ordered-completion`, `R18.retained` (UNVERIFIED without observations), `R18.release` |
| R19 | twenty streams held together | how many were served together (the worker-occupancy policy is a person's check) | `MANUAL R19 (served N of 20 together) …` |
| R20 | every refusal's error envelope (the six statuses of R11) | status, `Content-Type`, `Retry-After`, `error.code`, `error.details`, `schema_version`, `correlation_id` equal — compared structurally, member order aside; `error.doc_url` equal when both sides carry it (removal is allowed, a change is not); the texts may differ | `R20.error-passage` |
| R21 | (passive) the relay-made answers of R9/R10 | the envelope shape and the code/status pair | `R21.envelope-passive` |
| R22 | nothing — a sign-in ending mid-stream is inside the relay's session | — | `MANUAL R22 …` |
| R23 | a long stream held open; an abort POSTed mid-stream | the abort answered within 2 s while the stream is still open | `R23.abort-open-stream` |
| R24 | (by R8's markers) | no line of the `--log` file contains the fake key or the markers | `R24.log-hygiene` (SKIP without `--log`, exit 1) |
| S2 | GET and HEAD of the four file shapes | each relayed with the stand-in's bytes and headers, no `Content-Encoding` on the identity requests; the negatives are fixture-owned | `S2.allowed-paths` |
| S3 | file requests with `If-None-Match`, `Accept`, a cookie | upstream carried only `Accept`, `Accept-Encoding: identity`, `If-None-Match` — no key, no cookie | `S3.file-headers` |
| S4 | `If-None-Match` asked with GET and HEAD; a pattern-valid but unknown theme asked with GET and HEAD | 304 with the validator, no body, no `Set-Cookie`, no `Content-Encoding`, `nosniff` set, both methods; the unknown theme answers the upstream's own 404 (seen upstream), forwarded with no `Set-Cookie`, no `Content-Encoding` and `nosniff` set, both methods | `S4.conditional`, `S4.upstream-404` |
| S5 | a 3 MiB file to completion; the pause evidence holds a 16 MiB fixture (`/vendor/fonts/relay-check/pause-evidence.bin`) that cannot fit the kernel path between the relay and a stopped reader, so the blocked read produces a real write-side pause | complete and in order; the pause, the reads-while-paused, and the retained bound through `--observations` | `S5.completeness`, `S5.pause-resume` (UNVERIFIED without observations) |
| S6 | nothing — sign-in on the public files is the host's choice | — | `MANUAL S6 …` |

When the relay does not serve the client's files, S2–S5 print the record's SKIP sentence and S6
stays MANUAL; `--expect-client-files` turns that SKIP into a FAIL.

## What a FAIL usually means

- R1 — a route is not relayed, or a body is rewritten on the way (a middleware that re-serializes
  JSON bodies is the usual cause).
- R6 — the key appears in an answer or a log: an error handler that echoes configuration, or a
  debug log of the upstream call.
- R7 — the relay forwards browser headers upstream (a generic proxy pass instead of the four
  routes' fixed header set), or rewrites `Accept-Encoding`.
- R8 — a body-size or chunking limit below the contract's 262,144.
- R9 — the relay follows redirects, or has no headers deadline, or dies on an unreachable upstream
  instead of answering 502.
- R10 — no total-answer or idle deadline: the browser hangs instead of getting a cut.
- R11/R12 — a proxy in front normalizes statuses or strips/rewrites headers (R12's set headers are
  the classic casualty of a caching layer).
- R13/R14 — something between buffers, compresses or re-chunks the stream (see the hop check).
- R16 — the relay never closes the upstream when the browser leaves: the #1119 bug, a leaked
  socket per abandoned dashboard.
- R17 — an upstream break is answered as a normal end, or error bytes are written into the stream.
- R18 — unbounded buffering (accepted far above the bound), or the upstream socket is not released
  on disconnect.
- R20/R21 — the error envelope is not the product's, or a code/status pair drifted.
- R23 — an abort serializes behind an open stream (one worker for everything).
- R24 — the relay's log carries the key or the request body.
- S2/S3/S4 — the files are forwarded with the caller's headers, a cookie rides along, or the 304
  loses the validator.

## Profiles

`RELAY_CHECK_PROFILE` sets the pace of everything the tool starts — the stand-in's stream pacing
and the check's deadlines — and your relay's timers must match it. **`full` is the default**;
without `--slow` it skips the four 60-second checks and is quick but incomplete (the RESULT line
lists every reason), with `--slow` they run and the round takes about 4 minutes. `fast`
(about 10 s, what the self-test runs) shrinks every deadline so a broken
relay fails in seconds instead of minutes, and **cannot certify**: a relay can hold 300 ms
deadlines and still violate the 60-second ones. Only a full run certifies, and a full run needs
everything — the sign-in option, `--log`, `--observations` with `--relay-build`, `--slow`
(the 60-second checks, R9.no-headers and R10, print SKIP without it and the run is INCOMPLETE),
a TLS upstream so `R9.tls` is judged (`--stand-in-tls-cert`/`--stand-in-tls-key` plus
`--stand-in-tls-untrusted-cert`/`--stand-in-tls-untrusted-key` when you use the stand-in), and
the pending-connect probe (`--expect-pending-connect`) so `R9.connect-timer` is measured —
the full profile owes that row its verdict too, and without the probe it records UNVERIFIED
and the run is INCOMPLETE; missing any of them is exit 1, not a shorter pass.

| | fast | full (`--slow`) |
|---|---|---|
| the relay's timers (connect / headers / answer / idle) | 100 / 300 / 300 / 300 ms | 5000 / 60000 / 60000 / 60000 ms |
| the check's tolerance (early / late) | 10 / 100 ms | 100 / 1000 ms |
| R14 frame deadline / headers-first | 150 / 150 ms | 150 / 300 ms |
| R16 heartbeat cadence / at-once window / cap | 100 / 300 / 3000 ms | 1000 / 1000 / 10000 ms |
| H3 heartbeat-only window (C5) | 3000 ms | 90000 ms |
| R18, S5 reader's block | 200 / 100 ms | 3000 / 3000 ms |

The reference relay gets the matching timers: `RELAY_CONNECT_MS=5000 RELAY_HEADERS_MS=60000
RELAY_ANSWER_MS=60000 RELAY_SILENCE_MS=60000` for full, `100/300/300/300` for fast.

## The hop check

Run it against a **test deployment you own**: your relay behind its real hops, wired to the
stand-in with the fake key that `--print-setup` prints, and a test sign-in. Never against a relay
that holds a real key or shows real data. The stand-in listens on `127.0.0.1` unless you pass
`--stand-in-host`, because it accepts any key and answers any dashboard id: so run the tool on
the machine the test relay runs on, or pass `--stand-in-host` with an address on a private
network that only the test relay reaches.

```
node check.mjs --through-hops \
  --relay 'https://test-app.example' --base-path '/dp' \
  --sign-in-header 'X-Your-Test-Sign-In: test-person-1'
```

The run goes through the deployment's public address and its hops; it runs only the hop-relevant exchanges —
the routes (R1), the main stream (R13), the statuses (R11 and R20), the upstream-timing rounds
(R9, R10, R21), the frame pacing (R14, R15), the heartbeat disconnect case (R16) and a
heartbeat-only stream of its own (H3.heartbeat-arrival: a stream that stays open for the whole
window — 3 s in the fast profile, 90 s in the full profile — counting the comment lines as they
arrive), with R12 and R6 judging every answer those exchanges produced. Heartbeat arrival is
reported independently of the relay's own claims, in two distinct pieces of evidence: R16's
short window (300 ms fast / 1500 ms full, before the browser leaves) and the heartbeat-only
stream's long window. The long window is the controlled evidence that distinguishes a hop's
cutoff from the relay's 60-second upstream-idle timeout — every heartbeat resets that clock,
so the relay cannot be what ended the stream inside the window; a cut there points at the hop
or the server behind it, and the subcheck fails. Each hop's documented idle cutoff in the
relevant response direction must still allow at least 60 seconds, and the total timeout must
sit above the longest refresh — per-hop settings a person collects (the tool cannot read them).
H3 never becomes a PASS from loopback evidence — the verdict stays MANUAL, naming the
hop-adjacent checks that ran and none of which failed (R14, R12, R13), the heartbeat evidence
and its window, that a checker on loopback cannot certify a hop a real browser sits behind, and
that the slow-gated cutoffs need a second run with `--slow` in the full profile
(R10.stream-idle among them). The run is partial by definition (the RESULT line says so, the
exit code is 1): it reports hop evidence, certifying neither the hops nor the relay — both
verdicts stay a person's. Heartbeats that arrive do not show that a hop allows 60 s of silence:
each one resets the hop's silence timer (the stand-in's hop stream beats every second in the
full profile; Datapipelines every 15 s). Judge H3 and H4 from each hop's settings; the
long window adds one fact, that no hop on this path ended the stream within it.

## The observation interchange

Three subchecks — `R18.retained` (the relay's retained buffer high-water while the browser reads
slowly), `R18.release` (the buffer is released after the browser leaves) and `S5.pause-resume`
(the file passed on as it arrives) — cannot be seen from outside the relay. They are proven
through a file interchange in the directory `--observations` names, bound to a build identity
with `--relay-build`:

1. **Before the run**, `node check.mjs --print-setup --observations <dir> --relay-build <sha256>`
   creates the directory and writes `manifest.json` —
   `{"schema_version":1,"run_id":"<uuid>","expected_build":"<the same sha256>","created_at":"<iso>","status":"new","schedule":[{"case":"R18.retained"},{"case":"R18.release"},{"case":"S5.pause-resume"}]}` —
   then prints the two start lines (the relay's env: `RELAY_OBSERVATIONS`, `RELAY_RUN_ID`; the
   check's `--observations`/`--relay-build`). It refuses to write over a `manifest.json` or
   `manifest.claimed.json` that already exists.
2. **The check claims the manifest**: `manifest.json` is renamed to `manifest.claimed.json` (an
   atomic claim — a run on stale data is refused: "the observation run was already claimed").
   The schedule is a contract: every case it declares must produce its evidence this run, or the
   run is incomplete.
 3. **The check writes `tokens.json`** — an array of `{"case","token","at", …}`, one entry per
    case the run drives. Each entry carries its token's exchange scope — the `request_id`,
    `route`, `dashboard` and `stream` of the one exchange the token was minted for. The
    instrumented relay reads it and binds each case's evidence to its token; the checker keeps
    the same scope in its own in-run ledger and adds the correlations the exchange actually
    traveled under once it has seen them, so the token names one exchange, not one case.
4. **The instrumented relay appends lines to `records.jsonl`**: per-route lifecycle records
   (`token: null`, a `case` of `""`, the `request_id` it served, a `correlation_id`, the
   `route`/`dashboard`/`stream`) and per-case records carrying the case's token. A record's
   shape is `{"schema_version":1,"kind":"relay-check-observation","run_id","build","relay_port",
   "token","case","request_id","relay_base","correlation_id","route","dashboard","stream",
   "events":[…],"at"}` — every member required, and a record carrying a member this schema does
   not define is refused (a renamed or speculative member is a schema change, not evidence).
   The check polls for its tokens, and a record is bound three ways before its events are ever
   read: to the manifest (its `run_id` matches, and the token and the `case` must agree — a
   token is `case:uuid`, so a tokened record whose `case` is not exactly the case its token
   names is one case's token worn under another case's name, and an untokened record must
   carry an empty `case`, since a nonempty case beside a null token names a case nothing can
   bind — both are refused, and both are properties of the record itself, before any
    run-specific binding. A tokened record whose case this run's manifest never published is
    likewise refused — and so is a tokened record whose token is not one this run published for
    that case: the manifest lists the cases that ran, but a case prefix is not a token, and the
    check's own token ledger is the account of which UUIDs it actually handed out, so a forged
    UUID worn under a genuine case name is not judgeable in either direction (never a PASS: no
    run drove that exchange; never a FAIL: it is not the relay's own account of a broken dial
    either). A record written before this
     run started is refused the same way; the freshness floor is the run's own start, less a 5 s
     cross-host clock-skew
     tolerance), to the build (`build` matches `--relay-build`; `relay_port` and `relay_base`
     name this relay), and to the exchange it actually performed — the token published for that
     case, the request line the case drives, the route/dashboard/stream of that request, and for
     API routes the correlation ids the stand-in saw (the driven untrusted-certificate dial is
     the one exchange the stand-in cannot attest — its handshake is refused before any HTTP
     byte, so no correlation of its own ever reaches the stand-in's records — and its token's
     correlations are bound instead from the relay's own log: the lines the untrusted window
     wrote, isolated by a byte offset taken before the window opened plus the stand-in-seen
      exclusion. A driven token with no binding is refused as not judgeable, never skipped —
      corrected 2026-11-28, round 10: before it, the driven token's correlation member was never
      judged, and a record from an earlier exchange re-wearing that token was measured as the
      driven exchange's own evidence — and corrected 2026-11-28, round 11: before it, the
      binding took every parameters completion line the window wrote, so a genuine concurrent
      exchange inside the window re-wearing that token bound its own line to the driven dial and
      the verdict measured HTTP the driven dial never sent. The binding now pairs the one line
      that completed with the status the driven exchange's own request earned: a line of a
      different status never enters its scope, and two lines of its own status are an ambiguous
      association — refused as not judgeable, never guessed). The token is the tightest of these bindings: it is minted for exactly
     one exchange — its request, route, dashboard, stream, and the correlations that exchange
     traveled under — so a record wearing another exchange's genuine token, its own correlation
     and every member its own, is still refused: the token's scope, not the record's shape, says
     whose evidence it is. A record from another run, build, port or relay endpoint, a record
     describing a different exchange, or one with an empty `events` array is refused. Every
    event carries its `seq` and `mono_ms`; the sequence numbers must strictly increase, the
    monotonic clock must never run backwards, and every measurement an event owes (`dial_ms` on
    `connected`, `bytes`, `retained`, `read_bytes`, `written_bytes`) must be a finite
     nonnegative number — a record with a missing or ill-typed member is not judgeable
     (`UNVERIFIED`), never evidence in either direction. That schema qualifies the record for
     every consumer: the R18/S5 walk, the TLS walk, and the connect-timer probe all refuse a
     record whose measurements lie before reading a single lifecycle event — and the consumers
     add their own shape on top: the TLS walk refuses a record that is not the exchange its
     token was minted for, and the probe's record must be one pending dial (exactly one
     `dial_start` and one `released`, nothing between, nothing after).
5. **The event sequence is the evidence**, not summary numbers: `dial_start`, `connected{dial_ms}`,
    `tls_verified`, `tls_refused{code}`, `headers`, `writer_paused{retained}`,
    `writer_progress{retained}`, `writer_resumed`, `read_requested`, `read_completed{bytes}`,
    `read_terminal`, `completed{read_bytes,written_bytes}`, `disconnected`, `released{retained}`.
    The lifecycle order is judged per case kind: the retained case is `dial_start, connected,
    (tls_verified,) headers,` at least one pause/resume cycle, `completed, released`; the
    release case ends `disconnected, released` and tolerates one final pause that never
    resumed — the browser left while the writer was paused; the file case must show a paused
    AND resumed writer. A read is a pull on an upstream the relay still owns, so it belongs
    after the `headers` arrived and before the stream's end (`completed`, `disconnected`) or
    the exchange's `released` — a read outside that window is not judgeable, and its counts
    never enter the record's accounting. The pump reads one chunk at a time — a second
    `read_requested` while one is still outstanding, or any read after the terminal pull
    ended the stream, is a corrupted record — and a stream that completed balances its
    ledger: every `read_requested` is closed by a `read_completed` or by the `read_terminal`
    event itself, the `completed` event's `read_bytes` is exactly the bytes the
    `read_completed` events carried, and the completed stream ends in exactly one
    `read_terminal` — the pull that finds the end is an explicit event, because the stream
    ends once (a completed stream with none has no pull that found the end; two claim it
    ended twice). A disconnected stream owes no terminal pull — the browser's leave
    interrupts the pump mid-flight, and at most one read may stay outstanding. A read
    (`read_requested`, `read_completed` or `read_terminal`) while the writer is paused is the
    violation this record exists to prove — a FAIL — as are a retained high-water over 1 MiB
    per stream, a nonzero `retained` after `released`, and a completed read/written difference
    over the bound; a wrong lifecycle order, an unbalanced ledger, a read outside the read
    window or a completed stream without its one terminal pull makes the record not
    judgeable (`UNVERIFIED`) — only a provable violation FAILs.

**R9.tls binding: what the fixture observed, and what is inferred (#1154; the round-11 limitation, 2026-11-28).**
The driven untrusted-certificate request's browser response carries no correlation of its own,
so the check binds that exchange from two sources and says which one it used. Where HTTP
reached the stand-in, its own record is the binding: each record says which listener served
it, and when exactly one correlation carried the driven request — `POST` to the main
dashboard's parameters route with a complete body whose `relay_check_case` is exactly the
driven token — to the untrusted listener, that correlation alone names the exchange (a relay
that verified the untrusted certificate then reads `FAIL R9.tls`, also with its own log line
missing, beside a request that only contains the token, or beside a body the stand-in kept
only in part). A refused handshake leaves the stand-in no record and no correlation, so there
the match of the one relay log line to the driven request is **inferred**, never observed. It
earns `PASS` only when the relay's log is read first and its window holds one same-status
correlation (two are refused as ambiguous before the stand-in is asked anything), no stand-in
record shows that correlation to be another exchange, the untrusted listener counted exactly
one dial, no completed handshake and no request, and a final read of the window, taken after
the scan, holds exactly one such line and it carries the bound correlation. This holds also
when the stand-in saw the driven request again on its trusted listener under that correlation:
a request the stand-in observed is not the dial that was refused. Everything else reads
`UNVERIFIED R9.tls`, inside "its token's exchange was never bound to its correlation: …" — no
same-status line in the window; more than one; the one correlation found that the stand-in's
own record shows to be another exchange, served on its trusted listener; or a correlation the
trusted listener served whose body the stand-in did not keep whole (it keeps 65,536 bytes),
which is never guessed — or inside "the relay's refusal of the untrusted certificate is
unobserved: …", naming the three counts when the untrusted listener counted more than this one
dial, a handshake or a request, saying the relay never dialed it when it counted none, or saying
what the final read shows (it failed, holds no such line, holds lines under other or several
correlation ids, or holds the bound correlation's line more than once — one request completes
on one line). A measured `FAIL` keeps its place ahead of those last two: a duplicate log line
never costs it. Without `--log` the scan and the final read are skipped and nothing binds the
driven exchange; the observation records are still read, and an honest refusal reads
`UNVERIFIED R9.tls R9.tls's observation record is not judgeable (its correlation id <uuid>
matches no answer this run saw)`. All of this is the stand-in fixture's own local evidence for
the run that started it: it identifies that fixture and qualifies no other endpoint or build.
The self-test's `#1154` guards (full profile only) pin each case; the round-11
counterexample — the driven record and log line omitted, another exchange's record re-wearing
the token — now reads `UNVERIFIED` where it read a false `FAIL`. Where several correlations
carried the driven request to the untrusted listener and the driven line is missing, no single
fact names the exchange and the verdict stays `UNVERIFIED`; the relay is never asked to prove
the pairing itself.

The reference instrumentation is the surgery in the self-test
(`modules/web/src/test/js/dashboard-relay-check.test.mjs`): it instruments the reference relay's
backpressure pump to emit the event sequence and to answer the token protocol — a host porting
the observation to its own relay copies that block. One case record, real (R18.retained, its
middle elided — the full record is one JSON line of 3901 events, the same read-pause-resume
rhythm until the stream's last pull finds it ended and closes the ledger with `read_terminal`
before `completed`; each event carries its `seq` and `mono_ms`):

```
{"schema_version":1,"kind":"relay-check-observation","run_id":"638e8caa-…","build":"ref-211e20d6fdbb","relay_port":10104,"token":"R18.retained:713dde58-…","case":"R18.retained","request_id":"POST /api/v1/dashboards/aaaaaaaa-…-aa25/runtime/visualizations","relay_base":"http://127.0.0.1:10104","correlation_id":"a52d0640-…","route":"visualizations","dashboard":"aaaaaaaa-…-aa25","stream":true,"events":[{"seq":0,"mono_ms":5765361596,"ev":"dial_start"},{"seq":1,"mono_ms":5765361596,"ev":"connected","dial_ms":1},{"seq":2,"mono_ms":5765361597,"ev":"headers"},{"seq":3,"mono_ms":5765361597,"ev":"read_requested"},{"seq":4,"mono_ms":5765361598,"ev":"read_completed","bytes":32761},{"seq":5,"mono_ms":5765361598,"ev":"read_requested"},{"seq":6,"mono_ms":5765361598,"ev":"read_completed","bytes":32775},{"seq":12,"mono_ms":5765361599,"ev":"read_completed","bytes":65529},{"seq":13,"mono_ms":5765361599,"ev":"writer_paused","retained":65537},{"seq":14,"mono_ms":5765361599,"ev":"writer_resumed"},{"seq":15,"mono_ms":5765361599,"ev":"read_requested"}, … {"seq":3898,"mono_ms":5765362094,"ev":"read_terminal"},{"seq":3899,"mono_ms":5765362094,"ev":"completed","read_bytes":50331648,"written_bytes":50331648},{"seq":3900,"mono_ms":5765362094,"ev":"released","retained":0}],"at":1795846250867}
```

The session above, rerun with the instrumented relay and `--observations /tmp/obs --relay-build
ref-211e20d6fdbb`, closes the three and is the tool's one clean exit:

```
PASS R18
  PASS R18.ordered-completion after the block the stream completed: read ended end with 50331648 of 50331648 bytes; the hash matches both the stand-in and the independent pattern
  PASS R18.retained the writer paused and resumed in order, read nothing while paused, and held at most 131070 bytes of one stream (bound 1048576)
  PASS R18.release after the browser left mid-stream the stand-in's socket closed at 2 ms (cap 3000 ms); and it was released after the browser left, having read nothing while paused
PASS S5
  PASS S5.completeness the 3 MiB script arrived complete and in order (3145728 of 3145728 bytes, byte for byte the stand-in's pattern)
  PASS S5.pause-resume the blocked file read resumed and completed, read nothing while paused, and held at most 65536 bytes (bound 1048576)
…
RESULT: 21 rules PASS, 0 FAIL, 7 MANUAL (the fixture's rejection and access checks), 2 SKIP — the relay passed every transport check this tool can see; the MANUAL lines are the fixture's and the person's to hold
```

Exit `0`.

## The end user's id (#1124)

A relay sends Datapipelines the signed-in person's id as `DP-End-User-Id`, taken from its own
sign-in record (rule R7; `docs/dashboard-relay.md` section 3.10). This tool neither sends nor
judges it: it sends no `DP-End-User-Id` as a browser would and no `end_user_id` in a body, to any
relay, in any profile. Every report prints one row for the obligation, `MANUAL R7.end-user`: the
complete run, beside the transport row `R7.closed-set`; the connect-limit probe
(`--expect-pending-connect`); and the run that stops at its first request because the relay answers
401 and no sign-in was given. In those two short reports it is R7's only row, so their R7 line reads
`MANUAL R7`. It never changes the exit code and is never an incomplete reason. The closed-set
check lets `DP-End-User-Id` travel and says nothing about where its value comes from.

That obligation belongs to each relay's own tests, run against its own stand-in, where the test
knows who is signed in and so knows the id each request must carry:

1. Two known people sign in and each calls all four routes: every upstream request carries exactly
   its own person's expected id — compared with the known value, not with "differs from the other".
2. The two people's calls interleaved, one person's stream open while the other calls: every
   upstream request carries its own caller's id, never the other's.
3. Every request of the first case also carries a browser `DP-End-User-Id` header and
   `end_user_id` in the body: the upstream header is still the expected id, and the browser's value
   is in no upstream header.
4. Nobody signed in while sign-in is required, the browser sending `DP-End-User-Id`: 401
   `proxy.unauthenticated` and no upstream request. With no sign-in at all, no `DP-End-User-Id`.
5. The relay's log during the first case: the id is in no line.

The worked examples are the reference relays' own: the Node example's
`modules/web/src/test/js/dashboard-proxy.test.mjs` (the `#1124` cases) and the Spring example's
`examples/dashboard-relay-spring/src/test/kotlin/com/example/dashboardrelay/EndUserIdentityTest.kt`
(with `LogAndKeyTest.kt` for the log). Their results are evidence about those two relays only;
for any other relay, its own tests or a person hold this.

## Running the self-test

`node --test modules/web/src/test/js/dashboard-relay-check.test.mjs` — the fast profile, about
seven minutes: the CLI's own usage refusals, the reference relay clean at both terminal states,
files on and off, every rule planted red once (the G2 ledger), the subcheck matrix — every
mandatory subcheck planted seven ways (omitted, its outcome or text altered four ways, a record
written twice, one written under the wrong rule), each judged in the human report and in
`--json` — the manifest claim flow, the observation contract refusing every fault it exists to
catch — real extra reads while the writer is paused, another exchange's genuine token re-worn
by a TLS record, and a pending dial's record carrying a second dial, a second release or a
stage it cannot have included — the hop verdict staying manual,
the full-profile TLS handshake and the connect-timer probe. The two long rounds (the historical
pre-#1119 relay, and the full-profile production timers with `--slow`, `--observations` and a
TLS upstream) run only with `RELAY_CHECK_PROFILE=full node --test
modules/web/src/test/js/dashboard-relay-check.test.mjs` (about twelve minutes).
