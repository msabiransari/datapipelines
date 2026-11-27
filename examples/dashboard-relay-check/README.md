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

The dashboard ids the tool will ask for (each with a fixed behavior):
  main answer and 20-frame stream: aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa01
  statuses 400 403 404 409 429 500: aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa10 aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa11 aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa12 aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa13 aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa14 aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa15
  streams: headers-delay aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa20, silent aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa21, destroy aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa22, end aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa23,
           heartbeat aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa24, big 48 MiB aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa25, long aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa33
  upstream timing: redirect aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa30, no-headers aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa31, trickle aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa32
  twenty held together: aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa40 .. aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa59
The client's files the tool will ask for: /js/datapipelines.js, /css/datapipelines.css,
  /css/datapipelines-theme-dark.css, /vendor/fonts/inter/inter-regular.woff2

Profiles: RELAY_CHECK_PROFILE=fast (about 15 s, for the self-test) or full (the default, about
4 minutes; the three 60-second checks run only with --slow).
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
PORT=8080 node examples/dashboard-proxy/proxy.mjs
```

**3. Run the check.** This session is the real output of exactly those two commands — the
reference relay, the fast profile, one line per rule family shown (the report is one
`PASS`/`FAIL`/`MANUAL`/`SKIP` line per rule, one indented line per subcheck):

```
$ node check.mjs --relay http://127.0.0.1:8080 \
      --sign-in-header 'X-Example-User: person-1' \
      --log /tmp/opencode/relay-stdout.log
PASS R1
  PASS R1.config the sign-in you gave: GET config answered 200; the stand-in saw GET /api/v1/dashboards/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa01/runtime/config
  PASS R1.parameters the sign-in you gave: POST parameters answered 200; the body passed byte for byte
PASS R7
  PASS R7.closed-set 47 upstream requests carried exactly DP-API-Key, Accept, Content-Type, Accept-Encoding: identity, DP-Correlation-Id (fresh each time) and the transport framing; DP-End-User-Id is permitted but unjudged before #1124; nothing the browser sent traveled
PASS R10
  PASS R10.non-stream-total a drip that outlives the total-answer deadline: the read ended error at 303 ms (expected 300 ± 10/100); 32 bytes arrived
  PASS R10.stream-idle a stream that goes silent after its headers: the read ended error at 300 ms after the headers (expected 300 ± 10/100)
PASS R13
  PASS R13.stream-hash the main stream's byte hash matches on both sides (frames, the split frame, the coalesced pair and the comment line; 857 bytes)
PASS R16
  PASS R16.heartbeat-arrival 2 heartbeat comment lines reached the browser while the stream was open
  PASS R16 at once
SKIP R18
  PASS R18.backpressure the reader blocked 200 ms; the relay took 11599872 bytes upstream in that window (bound 33554432)
  UNVERIFIED R18.retained retained bytes need the instrumented build (--observations with --relay-build); run the self-test's instrumented round
MANUAL R19 (served 20 of 20 together) a person checks the relay's own stream-limit policy — an open stream must not occupy a scarce worker; the relay may refuse beyond its limit with 503 proxy.busy and Retry-After
PASS R23
  PASS R23.abort-open-stream with a stream of the same caller open, the abort was answered in 6 ms (limit 2000); the stream was still open
PASS R24
  PASS R24.log-hygiene the fake key and the marker text are in no line of /tmp/opencode/relay-stdout.log
SKIP R25
  SKIP R25 no --origin given: a same-origin page needs none of this
PASS S2
  PASS S2.allowed-paths GET and HEAD of the js, the css, a theme sheet and a font answered with the stand-in's bytes and headers
…
RESULT: 19 rules PASS, 0 FAIL, 7 MANUAL, 4 SKIP — INCOMPLETE: R18.retained is unverified without --observations; S5.pause-resume is unverified without --observations
```

Exit `1` — and that is the honest baseline, not a failure: even the reference relay cannot exit
`0` from outside. The two retained-memory subchecks are `UNVERIFIED` without the instrumented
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
| `--second-sign-in-header 'Name: value'` | A second, different caller for the streams (#1124 preparation, below). |
| `--sign-in-cookie 'name=value'` | The session cookie your relay reads the caller from. |
| `--anti-forgery-header 'Name: value'` | The header your host's cross-site protection reads (sent on every POST). |
| `--origin <origin>` | The page's origin, when the page is cross-origin to the relay: checks the R25 CORS answers. Without it R25 prints `SKIP no --origin given: a same-origin page needs none of this`. |
| `--log <file>` | A file your relay writes its request log to (R24 reads it after the run). |
| `--only R14,R16` | Run only these rules; a partial run — the RESULT line says so and the exit code is 1. |
| `--slow` | The full profile's three 60-second checks (R10's production floors, R16's real heartbeat cadence). |
| `--through-hops` | The hop check (below): only R12, R14, R16 and a heartbeat stream, through a real proxy chain. Partial by definition. |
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

The rules are the relay document `docs/dashboard-relay.md`, once that document lands (#1120). What
each check sends, observes and prints:

| Rule | What is sent | What is observed | The line it prints |
|---|---|---|---|
| R1 | one request per route: config GET, parameters POST (262,144-byte at-limit body), visualizations POST (stream), abort POST; also the same under `B` | the stand-in's record of method, path (minus `B`) and body hash, byte for byte | `R1.config`, `R1.parameters`, `R1.visualizations`, `R1.abort` |
| R2 | nothing — fixture-owned (hostile path, method, query, non-UUID id) | — | `MANUAL R2 …` |
| R3 | every request carries the sign-in you gave | the run itself: a sign-in that does not work stops the run at its first request (exit 2); rejection is the fixture's | `MANUAL R3.fixture …`; no sign-in resolvable: `SKIP R3 your relay has no sign-in, or you did not tell the tool how to sign in` + exit 1 |
| R4 | nothing — fixture-owned (not-allowed id) | — | `MANUAL R4 …` |
| R5 | nothing — the host's own cross-site protection | — | `MANUAL R5 …` |
| R6 | the fake key is the relay's configured key | no answer header or body contains it | `R6.headers`, `R6.bodies` (+ `MANUAL R6.startup`) |
| R7 | one rich request: cookie, origin, referer, forged `DP-` headers, forged `x-forwarded-for` | the upstream header set is closed: `DP-API-Key`, `Accept`, `Content-Type`, `Accept-Encoding: identity`, fresh `DP-Correlation-Id`; `DP-End-User-Id` unjudged before #1124 | `R7.closed-set` |
| R8 | 262,144-byte POST twice: declared and chunked (the body embeds R24's markers) | the stand-in's body hash, both times; the over-limit 413 is fixture-owned | `R8.at-limit-declared`, `R8.at-limit-chunked` (+ `MANUAL R8.over-limit`) |
| R9 | a 302 (with a second listener as the target), an accept-never-answer, the stand-in's port closed then back | 302 → 502 `proxy.upstream_invalid`, target asked 0 times; silence → 504 within the headers deadline; closed → 502, then a normal request succeeds | `R9.redirect`, `R9.no-headers`, `R9.port-closed`; `R9.tls`, `R9.connect-timer` SKIP in the fast profile and are judged from the observation records in the full profile (a TLS upstream: `--stand-in-tls-cert`/`--stand-in-tls-key` when you use the stand-in; the untrusted-certificate half is the local suite's) |
| R10 | a drip that outlives the answer deadline; a stream silent after its headers | each cut within its deadline (+ tolerance); the 60-second production deadlines run only with `--slow` | `R10.non-stream-total`, `R10.stream-idle` |
| R11 | statuses 400, 403, 404, 409, 429, 500 | the browser sees each status the stand-in sent | `R11.statuses` |
| R12 | every answer of the run | pass-through headers (`Content-Type`, `Retry-After`, `DP-Correlation-Id`), the set headers (`Cache-Control: no-store, no-transform`, `X-Accel-Buffering: no`, `X-Content-Type-Options: nosniff`), forbidden absent (`Set-Cookie`, `Content-Encoding`, `Content-Length` on the stream) | `R12.pass-headers`, `R12.set-headers`, `R12.forbidden-absent` |
| R13 | the main stream: 20 frames, a comment line, one split frame, one coalesced pair | the byte hash of what the browser received equals the stand-in's | `R13.stream-hash` |
| R14 | headers-delay id; frames stamped in-band `{"seq":N,"sent_ms":…}` | headers first, then the first body byte; every complete frame within 150 ms of its stamp, split and coalesced included | `R14.headers-first`, `R14.frame-latency` |
| R15 | (by R14 and R12) | the same observations | `R15.report` |
| R16 | a healthy heartbeat stream the browser leaves at a recorded moment | the stand-in's socket closed by the relay within the cap (3 s fast / 10 s full); "at once" or on the next write | `R16.heartbeat-arrival` + `R16 at once` / `  FAIL R16 the relay never closed the upstream within …` |
| R17 | an upstream that ends normally; one destroyed mid-stream | end: normal 200 end, hash matches; break: the browser's connection cut, nothing after | `R17.normal-end`, `R17.upstream-break` |
| R18 | a 48 MiB stream; the browser blocks 200 ms mid-read, then consumes; a second stream is left mid-stream | accepted upstream in the window (bound 32 MiB), ordered completion to the last byte, the upstream released; retained ≤ 1 MiB through `--observations` | `R18.backpressure`, `R18.ordered-completion`, `R18.retained` (UNVERIFIED without observations), `R18.release` |
| R19 | twenty streams held together | how many were served together (the worker-occupancy policy is a person's check) | `MANUAL R19 (served N of 20 together) …` |
| R20 | the 429's full error envelope | status, `Content-Type`, `Retry-After`, `error.code`, `error.details`, `schema_version`, `correlation_id` equal; the texts may differ | `R20.error-passage` |
| R21 | (passive) the relay-made answers of R9/R10 | the envelope shape and the code/status pair | `R21.envelope-passive` |
| R22 | nothing — a sign-in ending mid-stream is inside the relay's session | — | `MANUAL R22 …` |
| R23 | a long stream held open; an abort POSTed mid-stream | the abort answered within 2 s while the stream is still open | `R23.abort-open-stream` |
| R24 | (by R8's markers) | no line of the `--log` file contains the fake key or the markers | `R24.log-hygiene` (SKIP without `--log`, exit 1) |
| S2 | GET and HEAD of the four file shapes | each relayed with the stand-in's bytes and headers; the negatives are fixture-owned | `S2.allowed-paths` |
| S3 | file requests with `If-None-Match`, `Accept`, a cookie | upstream carried only `Accept`, `Accept-Encoding: identity`, `If-None-Match` — no key, no cookie | `S3.file-headers` |
| S4 | matching and non-matching `If-None-Match` | 304 with the validator, no body, no `Set-Cookie`, `nosniff` set | `S4.conditional` |
| S5 | a 3 MiB file to completion | complete and in order; bounded memory through `--observations` | `S5.completeness`, `S5.pause-resume` (UNVERIFIED without observations) |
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
and the check's deadlines — and your relay's timers must match it. **`full` is the default**
(about 4 minutes); `fast` (about 15 s, what the self-test runs) shrinks every deadline so a broken
relay fails in seconds instead of minutes, and **cannot certify**: a relay can hold 300 ms
deadlines and still violate the 60-second ones. Only a full run certifies, and a full run needs
everything — the sign-in option, `--log`, `--observations` with `--relay-build`, `--slow`
(the 60-second checks, R9.no-headers and R10, print SKIP without it and the run is INCOMPLETE),
and a TLS upstream so `R9.tls` is judged (`--stand-in-tls-cert`/`--stand-in-tls-key` when you use
the stand-in); missing any of them is exit 1, not a shorter pass.

| | fast | full (`--slow`) |
|---|---|---|
| the relay's timers (connect / headers / answer / idle) | 100 / 300 / 300 / 300 ms | 5000 / 60000 / 60000 / 60000 ms |
| the check's tolerance (early / late) | 10 / 100 ms | 100 / 1000 ms |
| R14 frame deadline / headers-first | 150 / 150 ms | 150 / 300 ms |
| R16 heartbeat cadence / at-once window / cap | 100 / 300 / 3000 ms | 1000 / 1000 / 10000 ms |
| R18, S5 reader's block | 200 / 100 ms | 3000 / 3000 ms |

The reference relay gets the matching timers: `RELAY_CONNECT_MS=5000 RELAY_HEADERS_MS=60000
RELAY_ANSWER_MS=60000 RELAY_SILENCE_MS=60000` for full, `100/300/300/300` for fast.

## The hop check

`node check.mjs --relay <public address> --through-hops` runs only R12, R14, R16 and a
heartbeat-only stream, and reports heartbeat arrival independently of the relay's own claims. Each
hop's documented idle cutoff in the relevant response direction must allow at least 60 seconds,
and the total timeout must sit above the longest refresh. Per-hop settings and controlled evidence
are collected to distinguish a hop's cutoff from the relay's 60-second upstream-idle timeout;
without independent evidence H3 is labeled manual/unverified even when heartbeats arrive for 90
seconds. The run is partial by definition (the RESULT line says so, the exit code is 1): it
certifies the hops, not the relay.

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
3. **The check writes `tokens.json`** — an array of `{"case","token","at"}`, one token per
   scheduled case. The instrumented relay reads it and binds each case's evidence to its token.
4. **The instrumented relay appends lines to `records.jsonl`**: per-route lifecycle records
   (`token: null`, a `correlation_id`, the `route`/`dashboard`/`stream`) and per-case records
   carrying the case's token. A record's shape is
   `{"schema_version":1,"kind":"relay-check-observation","run_id","build","relay_port","token","correlation_id","route","dashboard","stream","events":[…],"at"}`.
   The check polls for its tokens and validates every field against the manifest and the run —
   a record from another run, build or port, a stale record (written before the claim) or one
   with an empty `events` array is refused.
5. **The event sequence is the evidence**, not summary numbers: `dial_start`, `connected{dial_ms}`,
   `tls_verified`, `tls_refused{code}`, `headers`, `writer_paused{retained}`,
   `writer_progress{retained}`, `writer_resumed`, `extra_read{bytes}`,
   `completed{read_bytes,written_bytes}`, `disconnected`, `released{retained}`. The writer must
   pause before it resumes, complete (or be disconnected) before it is released, read nothing
   upstream while paused (an `extra_read` during a pause is a FAIL), and the retained high-water
   must stay within 1 MiB per stream.

The reference instrumentation is the surgery in the self-test
(`modules/web/src/test/js/dashboard-relay-check.test.mjs`): it instruments the reference relay's
backpressure pump to emit the event sequence and to answer the token protocol — a host porting
the observation to its own relay copies that block. One case record, real:

```
{"schema_version":1,"kind":"relay-check-observation","run_id":"bb8c5f4c-…","build":"ref-211e20d6fdbb","relay_port":10104,"token":"7b929935-…","correlation_id":"e1790e3c-…","route":"visualizations","dashboard":"aaaaaaaa-…-aa25","stream":true,"events":[{"ev":"dial_start"},{"ev":"connected","dial_ms":1},{"ev":"headers"},{"ev":"writer_paused","retained":65537},{"ev":"writer_resumed"},{"ev":"writer_paused","retained":65537},{"ev":"writer_resumed"},{"ev":"completed","read_bytes":50331648,"written_bytes":50331648},{"ev":"released","retained":0}],"at":1795756726842}
```

The session above, rerun with the instrumented relay and `--observations /tmp/obs --relay-build
ref-211e20d6fdbb`, closes the three and is the tool's one clean exit:

```
PASS R18
  PASS R18.retained the writer paused and resumed in order, read nothing while paused, and held at most 262124 bytes of one stream (bound 1048576)
…
RESULT: 21 rules PASS, 0 FAIL, 7 MANUAL (the fixture's rejection and access checks), 2 SKIP — the relay passed every transport check this tool can see; the MANUAL lines are the fixture's and the person's to hold
```

Exit `0`.

## The second sign-in (#1124 preparation)

`--second-sign-in-header` names a second, different caller for the streams. Before #1124 the tool
uses it only to check the wiring — both callers must reach their own streams — and R7 does not
judge `DP-End-User-Id`; the two-login parity rules land with #1124 and this option is their
preparation.

## Running the self-test

`node --test modules/web/src/test/js/dashboard-relay-check.test.mjs` — the fast profile: the
reference relay clean at both terminal states, files on and off, every rule planted red once (the
G2 ledger), the observation contract refusing every fault it exists to catch. The two long rounds
(the historical pre-#1119 relay, and the full-profile production timers) run only with
`RELAY_CHECK_PROFILE=full node --test …` and take about ten minutes together; Gradle runs the fast
five under a 90-second file bound and skips the rest.
