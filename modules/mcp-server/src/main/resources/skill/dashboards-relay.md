---
area: dashboards
layer: reference
purpose: Building the relay in the host application's own backend, in any language — the rules R1 to R25, S1 to S6 and H1 to H7, the algorithm, the ten steps and the checking tool.
---

# Build the relay for an embedded dashboard

The relay is a small part of the host application's backend. It carries the dashboard's four runtime
requests from the browser to Datapipelines and adds the dashboard key on the way, so the key never
reaches the page. The relay is what the option `proxyBaseUrl` and the `proxy.*` codes call the proxy;
a reverse proxy, load balancer or content delivery network in front is a hop, never "the proxy".
The full text, with the reasons, the stack and hop tables and a real run, is `/docs/dashboard-relay`
(served by the product, no key needed).

## Who does what

- **You (the agent)** write the relay's code in the host's own language and framework, its tests, and the
  NAMES of the settings a person fills (for example `DASHBOARD_KEY`, `DP_BASE_URL`, the dashboard id per
  environment). You never see, hold or write down the key.
- **The person** mints the `dashboard` key, binds it to the dashboard's folder, puts it into the host's
  secret configuration, and deploys.
- The dashboard id is a UUID: the person reads it in the address bar of the dashboard's page
  (`/dashboards/<id>`), you read it from `dashboards_get` or the listing. Import and promotion keep the id;
  a dashboard authored separately on another instance has another id. Keep it as a setting per environment.

## The rules

`B` is the relay's base path (may be empty). `DP` is the Datapipelines base address.

**Routes.**
- R1: exactly four routes under `B`: `GET /api/v1/dashboards/{id}/runtime/config`,
  `POST /api/v1/dashboards/{id}/runtime/parameters`, `POST /api/v1/dashboards/{id}/runtime/visualizations`,
  `POST /api/v1/dashboards/{id}/runtime/refreshes/{refresh}/abort`; `{id}`, `{refresh}` are UUID text; upstream
  is `DP` plus the path after `B`, unchanged.
- R2: any other path or method, a non-UUID id, any query string → the relay's own 404 `proxy.not_found`, nothing
  sent upstream (`..` and encoded slashes included).

**Who may call.**
- R3: the host's own sign-in is checked before any upstream call; nobody signed in → 401 `proxy.unauthenticated`.
- R4: the host's own rule decides per person and per dashboard id; no → 404 `proxy.not_found`, nothing upstream.
- R5: with a cookie sign-in, every POST carries the host's usual anti-forgery check.
- R6: the key is read from secret configuration at start (refuse to start without it); never in a page, answer,
  error or log; one key per host application and environment.

**The request to Datapipelines.**
- R7: exactly these headers: `DP-API-Key`; `Accept` and, on a POST, `Content-Type` as the browser sent them;
  `Accept-Encoding: identity`; `DP-Correlation-Id` (a fresh v4 UUID, or the host's request id when it is one);
  `DP-End-User-Id` whenever a person is signed in, built only from the relay's own sign-in record, never the request.
  Nothing else travels: no `Cookie`, `Authorization`, anti-forgery header, `Origin`, `Referer`, forwarding
  header, `Last-Event-ID`, or `DP-` header from the browser.
- R8: a POST body passes byte for byte, never parsed; above 262,144 bytes → 413 `proxy.body_too_large` before any
  upstream call.
- R9: verify the certificate; never follow a redirect (3xx → 502 `proxy.upstream_invalid`; only a 304 on a file
  route passes, S4); 5 s to connect, 60 s for the answer's headers; cannot connect → 502
  `proxy.upstream_unreachable`; headers too late → 504 `proxy.upstream_timeout`; keep serving after either.
- R10: the three plain routes have 60 s for the whole answer; the stream has no total limit, only 60 s of
  upstream silence (four missed heartbeats), which is R17's cut.

**The answer to the browser.**
- R11: the upstream status, unchanged.
- R12: pass `Content-Type`, `Retry-After`, `DP-Correlation-Id`; set `Cache-Control: no-store, no-transform`,
  `X-Accel-Buffering: no`, `X-Content-Type-Options: nosniff`; nothing else (no `Set-Cookie`, no
  `Content-Encoding`, no `Content-Length` on the stream).
- R13: the body is the upstream's bytes in order, never parsed, re-framed, compressed or added to.
- R14: on the stream, send the headers when they arrive and flush every piece as it arrives.
- R15: nothing between the relay and the socket holds or wraps these answers (compression, caching, entity-tag
  filters, body-capturing loggers, error wrappers).
- R16: when the browser leaves, close upstream within 1 s of being told; a stack that learns of it only on a
  failed write closes at the latest at the second write after it (two heartbeats, 30 s).
- R17: upstream ends normally → end normally; upstream breaks or R10's silence passes after the start → cut the
  browser's connection, write nothing more, never an error body into a started stream.
- R18: when the browser reads slowly, stop reading upstream; what one stream holds is bounded (1 MiB is ample).
- R19: an open stream does not hold a scarce worker (non-blocking I/O, or a pool sized for the streams); beyond
  the relay's own limit → 503 `proxy.busy` with `Retry-After`.
- R20: an answer that is not a success passes with its status, `Content-Type`, `Retry-After` and body; the relay
  may replace `error.message` and `error.user_message` and remove `error.doc_url`, nothing else; it never
  retries and never changes the status.
- R21: the relay's own answers are `{"error": {"code": …, "message": …, "details": {…}}}` with the eight codes
  below (`user_message` and host members may be added).
- R22: a sign-in that ends during a stream does not cut it; the next request meets R3.
- R23: the abort route is answered while a stream of the same person is open.
- R24: one log line per request: route, dashboard id, status, duration, bytes sent, correlation id, whether the
  browser left; never the key, a body, a selection or the upstream's message text.
- R25: a page on another origin: answer the preflight with the exact origin (never `*` with cookies),
  `Access-Control-Allow-Methods: GET, POST`, the allowed request headers by name, `Access-Control-Allow-Credentials:
  true` when cookies are used, `Access-Control-Expose-Headers: Retry-After, DP-Correlation-Id`, `Vary: Origin`; the
  real answers of the four routes (forwarded and the relay's own) carry the same origin, credentials when used,
  `Expose-Headers` and `Vary: Origin`; methods and request-header names are the preflight's; files carry none.

**The relay's codes.** `proxy.not_found` 404; `proxy.unauthenticated` 401; `proxy.body_too_large` 413;
`proxy.busy` 503; `proxy.upstream_unreachable` 502; `proxy.upstream_invalid` 502; `proxy.upstream_timeout` 504;
`proxy.failed` 500.

**The client's files** (the script `/js/datapipelines.js`, the stylesheet `/css/datapipelines.css`, themes
`/css/datapipelines-theme-<name>.css`, fonts at `../vendor/fonts/<family>/<file>` relative to the stylesheet).
- S1: per deployment, the page loads them (a) from `DP`, named in the page's content security policy, or (b) through
  the host under `B`; never copied into the host's build.
- S2: for (b), answer `GET` and `HEAD` only for `B/js/datapipelines.js`, `B/css/datapipelines.css`,
  `B/css/datapipelines-theme-<name>.css` (1 to 40 lower-case letters), `B/vendor/fonts/<family>/<file>` (each
  segment 1 to 100 of letters, digits, `.`, `_`, `-`, not `.` or `..`); anything else is R2's 404.
- S3: upstream carries `Accept`, `Accept-Encoding: identity` and `If-None-Match` when sent, and NO key.
- S4: pass status 200, 304 or 404 and `Content-Type`, `Content-Length`, `ETag`, `Cache-Control`; set nosniff; a
  304 has no body and is not a redirect.
- S5: R9 (any other 3xx → 502), R10, R18 and R24 hold; the stream rules do not.
- S6: sign-in for the files is the host's choice; they hold no data.

**The hops in front** (a person checks each from the hops' settings; the hop check adds observations).
- H1: no hop holds the stream. H2: no hop compresses it. H3: every hop's silence limit is 60 s or more.
- H4: every hop's whole-request limit is above the dashboard's refresh limit (600 s by default, 900 s at most), or
  `timeouts.refresh_seconds` is set below it.
- H5: the browser reaches the relay over HTTP/2 or HTTP/3. H6: a platform that cannot stream, or cannot meet H3
  or H4, cannot host the relay. H7: H1 to H4 hold between the relay and `DP` too.

## The standing rule: who is asking

A value chosen in a browser is a request, never proof. When rows depend on the person, the query checks the
request against a value the host's backend sets, and returns no rows otherwise. That value is `DP-End-User-Id`: the
relay sets it from its own sign-in record (`endUserIdFor(caller)` beside the sign-in check), and R7 keeps a browser
from setting it. How a dashboard and its pipelines use it is the `dashboards-end-user` reference.

## Errors

Every answer the four routes, the stream and the client can give, with what each side does, is the
`dashboards-errors` reference. Read it before you write the relay's error branches: one branch per class in its
class table, not per code.

## The algorithm

In this order; each line names its rule.

```text
path not B or under B, or a query string -> 404 proxy.not_found (R1, R2)
OPTIONS: allowed other origin, Origin equals it, a route's path -> 204 preflight, else 404 (R25)
files served through B, GET or HEAD, an S2 path -> relay_file, never the key (S1, S2, S3, S4, S5)
match method and path to the four routes (R1); else 404 proxy.not_found (R2)
person = host sign-in, once; none -> 401 proxy.unauthenticated (R3, R22)
host rule refuses person for this id -> 404 proxy.not_found (R4)
cookie sign-in and POST: anti-forgery check refuses -> the framework's answer, nothing upstream, end (R5)
stream route: check the limit and take a place in one step; full -> 503 proxy.busy, Retry-After (R19)
POST: read at most 262,145 bytes; more than 262,144 -> 413 proxy.body_too_large (R8)
headers = key header, Accept, Content-Type on POST, Accept-Encoding identity, new correlation id (R6, R7)
      a person signed in: DP-End-User-Id = endUserIdFor(person), from the sign-in only, never the request (R7)
not the stream: whole-answer clock, 60 s from here, the start of the upstream request, the dial included (R10)
      it ends: before the relay's headers -> 504 proxy.upstream_timeout; after them -> cut (R10, R17)
connect with certificate check within 5 s; fail -> 502 proxy.upstream_unreachable (R9)
send; headers within 60 s; late -> 504 proxy.upstream_timeout (R9)
3xx -> 502 proxy.upstream_invalid (R9)
if still open: send status, the R12 headers and cross-origin headers now; flush (R11, R12, R14, R24, R25)
loop: read a piece (R10 timers); EOF -> finish via end; break or timer -> cut via end (R17)
      write and flush (R13, R14); write not done -> stop reading and the silence clock until it is,
      then the silence clock starts again from zero (R18, R10)
      paused 60 s with no write progress -> cut via end; each completed write restarts that clock (R18, R17)
browser gone at any point -> end, which closes upstream: within 1 s of being told, else at the failed write (R16)
relay_file: no key, no R25 headers; connect, headers, whole-answer clocks; 304 passes, no body; S4 headers (S3, S4)
relay_file fails: proxy.upstream_unreachable, proxy.upstream_timeout, other 3xx -> proxy.upstream_invalid (S5)
relay-made errors: end checks headers, then sends the envelope with R12 headers or cuts if sent (R17, R21, R24)
R25 headers: a runtime route's answers; none before a route matched or on any answer of a file request (R25)
end: serialize the check, mark, decision and start of a terminal response with header commitment (R24)
      already ended -> return. Mark ended, then initiate the action. Browser departure supplies none (R16, R24)
      winner always stops the clocks, closes upstream, gives back a held place and logs once (R19, R24)
```

The timers: connect 5 s from dial start; headers 60 s from connection; a plain or file answer 60 s from the start of
the upstream request, the dial included: 504 before the relay's headers, a cut after; stream silence 60 s from the
headers or the last byte, counted only while reading, from zero when reading resumes; while paused for a slow browser,
60 s without write progress cuts, each completed write restarts it. The browser's body upload is on none of them.
R19's "one step": nothing awaited between the check and the count (an atomic counter or a lock), so two starts at the
last free place get one place and one 503. Serialize end with a per-request lock or one uninterrupted event-loop
turn. Wait for I/O outside that step.

## Build it in ten steps

Each step ends with an automated test that fails when the step is wrong. The refusals and access decisions (R2,
R3, R4, R5, R8's 413, S2's refusals) and the end user's id are proven by the host's own tests on its own fixture;
the checking tool reports transport outcomes and prints those as `MANUAL`.

1. The four routes and the 404 (R1, R2).
2. Sign-in and the allow decision: 401 and 404 with nothing upstream (R3, R4, R5).
3. The upstream request with its exact headers; a test upstream asserts the set (R7). And the end user's id, with
   two people whose expected ids the test knows:
   - each calls all four routes: every upstream request carries exactly its own person's expected id;
   - their calls interleaved, one person's stream still open while the other calls: never the other's id;
   - every such request also carries a browser `DP-End-User-Id` header and `end_user_id` in the body: upstream
     still gets the expected id, and the browser's value is in no upstream header;
   - nobody signed in while sign-in is required, the browser sending the header: 401 `proxy.unauthenticated`, nothing
     upstream.
4. The three plain routes end to end: statuses, the three passed and three set headers, the body bytes (R8, R11 to
   R13, R20).
5. The stream, unbuffered, through the real middleware stack: each frame within 150 ms (R14, R15).
6. Leaving, cut and silence (R16, R17, R10): the test asserts the stack's own R16 case, within 1 s of being told
   or at the second write after the browser left.
7. Back-pressure: a reader that stops; the stream's memory stays under 1 MiB (R18).
8. Limits and the relay's own errors (R8, R9, R19, R21).
9. Logging: the key and a body marker are in no log line (R6, R24).
10. In this order: the checking tool against the relay and its stand-in until no line says `FAIL` and every reason
    for an incomplete run is covered by the host's own tests or the full-profile setups; then the hop check on a
    test deployment the host owns, read as observations; then a person reads every hop's settings for H3 and H4.

## The checking tool

`examples/dashboard-relay-check/check.mjs` (Node, no dependency) checks a running relay against a stand-in for
Datapipelines with a fake key. `--print-setup` prints the stand-in's address, the fake key and the dashboard ids;
point the relay at them, then run it with `--relay`, `--base-path`, a test sign-in, `--log` and `--slow`. Run the
checking tool and paste its result in your handback. The exit code is 0 only when every mandatory check passed, 1
when one failed or could not be judged, 2 for a usage or setup error. `MANUAL` lines are the host's own tests or a
person's checks: name the test that covers each in the handback. The hop check (`--through-hops`) runs on a test
deployment the host owns, behind its real hops, wired to the stand-in with the fake key and a test sign-in, never
on a relay that holds a real key; it is partial and exits 1, and its `H3` line stays `MANUAL`. A worked relay in
Kotlin on Spring WebFlux is `examples/dashboard-relay-spring/`: its own tests hold the `MANUAL` refusals, and its
build runs this tool's full profile and its connect-limit probe against it.

The tool sends no end user's id and does not check where `DP-End-User-Id` comes from: it prints `MANUAL R7.end-user`,
which step 3's identity tests answer. The worked ones are the Node example's
`modules/web/src/test/js/dashboard-proxy.test.mjs` and the Spring example's
`examples/dashboard-relay-spring/src/test/kotlin/com/example/dashboardrelay/EndUserIdentityTest.kt`.
