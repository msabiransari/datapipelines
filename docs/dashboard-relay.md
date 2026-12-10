# Dashboard relay

**Status:** v1.1 (normative: the contract every host's relay follows, in any language)
**Owner:** datapipelines.co core
**Last updated:** 2026-12-10

This document is for a team that shows a released Datapipelines dashboard inside its own application. It tells you
how to build the small server-side piece that carries the dashboard's requests: the **relay**. You can build it in
any language. Every rule has an id (`R14`); the checking tool, the agent manual and the error reference use the same
ids.

Words used here:

- **Relay** — the piece of your backend this document describes. The relay is what the option `proxyBaseUrl` and
  the `proxy.*` codes call the proxy.
- **Reverse proxy, load balancer, content delivery network** — the hops in front of your application. They are
  never called "the proxy" here.
- **The client** — the datapipelines-dashboard client: one script and one stylesheet that draw the dashboard in the
  browser.
- **`DP`** — the Datapipelines base address, for example `https://datapipelines.example`.
- **`B`** — the base path you mount the relay under, for example `/dp`. It may be empty.

---

## 1. What a relay is

A relay is a part of your backend that passes four kinds of dashboard request from the browser to Datapipelines and
passes the answers back. It adds the dashboard key on the way in, so the key stays on your server. It also decides,
by your own sign-in, who may open which dashboard.

```text
 browser (your page + the client)
    |  four routes under B, with your own sign-in (cookie or header); no key
    v
 your relay (in your backend)
    |  the same four routes under DP, with DP-API-Key; no cookie, no sign-in
    v
 Datapipelines
```

- **Browser → relay:** the request body and `Accept` the client sends, plus your own sign-in (a cookie, or a header
  your page adds).
- **Relay → Datapipelines:** the same body, the key in the header `DP-API-Key`, and a few fixed headers (R7).
- **Datapipelines → relay → browser:** the status, three headers and the body, unchanged. One route, the refresh
  (`POST B/api/v1/dashboards/{id}/runtime/visualizations`), answers with a live stream of events (section 4).
- **Where the key lives:** in your server's secret configuration, read by the relay when it starts (R6).
- **What the browser never sees:** the key, the Datapipelines address (unless you load the client's files from it, S1 way (a) in section 3.8), and any other
  header Datapipelines sends.

## 2. Before you start

**What a person gives you.** Nobody gives the key to you in a chat, an email or a ticket, and never to an agent.

1. A **released** dashboard. A draft is never shown through a relay: the relay always shows the current release.
2. A **`dashboard` key**. A workspace admin creates it on the Keys page and binds it to the folder of dashboard
   names that holds your dashboard (for example `acme/finance/`). The key can open only the dashboards under its
   folders, and only through the dashboard runtime routes; the relay passes just the four of R1. A person puts the
   key into your server's secret configuration. Your code reads it from there by a setting name; you write down the
   setting name, never the value.
3. **The Datapipelines base address** `DP` for each environment (test, production).

**Where each dashboard's id comes from.** The relay and the page name a dashboard by its **id**: a UUID such as
`3f2b8c1e-5d4a-4e7b-9c0f-1a2b3c4d5e6f`, never its name.

- A person reads the id in the browser's address bar on the dashboard's own page in Datapipelines:
  `DP/dashboards/<id>`. An agent reads it from the dashboard's listing or from `dashboards_get`.
- The id stays the same when the dashboard moves to another Datapipelines instance by promotion or by export and
  import: the import keeps the exported id. A dashboard authored separately on each instance has a different id on
  each.
- So keep the id as a **setting per environment**, beside `DP`. It costs nothing, and it is right in both cases.

**What you decide.** Write each decision down before you write code.

1. **The base path `B`.** All four routes and (for S1 way (b)) the client's files live under it.
2. **How your application knows who is calling.** Your existing sign-in: a session cookie, or a header your page
   sends. The relay uses it as it is (R3).
3. **Which people may open which dashboard.** Your own rule, applied to the dashboard id (R4).
4. **Same origin or another origin.** Is the page served from the same origin (scheme, host and port) as the relay?
   Same origin is simpler. Another origin needs R25.
5. **Where the page loads the client's files from:** the Datapipelines address, or through your relay (S1).
6. **Who may see the data.** Read section 3's standing rule and section 14 first. An embedded dashboard shows the same
   data to everyone who may open it.

## 3. The rules

Each rule below says what the relay does, why, and how to check it. "Tool:" names the checking tool's line for the
rule (section 13). "Tool, MANUAL line:" means the tool prints a `MANUAL` line for it: a person checks it, by a test
of their own. "You:" means a person checks it.

### 3.1 Routes

| Rule | What the relay does | Why | How to check |
|---|---|---|---|
| R1 | The relay serves exactly four routes: `GET B/api/v1/dashboards/{id}/runtime/config`, `POST B/api/v1/dashboards/{id}/runtime/parameters`, `POST B/api/v1/dashboards/{id}/runtime/visualizations`, `POST B/api/v1/dashboards/{id}/runtime/refreshes/{refresh}/abort`. `{id}` and `{refresh}` are UUID text (8-4-4-4-12 hexadecimal digits). Datapipelines writes them in lower case and the reference relay accepts only lower case, so keep each id as Datapipelines shows it. The upstream address is `DP` followed by the path after `B`, unchanged. | These four are all the client needs. Any other Datapipelines route would let a browser use the key for something it was not given for. The list of refreshes is left out on purpose: Datapipelines keeps a key's refreshes under the key, not under the person, so relaying it would show one person another's refreshes and, with their ids, let them abort those; build your own per-person history if you want one. | Tool: `PASS R1` (`R1.config`, `R1.parameters`, `R1.visualizations`, `R1.abort`). |
| R2 | Any other path or method, an id that is not UUID text, or any query string is answered by the relay itself with 404 `proxy.not_found`, and Datapipelines is not called. | A fifth path must never reach Datapipelines with the key on it. `..` and encoded slashes are other paths too. | Tool, MANUAL line: `MANUAL R2`. Write a test that sends another method, a fifth path, a query string, a non-UUID id, `..` and `%2F`, and asserts 404 and no upstream call. |

### 3.2 Who may call

| Rule | What the relay does | Why | How to check |
|---|---|---|---|
| R3 | Before any upstream call the relay establishes who is calling, with the host's own sign-in. Nobody signed in: 401 `proxy.unauthenticated`, no upstream call. A host that shows a dashboard to the public writes that down as its decision; R3 is then its only exception. | The key opens the dashboard for anyone who reaches the relay. Your sign-in is the only thing that limits who that is. | Tool, MANUAL line: `MANUAL R3.fixture`. Write a test: no sign-in → 401 `proxy.unauthenticated`, no upstream call. |
| R4 | The relay decides by the host's own rules whether this person may open this dashboard id. No: 404 `proxy.not_found`, the same answer as for an unknown id, no upstream call. | The same 404 tells a stranger nothing about which dashboards exist. | Tool, MANUAL line: `MANUAL R4`. Write a test with a person who may not open the id → 404 and no upstream call. |
| R5 | When sign-in rides a cookie, every POST carries the host's usual protection against forged cross-site requests. | A browser sends cookies with requests that another site starts. Three of the four routes are POSTs. | Tool, MANUAL line: `MANUAL R5`. Your framework's anti-forgery test on the three POST routes. |
| R6 | The key is read from the host's secret configuration when the relay starts; the relay refuses to start without it. It never appears in a page, an answer, an error or a log. One key per host application and environment. | A key in a page or a log is a key anyone can copy. One key per application keeps one application's traffic from using up another's budget (section 10). | Tool: `PASS R6` (`R6.headers`, `R6.bodies`); its `MANUAL R6.startup` line: start the relay without the key and see it refuse. |

### 3.3 The request to Datapipelines

| Rule | What the relay does | Why | How to check |
|---|---|---|---|
| R7 | The upstream request carries exactly these headers: `DP-API-Key` (the key); `Accept` and, on a POST, `Content-Type`, both as the browser sent them; `Accept-Encoding: identity`; `DP-Correlation-Id`, a fresh version-4 UUID (or the host's own request id when that is one); and, whenever a person is signed in, `DP-End-User-Id`, the end user's id, which the relay builds only from its own sign-in record (section 3.10). Nothing else the browser sent travels: no `Cookie`, no `Authorization`, no anti-forgery header, no `Origin`, no `Referer`, no forwarding header, no `Last-Event-ID`, and never a `DP-` header from the browser. | Datapipelines trusts only the key. A header from the browser could carry your users' cookies to another server, or pretend to be something only your relay may say. `identity` keeps the stream uncompressed. | Tool: `PASS R7` (`R7.closed-set`). The full list is the table in section 3.6. Where `DP-End-User-Id`'s value comes from is not the tool's: it prints `MANUAL R7.end-user`, and your own tests hold it (section 3.10). |
| R8 | A POST body is passed byte for byte: not parsed, not rewritten. A body above 262,144 bytes is refused with 413 `proxy.body_too_large` before any upstream call. | Parsing and writing again changes bytes (numbers, key order) that Datapipelines checks. The bound stops one request from filling the relay's memory. | Tool: `PASS R8` (`R8.at-limit-declared`, `R8.at-limit-chunked`); its `MANUAL R8.over-limit` line: send 262,145 bytes, with `Content-Length` and without it, and see 413 and no upstream call. |
| R9 | The upstream call verifies the certificate, never follows a redirect (a 3xx answer becomes 502 `proxy.upstream_invalid`; the one exception is a 304 on a client-file route, S4), waits 5 s at most to connect and 60 s at most for the answer's headers. Cannot connect: 502 `proxy.upstream_unreachable`. Headers too late: 504 `proxy.upstream_timeout`. The relay keeps serving after either. | A redirect could send the key to another address. Without the two limits, a dead Datapipelines would hold the browser's request open forever. | Tool: `R9.redirect`, `R9.no-headers` and `R9.port-closed` from outside. `R9.tls` and `R9.connect-timer` need the setups in section 13; while either is `UNVERIFIED` the rule line reads `SKIP R9`, even with the other three passed, and the run is incomplete. |
| R10 | On the three routes that are not the stream, the whole answer has 60 s. On the stream there is **no** limit on the whole answer; the only limit is silence: 60 s without one byte from upstream (four missed heartbeats) is a broken upstream, R17. | A refresh may run for many minutes (section 10) and sends a heartbeat every 15 s, so silence, not length, shows that it is broken. | Tool: `PASS R10` (`R10.non-stream-total`, `R10.stream-idle`, `R10.idle-reset`). Section 4 has the exact timers. |

### 3.4 The answer to the browser

| Rule | What the relay does | Why | How to check |
|---|---|---|---|
| R11 | The status is the one Datapipelines sent. | The client decides what to do from the status and the code. A changed status changes that decision. | Tool: `PASS R11` (`R11.statuses`). |
| R12 | Three headers pass from the upstream answer when present: `Content-Type`, `Retry-After`, `DP-Correlation-Id`. The relay sets three on every answer of these routes: `Cache-Control: no-store, no-transform`, `X-Accel-Buffering: no`, `X-Content-Type-Options: nosniff`. Nothing else passes: no `Set-Cookie`, no `Content-Encoding`, no `Content-Length` on the stream. | `no-transform` and `X-Accel-Buffering: no` ask the hops in front not to compress or hold the answers. Datapipelines' own cookies and lengths do not belong to your origin. | Tool: `PASS R12` (`R12.pass-headers`, `R12.set-headers`, `R12.forbidden-absent`). |
| R13 | The body is the upstream's bytes, in order, unchanged: never parsed, re-framed, compressed or added to. The one exception is section 3.7: the two texts and the `doc_url` of an error envelope. | The client reads the stream frame by frame; a changed byte breaks a frame. | Tool: `PASS R13` (`R13.stream-hash`). |
| R14 | On the stream, the answer's headers are sent when the upstream's headers arrive, and each piece of the body is written and flushed when it arrives. A frame is never held for the next one. | A held frame is a chart that does not move. The tool allows 150 ms from the moment Datapipelines writes a frame. | Tool: `PASS R14` (`R14.headers-first`, `R14.frame-latency`). |
| R15 | Nothing in the host's stack between the relay's code and the socket may hold or wrap the answers of these routes: compression, caching and entity-tag filters, loggers that capture a body, error wrappers. | Each of these holds bytes or rewrites the body. Section 7 lists the usual ones per framework. | Tool: `PASS R15` (`R15.report`, by R14 and R12). |
| R16 | When the browser leaves, the relay closes the upstream request: within one second on a stack that is told of a closed connection as it happens; on a stack that learns of it only when a write fails, at the latest at the second write after it (two heartbeats, 30 s). A relay prefers the first kind of stack. | A refresh nobody watches still runs queries and holds one of the key's streams (section 10). | Tool: `PASS R16` (`R16.heartbeat-arrival` and a line saying which of the two kinds it saw). The tool's stand-in sends a heartbeat every second in the full profile, and the tool waits at most 10 s (3 s in the fast profile) for the upstream to close; its README has the numbers. |
| R17 | When the upstream ends normally, the answer ends normally. When the upstream breaks, or R10's silence limit passes, after the answer has started, the relay cuts the browser's connection without a normal end and writes nothing more. An error body is never written into a started stream. | After the status line is sent, the only way to say "broken" is to cut. A body written into the stream would look like data. The client shows a cut stream as a lost connection. | Tool: `PASS R17` (`R17.upstream-break`, `R17.normal-end`). |
| R18 | When the browser reads slowly, the relay stops reading the upstream until the browser has taken what it holds. What one stream may hold in memory is bounded (1 MiB is ample). | Without this, one slow phone makes the relay hold a whole refresh in memory, and many make it run out. | Tool: `PASS R18` (`R18.backpressure`, `R18.ordered-completion`; `R18.retained` and `R18.release` need the instrumented round, section 13). |
| R19 | An open stream does not occupy a scarce worker. The relay uses non-blocking I/O, or a pool sized for the number of streams it expects at once. It may refuse beyond its own limit with 503 `proxy.busy` and `Retry-After`. | A stream stays open for the whole refresh. Twenty open streams on twenty workers of a pool of twenty stop every other page of your application. | Tool, MANUAL line: `MANUAL R19` (it reports how many of 20 streams it held at once). Check your server's worker model in section 7. |
| R20 | An answer from Datapipelines that is not a success passes with its status, `Content-Type`, `Retry-After` and body (section 3.7 aside). | The client reads `error.code` and `error.details` to decide what to show and whether to retry. | Tool: `PASS R20` (`R20.error-passage`). |
| R21 | The relay's own answers use the product's envelope in its smallest form, `{"error": {"code": …, "message": …, "details": {…}}}`, with the eight codes of section 3.5 and no others. A relay may add `user_message`, the text for a person. The host may add members beside `error` or inside it (a request id). | The client reads every refusal the same way, whoever made it. | Tool: `PASS R21` (`R21.envelope-passive`). |
| R22 | A sign-in that ends while a stream is open does not cut the stream (it ends by itself within the refresh limit); the next request is answered by R3. | Cutting a running refresh gains nothing: its data was allowed when it started. | Tool, MANUAL line: `MANUAL R22`. A test: end the sign-in during a stream; the stream completes; the next request gets 401. |
| R23 | The abort route is relayed like the others and is answered while a stream of the same person is open. | The client posts an abort when a person changes a filter or leaves. A relay that runs one request per person at a time never answers it. | Tool: `PASS R23` (`R23.abort-open-stream`). |
| R24 | One log line per request: the route's name, the dashboard id, the status, the duration, the bytes sent, the correlation id, whether the browser left. Never the key, a body, a selection or the upstream's message text. | These seven fields answer "what happened to this request"; the rest is a secret or a person's data. | Tool: `PASS R24` (`R24.log-hygiene`, when you pass `--log`). |
| R25 | A page on another origin than the relay is supported but not recommended. Then the relay answers the preflight for the four paths: the exact allowed origin (never `*` with cookies), `Access-Control-Allow-Methods: GET, POST`, the allowed request headers by name, `Access-Control-Allow-Credentials: true` when cookies are used, `Access-Control-Expose-Headers: Retry-After, DP-Correlation-Id`, `Vary: Origin`. The real answers of the four routes, forwarded or made by the relay, carry the same allowed origin, `Access-Control-Allow-Credentials` when cookies are used, `Access-Control-Expose-Headers` and `Vary: Origin`. The methods and the request-header names are the preflight's: the browser reads them there. The client's files carry none of these. | Without `Expose-Headers` the page cannot read `Retry-After`. Another origin also means cross-site cookies and an extra round trip for every POST. | Tool: `PASS R25` (`R25.preflight`, `R25.real-answers`, `R25.wildcard-credentials`, when you pass `--origin`). |

**The standing rule on who is asking.** A value chosen in a browser is a request, never proof. When the rows a person
may see depend on who the person is, a query checks the request against a value the host's backend sets, and returns
no rows otherwise. Today a dashboard cannot receive such a value from the relay, so an embedded dashboard shows only
data that every person allowed to open it may see (section 14).

### 3.5 The relay's own codes

| Code | Status | When |
|---|---|---|
| `proxy.not_found` | 404 | Not one of the four routes, a bad id, a query string (R2), or this person may not open this dashboard (R4). |
| `proxy.unauthenticated` | 401 | Nobody is signed in (R3). |
| `proxy.body_too_large` | 413 | The POST body is above 262,144 bytes (R8). |
| `proxy.busy` | 503 | The relay is at its own limit of open streams; send `Retry-After` (R19). |
| `proxy.upstream_unreachable` | 502 | The relay could not connect to Datapipelines within 5 s, or the certificate failed (R9). |
| `proxy.upstream_invalid` | 502 | Datapipelines answered with a redirect, or with something that is not HTTP (R9). |
| `proxy.upstream_timeout` | 504 | No answer headers within 60 s, or a plain answer took more than 60 s before the relay sent its headers (R9, R10). |
| `proxy.failed` | 500 | An error inside the relay itself, before the answer started. |

### 3.6 The headers

| Part | Header | Value | Why |
|---|---|---|---|
| Sent upstream | `DP-API-Key` | the key, from your secret configuration | Datapipelines trusts only the key. |
| Sent upstream | `Accept` | as the browser sent it | The client asks for JSON or for the event stream. |
| Sent upstream | `Content-Type` | as the browser sent it, on a POST only | The body is passed byte for byte (R8). |
| Sent upstream | `Accept-Encoding` | `identity` | A compressed stream cannot be flushed frame by frame. |
| Sent upstream | `DP-Correlation-Id` | a fresh version-4 UUID for each request | It joins your log line to Datapipelines' log for one request. |
| Sent upstream | `DP-End-User-Id` | the signed-in person's id, from your own sign-in record; not sent when nobody is signed in | A dashboard whose rows depend on the person filters by it (section 3.10). |
| Passed back | `Content-Type` | as Datapipelines sent it | It tells the client JSON from the event stream. |
| Passed back | `Retry-After` | as Datapipelines sent it | It tells the client how long to wait after 429 or 503. |
| Passed back | `DP-Correlation-Id` | as Datapipelines sent it | A person quotes it when they report a problem. |
| Set by the relay | `Cache-Control` | `no-store, no-transform` | Nothing caches a person's data; no hop compresses. |
| Set by the relay | `X-Accel-Buffering` | `no` | Hops that read it (nginx) pass the stream at once. |
| Set by the relay | `X-Content-Type-Options` | `nosniff` | The browser uses the stated type and never guesses. |
| Never passed | `Cookie`, `Authorization` | — | They are your users' sign-in, for your application only. |
| Never passed | your anti-forgery header | — | It is for your application only. |
| Never passed | `Origin`, `Referer`, `Forwarded`, `X-Forwarded-*` | — | They tell Datapipelines about your users and pages; it needs none of it. |
| Never passed | `Last-Event-ID` | — | There is no resume of a cut stream (section 14). |
| Never passed | any `DP-` header from the browser | — | Only the relay may speak for the key. |
| Never passed | `Set-Cookie` (back to the browser) | — | Datapipelines' cookies do not belong to your origin. |
| Never passed | `Content-Encoding` (back to the browser) | — | The body is never compressed (R13). |
| Never passed | `Content-Length` on the stream (back to the browser) | — | A stream has no length until it ends. |

### 3.7 What a relay does with an answer that is not a success

When Datapipelines answers with a status of 400 or more, the relay passes the status, `Retry-After` and the body
(R11, R20). It may change only three members of the error envelope: it may replace the two texts, `error.message` and
`error.user_message`, and it may remove `error.doc_url`. It changes nothing else. It never retries, and it never turns
one status into another.

The envelope's full shape, from the REST API (§4.2):

```json
{
  "schema_version": 1,
  "correlation_id": "uuid",
  "error": {
    "code": "pipeline.validation.cycle_detected",
    "message": "Pipeline dependency graph contains a cycle: fetch_orders → revenue → fetch_orders.",
    "user_message": "Your pipeline has a circular dependency. Remove one of the arrows.",
    "details": {
      "cycle_path": ["fetch_orders", "revenue", "fetch_orders"]
    },
    "doc_url": "https://datapipelines.co/docs/pipeline-contract#131-pipeline-validation-write-time"
  }
}
```

`message` is a technical text for developers, `user_message` is a text safe to show a person, `details` is structured
and depends on the code, and `doc_url` links to the public documents ([REST API §4.2](rest-api.md#42-error-envelope)).

**Every answer the four routes can give**, with its status, its `details`, both texts and what each side does with it,
is in the error reference `dashboards-errors`, served by Datapipelines at `DP/skill/dashboards-errors.md` (Markdown,
no key needed). Its table "What to do, by class" gives, for each class of answer, what the relay does, what the client
does and what to log. Write one branch per class in that table, as its columns say, not one per code. This document
does not repeat the table. Read it before you write the relay's error branches, and before you write the page's
handling.

### 3.8 The client's files

The client is one script, `/js/datapipelines.js`, and one stylesheet, `/css/datapipelines.css`. A theme sheet is
`/css/datapipelines-theme-<name>.css`. The stylesheet asks for its fonts by addresses relative to itself
(`../vendor/fonts/<family>/<file>`). All of these are public: no key, no sign-in.

| Rule | What the relay does | Why | How to check |
|---|---|---|---|
| S1 | A page gets the client's files in one of two ways, chosen per deployment: (a) from the Datapipelines address, which the browser must then reach and the page's content security policy must name for scripts, styles and fonts; (b) through the host, under the relay's base `B`. The files are never copied into the host's build or repository. | A copied file stops matching the server on its next update. Way (b) keeps the Datapipelines address away from the browser. | You: choose a way per deployment; section 9 has the page lines for each. |
| S2 | For way (b) the host answers `GET` and `HEAD` for exactly these: `B/js/datapipelines.js`; `B/css/datapipelines.css`; `B/css/datapipelines-theme-<name>.css`, `<name>` of 1 to 40 lower-case letters; `B/vendor/fonts/<family>/<file>`, each of the two segments of 1 to 100 characters from letters, digits, `.`, `_`, `-`, and neither `.` nor `..`. Any other path is R2's 404, with no upstream request. | An exact list keeps the file routes from becoming a way to reach anything else on Datapipelines. | Tool: `PASS S2` (`S2.allowed-paths`). |
| S3 | The upstream request is the same path without `B`, with the headers `Accept`, `Accept-Encoding: identity` and, when the browser sent it, `If-None-Match`. **It carries no `DP-API-Key`**: the files are public, and a key sent where none is needed is a key exposed for nothing. | — | Tool: `PASS S3` (`S3.file-headers`). |
| S4 | The answer passes the status (200, 304, 404) and the headers `Content-Type`, `Content-Length`, `ETag`, `Cache-Control`; the relay sets `X-Content-Type-Options: nosniff`; nothing else passes. A 304 has no body. A 304 is not a redirect: it passes, while every other 3xx is R9's 502. | `ETag` and `Cache-Control` let the browser keep the files and ask only "has it changed?". | Tool: `PASS S4` (`S4.conditional`, `S4.upstream-404`). |
| S5 | R9 (limits; no redirects: a 3xx other than 304 is 502 `proxy.upstream_invalid`), R10 (the answer's 60 s), R18 (bounded memory: the file is passed on as it arrives) and R24 (the log line) hold. The stream rules do not apply; a hop in front may compress these answers. | The script is a few megabytes; holding it whole in memory for many browsers at once adds up. | Tool: `PASS S5` (`S5.completeness`; `S5.pause-resume` needs the instrumented round). |
| S6 | Sign-in for these files is the host's choice; they hold no data and are the same for everyone. The examples serve them without sign-in, behind a setting that is off by default. | — | Tool, MANUAL line: `MANUAL S6`. |

The checking tool prints `SKIP` for S2 to S5 when `B/js/datapipelines.js` answers the relay's own 404: the page must
then load the files from the Datapipelines address.

### 3.9 The numbers in one place

| Limit | Value | Rule |
|---|---|---|
| Largest POST body | 262,144 bytes | R8 |
| Connect to Datapipelines | 5 s | R9 |
| Wait for the answer's headers | 60 s | R9 |
| Whole answer, three plain routes | 60 s | R10 |
| Silence on the stream | 60 s | R10 |
| Close upstream after the browser leaves | 1,000 ms after the stack is told; at the latest the second write (30 s) on a stack told only by a failed write | R16 |
| Memory one stream may hold | 1 MiB | R18 |

### 3.10 The end user's id

The *end user* is the person signed in to your application, the one looking at the embedded dashboard. They are never
a Datapipelines member. When a dashboard's rows depend on that person, the relay tells Datapipelines who they are with
one header, `DP-End-User-Id`, on all four routes, and Datapipelines passes it to every pipeline of the dashboard that
declares the parameter `end_user_id`. The query then returns only that person's rows, and no rows for a selection that
is not theirs to see.

- **Where the value comes from.** One function beside your sign-in check, `endUserIdFor(caller)` in both examples,
  returns the string for the person your sign-in established, and null when nobody is signed in (then no header is
  sent). It reads only your own sign-in record: never the request's body, its query, or any header other than your
  sign-in. Agree with the dashboard's author on the exact string (an account id, for example) before the first
  dashboard depends on it.
- **Why Datapipelines trusts it.** The parameters and refresh routes admit the header from a bound `dashboard` key
  for its own dashboards or from a Datapipelines member session with `dashboard.view_as`. A member without that
  permission receives 403 `dashboard.end_user.refused` with reason `caller_may_not_send` before the value is read.
  The other key kinds never get that far: an `mcp`, `endpoint` or `server` key is refused by its kind first (403
  `endpoint.key_kind_refused`), and a caller who may not see the dashboard gets the family's 404 before the header is
  read. R7 keeps a browser from sending it through your relay. A relay that forwards the browser's headers has no
  protection at all.
- **What your own tests assert.** The checking tool sends no end user's id and does not check where yours comes from:
  it prints `MANUAL R7.end-user`. Your relay's own tests hold it, against your own test upstream, with two people
  whose expected ids you know:
  1. Each person calls all four routes: every upstream request carries exactly that person's expected id (compared
     with the known value, not with "differs from the other").
  2. The two people's calls interleaved, one person's stream still open while the other calls: every upstream
     request carries its own caller's id, never the other's.
  3. Every request of (1) also carries a browser `DP-End-User-Id` header and `end_user_id` in the body: upstream
     still receives the expected id, and the browser's value is in no upstream header.
  4. Nobody signed in while sign-in is required, the browser sending `DP-End-User-Id`: 401 `proxy.unauthenticated`
     and no upstream request.

  And the id is in no line of your relay's log. The two examples' tests are worked examples:
  `modules/web/src/test/js/dashboard-proxy.test.mjs` (Node) and
  `examples/dashboard-relay-spring/src/test/kotlin/com/example/dashboardrelay/EndUserIdentityTest.kt` (Spring).
- **Its form.** 1 to 256 visible ASCII characters (`!` to `~`), sent once. Anything else is 400
  `dashboard.end_user.refused` with `details.reason` `empty`, `too_long`, `bad_character` or `repeated`; the value is
  never echoed back, in a message or in `details`.
- **When it is missing.** A dashboard that reads the end user, called without the header, answers 400
  `dashboard.end_user.missing` on the parameters and refresh routes, before anything runs. A dashboard that does not
  read it ignores the header; the configuration and abort routes ignore it always.
- **What is recorded.** The id travels to each execution as the pipeline's parameter and is stored there like any
  parameter, with that execution's parameters. That includes the parameter list of the execution's own
  `execution_started` event, kept with its event history and replayed to whoever reads that execution's events
  (`docs/rest-api.md` §6.4.1). A workspace member who may read that execution can read both; nobody else can.
  Datapipelines' own logs, traces, events and authorized records may contain the id — a query's trace can show it as
  the bound value of its parameter. Nothing the platform adds to the dashboard's own stream or sends to a browser
  carries it; a result column the pipeline selects carries what it selects. Send an id, never a name, an email
  address or anything a member should not read in an execution's record.
- **What it does not hide.** A workspace member may still run a released pipeline directly with any value of
  `end_user_id`; the header protects the embedded dashboard from the browser, not the pipeline from the members.

**Adoption.** Before the first dashboard depends on the header: the operator lists every stored pipeline,
parameter-set and dashboard version (current or not, and the SQL templates they pin) that already mentions
`end_user_id`, read-only,
for example `BEGIN READ ONLY; SET LOCAL statement_timeout = '30s'; SELECT p.name, v.version FROM pipeline_versions v
JOIN pipelines p ON p.id = v.pipeline_id WHERE v.body_json::text LIKE '%end_user_id%'; ROLLBACK;`, and the same over
`parameter_set_versions` (`body_json`), `dashboard_versions` (`body_json`) and `template_versions` (whose text column
is `body`). Each hit is read with its own parser; a declaration that is not a
required, single `STRING`, or a dashboard that binds or overrides the name, is refused from this version on at save,
import and restore. Then update the relay to send the header, make its own identity tests pass (the list in "What
your own tests assert" above), run the checking tool for the transport, and only then release a pipeline that
declares `end_user_id`.

**Rollback.** An older Datapipelines does not know the header: it would run an identity-dependent dashboard without
the person, with whatever the pipeline's declaration allows. Take every dashboard that reads the end user out of
service (unbind its folder from the key, or discard its release) before rolling the server back to an older version.

## 4. The stream in detail

**What an event stream is.** The refresh route, `POST B/api/v1/dashboards/{id}/runtime/visualizations`, answers with
`Content-Type: text/event-stream`: one long answer made of
small text frames, each ending with an empty line. Datapipelines writes a frame each time a chart's data is ready, and
the answer ends when the refresh ends.

**The heartbeat.** When nothing else happens, Datapipelines writes a comment line (a line that starts with `:`) every
15 s. It carries no data. It shows every hop that the stream is alive, and it is the byte that resets every silence
timer, yours included.

**Why a held stream looks like an empty dashboard that fills at once.** A hop that collects bytes "to send them in
larger pieces" holds every frame until its buffer is full or the answer ends. The browser sees nothing, then
everything. If the hop holds the heartbeats too, the client sees three heartbeats of silence and stops the stream with
`transport.stalled` (H1, H2).

**Back-pressure.** The browser reads at its own speed. When your write to the browser does not complete (the socket's
buffer is full), stop reading from Datapipelines until the write completes (R18). Then the bytes wait in Datapipelines
and in the network, not in your memory.

**What "the browser left" means on a socket.** A closed tab, a lost network or an abort all close the browser's
connection. Some stacks tell your code at once (an event, a cancelled task). Others notice only when a write fails;
with heartbeats every 15 s that is at most two writes, 30 s (R16).

**Why an error body is never written into a started stream.** After the status line `200` and the headers are sent,
the status cannot change. Bytes you write are read as frames. So when the upstream breaks after the start, cut the
connection; the client shows a lost connection and offers a retry (R17).

**The abort route.** When a person changes a filter, closes the dashboard or leaves the page, the client posts
`B/api/v1/dashboards/{id}/runtime/refreshes/{refresh}/abort`. It travels like the other routes, often while the
person's stream is still open on another connection (R23). When the page is left for good, the browser sends it with
`keepalive`, after the page is gone.

**The timers.** Use a monotonic clock. Each timer is separate.

| Timer | Starts at | Ends with | Rule |
|---|---|---|---|
| Connect | the start of the dial | 502 `proxy.upstream_unreachable` after 5 s with no connection | R9 |
| Headers | the moment the connection is complete | 504 `proxy.upstream_timeout` after 60 s with no answer headers | R9 |
| Whole plain answer | the start of the upstream request | after 60 s, even while bytes still arrive: 504 before your headers, a cut after them | R10 |
| Stream silence | the upstream's headers, then the latest byte, counted only while you are reading | a cut (R17) after 60 s with no byte | R10 |
| Paused writer | the moment you pause reading because the browser is slow | a cut after 60 s with no write progress to the browser; each completed write starts it again | R18 |

While you pause reading (back-pressure), the silence timer stops: the silence is yours, not the upstream's. When you
read again, it starts again from zero. A browser that reads slowly but keeps taking bytes may make a stream last much
longer than 60 s; that is fine. When the browser leaves, cancel the pending read and any wait for a write to complete,
within R16's bounds.

## 5. The reference algorithm

One request, from arrival to end, in the order the steps must run. Translate it into your language. Each step
names its rule. The main block comes first; the five helpers it calls follow it.

```text
on request(method, path, headers, body):                          # R24: from arrival to end()
  entry = a new log entry; entry.start = now                      # R24: every request gets one line
  if path is not B or under B: return refuse(404, "proxy.not_found")        # R1, R2: no R25 headers
  rel = path without B                                           # R1: the upstream path
  if the request has a query string: return refuse(404, "proxy.not_found") # R2
  if method is OPTIONS:                                           # R25: the preflight, before any method check
      if another origin is allowed, Origin equals it and rel has the shape of an R1 route:   # R25
          return preflight()                                      # R25: no sign-in, nothing upstream
      return refuse(404, "proxy.not_found")                       # R2
  if you serve the client's files and method is GET or HEAD and rel is an S2 path:   # S1, S2
      return relay_file(rel)                                      # S2, S3, S4, S5: never the key
  route = match(method, rel)                                      # R1: four routes, UUID ids
  if route is none: return refuse(404, "proxy.not_found")         # R2
  xo = cors()                                                     # R25: on the relay's answers from here on
  person = your_sign_in(headers)                                  # R3: once, at arrival; R22
  if person is none: return refuse(401, "proxy.unauthenticated", xo)       # R3
  if not your_rule_allows(person, route.dashboard_id):            # R4
      return refuse(404, "proxy.not_found", xo)                  # R4: the same 404 as an unknown id
  if sign-in is a cookie and method is POST and your anti-forgery check refuses:       # R5
      your framework's own answer; nothing upstream; return end() # R5, R24
  if route is visualizations:                                     # R19: check and take in one step
      if not take_stream_place(): return refuse(503, "proxy.busy", Retry-After: 1, xo)   # R19
  if method is POST:                                              # R8
      body = read_at_most(262144 + 1)                             # R8
      if size(body) > 262144: return refuse(413, "proxy.body_too_large", xo)   # R8
  up = { DP-API-Key: KEY, Accept-Encoding: identity,              # R6, R7
         DP-Correlation-Id: new_uuid_v4() }                       # R7
  copy Accept; on POST copy Content-Type                          # R7: nothing else
  if your_end_user_id(person) is an id:                           # R7: from your sign-in, never the request
      up.DP-End-User-Id = your_end_user_id(person)                # R7
  if route is not visualizations:                                 # R10: the whole-answer clock
      start it: 60 s from here, the start of the upstream request # R10: the dial included
      when it ends: refuse(504, "proxy.upstream_timeout", xo)     # R10: 504 before your headers, a cut after
  connect to DP with certificate check, within 5 s of the dial    # R9: the connect clock
      on failure: return refuse(502, "proxy.upstream_unreachable", xo)   # R9
  send method, DP + rel, up, body                                 # R1, R8
  wait for the answer's headers, within 60 s of the connection    # R9: the headers clock
      on timeout: return refuse(504, "proxy.upstream_timeout", xo)       # R9
  if status is 3xx: return refuse(502, "proxy.upstream_invalid", xo)       # R9: never follow it
  out = pass(Content-Type, Retry-After, DP-Correlation-Id)        # R12
        + Cache-Control: no-store, no-transform                   # R12
        + X-Accel-Buffering: no + X-Content-Type-Options: nosniff # R12
        + xo                                                      # R25: on the real answers
  if still open: send status and out now; flush                   # R11, R14, R24: serialize with end()
  if route is visualizations: start the silence clock             # R10: 60 s from the upstream's headers
  loop:                                                           # R13: the bytes as they come
      chunk = read upstream                                       # R10: each byte restarts the silence clock
      if chunk is end: return end(respond = finish normally)      # R17
      if upstream broke or the silence clock ended: return end(respond = cut)   # R17: never an error body
      write chunk; flush                                          # R13, R14
      if the write did not complete:                              # R18: stop reading upstream
          stop the silence clock; start the paused-writer clock   # R10, R18: 60 s from the pause
          wait for the write; each completed write restarts it    # R18
          if it ends first: return end(respond = cut)              # R18, R17: 60 s with no write progress
          stop it; restart the silence clock from zero            # R10: reading again
on the browser gone, at any step: end(left)                       # R16: end() closes upstream; the two cases below
```

The helpers:

```text
refuse(status, code, extra headers):                              # R21: an answer the relay makes
  return end(respond = the following action):                     # R24: defer the decision until the claim
      if your answer's headers are already sent: cut               # R17: no body into a started answer
      else send status, Content-Type: application/json, the three of R12,   # R12
           the extra headers: Retry-After on proxy.busy; xo when given  # R19, R25: xo after a route matched
           and {"error": {"code": code, "message": "…", "details": {}}}   # R21

cors():                                                           # R25: a runtime route's answers
  if no other origin is allowed or Origin is not it: return none  # R25
  return Access-Control-Allow-Origin: <the allowed origin>        # R25: never *
       + Access-Control-Allow-Credentials: true, when sign-in is a cookie   # R25
       + Access-Control-Expose-Headers: Retry-After, DP-Correlation-Id      # R25
       + Vary: Origin                                             # R25

preflight():                                                      # R25: 204, no body
  send 204 with cors() + Access-Control-Allow-Methods: GET, POST  # R25
       + Access-Control-Allow-Headers: <the headers your page sends>     # R25
  return end()                                                    # R24
```

```text
relay_file(rel):                                                  # S2: the path is already checked
  up = Accept, If-None-Match when sent, Accept-Encoding: identity # S3: no DP-API-Key, no Cookie
  start the whole-answer clock: 60 s from here, the start of the upstream request   # S5: R10
      when it ends: refuse(504, "proxy.upstream_timeout")         # R10: 504 before your headers, a cut after
  connect to DP with certificate check, within 5 s of the dial    # S5: R9
      on failure: return refuse(502, "proxy.upstream_unreachable")       # S5: R9, no xo
  send method, DP + rel, up; wait for the headers, within 60 s of the connection   # S5: R9
      on timeout: return refuse(504, "proxy.upstream_timeout")           # S5: R9, no xo
  if status is 304: return end(respond = send 304 and the S4 headers, no body)   # S4: a cache answer
  if status is another 3xx: return refuse(502, "proxy.upstream_invalid") # S5: R9
  out = pass(Content-Type, Content-Length, ETag, Cache-Control)    # S4: nothing else
        + X-Content-Type-Options: nosniff                         # S4: no R25 headers on files
  if still open: send status and out                             # S4, R24: serialize with end()
  copy the body as it arrives (none on HEAD)                     # S4, S5: R18's pause
  return end()                                                    # S5: R24; no xo on any answer here
```

```text
end(left = false, respond = none):                                # R24: runs once per request
  in one serialized step for this request:                       # R24
      if marked ended: return; else mark it ended                 # R19, R24: claim before any effect
      if given respond: decide and initiate that response action  # R17, R24
  always stop every clock and close upstream if it is open        # R9, R10, R16, R18
  if this request holds a stream place: give it back              # R19
  log one line: route, dashboard id, status, duration, bytes,     # R24
                correlation id, left                            # R24: never the key or a body
```

**The order matters.** The preflight is answered before any method or route check, because a browser sends it with
`OPTIONS`, which is none of R1's methods. The client's files come next: their paths are not R1's, and sign-in for them
is your choice (S6). Sign-in is checked once, at arrival: a sign-in that ends while the stream runs does not cut it,
and the next request meets R3 (R22).

**Taking a stream place (R19).** `take_stream_place()` compares the count of open streams with your limit and adds
one in the same step, with nothing awaited between: an atomic counter, a lock, or (on a single-threaded event loop)
no `await` between the two. Then two refreshes that arrive together at the last free place get one place and one
503. The place is taken before the body is read, and `end()` gives it back on every ending: a normal end, a cut, an
upstream failure, the browser gone, and a refusal after it was taken (413, for example).

**Redirects and a 304 (R9, S4).** On the four routes every 3xx answer is 502 `proxy.upstream_invalid`. On a file
route a 304 is the answer to the browser's `If-None-Match`: it passes, with no body. Every other 3xx is 502 there too.

**The whole-answer timer (R10).** On a plain route and a file route the 60 s run from the start of the upstream
request: after the browser's body was read, before the dial, so the dial is inside them (section 4). When they end
before you sent your headers, answer 504 `proxy.upstream_timeout`; after, cut. The time the browser takes to send its
body is on none of the relay's clocks: your server's own limits for a slow request apply to it.

**The paused writer (R18).** While a write to the browser has not completed, you do not read the upstream, the
silence clock stands still, and the paused-writer clock counts. Each completed write starts it again. When it reaches
60 s with no write progress, cut. When reading resumes, the silence clock starts again from zero.

**The browser gone (R16).** A stack that is told the browser left (an event, a cancelled task) closes the upstream
request within 1 s of being told. A stack that learns it only when a write fails closes it at that write: at the
latest the second write after the browser left, which is two heartbeats, 30 s. Either way `end()` runs once, with
`left` set.

**One ending (R19, R24).** Every ending goes through `end()`, including browser departure via `end(left)`. Serialize
header commitment with the check, mark, decision and start of a terminal response. Use a per-request lock or one
uninterrupted turn of a single-threaded event loop. Keep this step synchronous and leave any wait for I/O
outside it. The first caller marks the request ended and can act on the response. When the browser departure wins,
it supplies no response action. When `refuse` wins, it checks the headers inside that step and sends the envelope
or cuts. Every later caller returns without touching the response. Only the winner stops the clocks, closes
upstream, gives back any held stream place and writes the one log line, even if its response action fails.

**What `refuse` writes.** `message` is a short text of your own for a developer, never the key or a body. The answer
carries `Content-Type: application/json` and the three headers the relay sets (R12, R21). Which answers also carry
R25's headers:

| The answer | R25's headers |
|---|---|
| The preflight (204, no body) | Its own set: `cors()` plus the methods and the request-header names. |
| A refusal before a route matched (not under `B`, a query string, an `OPTIONS` that is not an allowed preflight, no route) | None. |
| A runtime route's answer, forwarded from Datapipelines | `cors()`. |
| A runtime route's answer the relay makes after the route matched (401, R4's 404, 503, 413, 500, 502, 504) | `cors()`. |
| R5's refusal | Your framework's own answer. The contract asks only that nothing is sent upstream and that `end()` runs. |
| A client file, forwarded (200, 304 with no body, 404) | None: S4's four headers and `nosniff` only. |
| A client file request's failure (cannot connect, headers too late, a 3xx other than 304, the 60 s) | None. The envelope before your headers are sent; a cut after them. |

## 6. Build it in ten steps

Each step ends with a check that fails when the step is wrong. Keep the checks as automated tests.

**Who proves what.** The refusals and the access decisions are proven by your own automated tests, on your own
fixture, in your own build: R2's 404s, R3's 401, R4's refusal, R5, R8's 413 and S2's refusals (the rows the checking
tool's README marks "fixture-owned"). The checking tool, pointed at a relay you configured, reports the transport
outcomes it observes and prints the rest as `MANUAL`. A `MANUAL` line is never a pass, and a result is about the one
relay and build it ran against.

1. **The four routes and the 404.** Match the four paths under `B`, with UUID ids, and refuse everything else with
   `proxy.not_found`. *Check:* your own test sends each of R2's cases and asserts 404 and no upstream call. The tool
   prints `MANUAL R2` for this.
2. **Sign-in and the allow decision.** Use your sign-in; apply your rule per dashboard id. *Check:* your own tests:
   no sign-in → 401; a person not allowed → 404; both with no upstream call (R3, R4). With cookies: a POST without
   the anti-forgery token is refused (R5). The tool prints `MANUAL` lines for R3, R4 and R5.
3. **The upstream request with its exact headers.** Build the header set from section 3.6 only. *Check:* a test
   upstream records the headers and asserts the exact set; a browser `Cookie` and a `DP-` header do not arrive (R7).
4. **The three plain routes end to end.** Config, parameters and abort, with the body passed byte for byte and the
   answer's three headers. *Check:* the test upstream answers 200, 400, 404, 429 with `Retry-After`, and 500; the
   browser side sees the same status, the three passed headers, the three set headers and the same body bytes (R8,
   R11, R12, R13, R20).
5. **The stream, unbuffered.** Send the headers when they arrive and flush every chunk. *Check:* the test upstream
   writes one frame every 250 ms; each arrives within 150 ms of being written (R14). Run it through your real
   middleware stack, not around it (R15).
6. **Leaving, cut and silence.** *Check:* close the browser side mid-stream. On a stack that is told the browser
   left, the upstream connection closes within 1 s of being told; on a stack that learns it only from a failed
   write, it closes at the latest at the second write after the browser left, with heartbeats every 15 s (R16). The
   test asserts the case of your own stack. Break the upstream mid-stream → the browser's connection ends without a
   normal end and with no extra bytes (R17); upstream silent for 60 s → cut (R10).
7. **Back-pressure.** *Check:* the browser side stops reading while the upstream writes many megabytes; the relay's
   memory for that stream stays under 1 MiB, and the upstream is not read while the writer is paused (R18).
8. **Limits and the relay's own errors.** *Check:* your own tests: a 262,145-byte body → 413 before any upstream call
   (the tool prints `MANUAL R8.over-limit`); more open streams than your limit → 503 with `Retry-After`, and two
   refreshes at the last free place get one place and one 503 (R19). The tool also checks these: a closed upstream
   port → 502; no headers for 60 s → 504; a 302 → 502 and the redirect target is never asked (R9, R21).
9. **Logging.** *Check:* after a run, search the log for the key and for a marker text you put in a body: neither is
   there; each request has one line with the seven fields (R6, R24).
10. **The checking tool, the hop check, the hop settings.** In this order:
    1. Run the tool against your relay and its stand-in on your own machine (section 13) until no line says `FAIL`
       and every reason for an incomplete run is one your own tests or the full-profile setups of section 13
       cover. Paste its result in your review.
    2. Run the hop check on a test deployment you own (section 8). Read its lines as observations of that one path.
    3. A person reads every hop's settings for H3 and H4 (section 8's table) and writes them down.

## 7. What in your stack will break it

These are defaults of common frameworks and HTTP clients that buffer, compress, wrap or limit an answer (R15) or hold
a worker (R19). Every row was read in the product's own documentation on 2026-11-30, or measured where it says so;
the nine HTTP-client rows were last read on 2026-12-01, in the documentation and, where a row names a version, in the
library's source. The link is in the row. What was not confirmed is not listed. Check the version you use: defaults
change. No HTTP-client row gives a library timeout as one of §4's clocks: the clocks are timers your relay runs
itself, as the next paragraph says.

**Run the five clocks yourself.** Your relay runs §4's five clocks as its own timers, on all four routes, with a
monotonic clock. For each one: when your timer starts, what stops it, what happens when it ends, and what the HTTP
client must give you for it.

- **Connect (R9), 5 s.** It starts when a new connection's dial starts and stops when the connection is usable. For
  plain HTTP this is the connected socket. For HTTPS it is completion of the certificate-checked TLS handshake.
  On expiry, answer 502 `proxy.upstream_unreachable`. A reused connection has no dial and no connect timer.
  The client must report both moments. Without both reports, R9's limit rests on the client's own connect and
  handshake limits, and this document shows for no client that they end together at 5 s.
  Set them, and prove it with two tests of your own on your own fixture: a dial that stays
  pending, and a handshake that never completes, each answered 502 `proxy.upstream_unreachable` at 5 s. If the tests
  cannot be made to pass, use a client or a transport that reports the two moments. For a pending dial against a
  configured relay, section 13 names the checking tool's exchange.
- **Headers (R9), 60 s.** It starts when the client has a usable connection, new or reused, and stops when the
  answer's headers arrive. When it ends: 504 `proxy.upstream_timeout`. Where the client does not report the usable
  connection, start it when the call starts: it then ends no later than R9's limit, and earlier by the time the
  connection took. It is one timer for the whole call: a retry or a new connection the client makes inside the call
  does not start it again.
- **A plain or file answer's whole time (R10), 60 s.** It starts at the start of the upstream request, before the
  dial, and stops at the answer's last byte. When it ends: 504 `proxy.upstream_timeout` before your headers are
  sent, a cut after them.
- **Stream silence (R10), 60 s.** It starts at the upstream's headers and starts again at each piece you read. It
  stands still while you do not read, and starts from zero when you read again. When it ends: a cut. The client must
  hand you the body in pieces as they arrive and let you stop asking for the next one.
- **The paused writer (R18), 60 s.** It is about your write to the browser; no client is involved (section 4).
- **Ending a call.** Every timer ends the call by cancelling it from outside the read that waits. A client whose call
  cannot be ended from outside cannot carry these timers.

A timer of your own is always a right answer. A library timer left on can end an answer the contract lets continue:
a per-read or idle timer runs while you pause reading and cuts a browser that is slow but still taking bytes (R18),
and a timer for the whole call ends a long stream. So each row below turns those off on all four routes. Where a row
sets a library's connect limit to 5 s, that limit is a backstop under your connect timer; no row claims that it
covers the TLS handshake.

### 7.1 JavaScript and TypeScript

| Product | What it does by default | What to do instead | Source |
|---|---|---|---|
| Express with the `compression` middleware | Buffers to compress: "this module does not work out of the box with server-sent events". | Keep the relay's four routes out of it: mount it only on your other routes, or give it a `filter` that returns `false` for paths under `B` ("A function to decide if the response should be considered for compression"). | [README](https://github.com/expressjs/compression#server-sent-events) |
| Fastify with `@fastify/compress` | "The global compression hook is enabled by default." | Set `compress: false` on the relay's routes, or register it with `{ global: false }`. | [README](https://github.com/fastify/fastify-compress) |
| Fastify | `bodyLimit` defaults to 1 MiB. | Your own 262,144-byte limit still applies (R8). | [Server reference](https://fastify.dev/docs/latest/Reference/Server/) |
| Next.js | "By default, Next.js uses gzip to compress rendered content and static files when using next start or a custom server." | Turn `compress` off for the server that runs the relay, or run the relay outside it. | [compress](https://nextjs.org/docs/app/api-reference/config/next-config-js/compress) |
| `fetch` in Node.js | Follows redirects. Measured on Node.js 24.21.0 (undici 7.29.1), 2026-11-30: a 302 was followed to its target; with `redirect: "manual"` the answer kept status 302 and its `Location`. Node's `fetch` "is based upon undici"; undici's `headersTimeout` ("the parser waits to receive the complete HTTP headers") and `bodyTimeout` ("Monitors the time between body chunks") each default to 300 s. | Pass `redirect: "manual"` and turn a 3xx into 502 `proxy.upstream_invalid` (R9). Neither undici timeout is one of §4's clocks: the documentation does not say where `headersTimeout` starts, and `bodyTimeout` is per read. Turn `bodyTimeout` off on all four routes ("Use `0` to disable it entirely"): use undici's own `fetch` with an `Agent` whose `bodyTimeout` is `0`, set with `setGlobalDispatcher` as undici's README shows. Run the five clocks yourself, as the paragraph above says; they end the call through its `signal`. The sources read for this row show no report of either moment of a connection, so connect rests on the client's own limits and your two tests. | [Node.js globals](https://nodejs.org/docs/latest-v24.x/api/globals.html), [undici Dispatcher](https://github.com/nodejs/undici/blob/main/docs/docs/api/Dispatcher.md), [undici README](https://github.com/nodejs/undici#readme); measured |
| axios (Node) | `decompress: true`; `maxRedirects: 21`; `timeout` "default is `0` (no timeout)": "If the request takes longer than `timeout`, Axios aborts it." | `responseType: "stream"`, `maxRedirects: 0` ("Axios follows no redirects"), `decompress: false`. Keep `timeout` at `0`: the README does not say where it starts or ends, so it is none of §4's clocks. Run the five clocks yourself, as the paragraph above says; they end the call through `signal`. The sources read for this row show no report of either moment of a connection, so connect rests on the client's own limits and your two tests. | [README](https://github.com/axios/axios#request-config) |

### 7.2 Java and Kotlin

| Product | What it does by default | What to do instead | Source |
|---|---|---|---|
| Spring Boot response compression | Off by default (`server.compression.enabled` is `false`); when on, it compresses the listed types, and the default `server.compression.mime-types` include `application/json`. Measured on Spring Boot 4.1.3 (Spring Framework 7.0.11, Reactor Netty 1.3.9), 2026-12-02: with it on and the default types, a host's JSON answer came back gzip-compressed. | Leave it off. Keeping `text/event-stream` out of the types protects only the stream: R12 forbids `Content-Encoding` on all four routes, so the config and parameters answers would be compressed too. Where the host needs it on, turn it off for each of the relay's answers: on Reactor Netty, `compression(false)` on the `HttpServerResponse` under Spring's response, as the Kotlin/Spring example does (section 13). | [Application properties](https://docs.spring.io/spring-boot/appendix/application-properties/index.html); measured |
| Spring MVC async answers (`ResponseBodyEmitter`, `SseEmitter`, `StreamingResponseBody`) | "The default timeout value for async requests depends on the underlying Servlet container"; Tomcat's is "30000 (30 seconds)". | Set the timeout for the stream route above the dashboard's refresh limit (section 10), or to none, and rely on R10's silence timer. | [Spring MVC async](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html), [Tomcat connector](https://tomcat.apache.org/tomcat-10.1-doc/config/http.html) |
| Spring `WebClient` on Reactor Netty | Codecs buffer "By default those are set to 256KB". `CONNECT_TIMEOUT_MILLIS` "Default: 30s"; "By default, responseTimeout is not specified". | Read the stream as a flux of buffers and write each one; never collect the body. Run the five clocks yourself, as the paragraph above says. `ChannelOption.CONNECT_TIMEOUT_MILLIS` at 5,000 is a backstop. It is apart from the TLS handshake's own limit, `handshakeTimeout` ("Use this option to configure the SSL handshake timeout", "Default: 10s"; read 2026-12-01). Reactor Netty reports both moments of a new connection: `HttpClient.doOnChannelInit` runs for each new connection before its dial, and a handler it adds sees the connection open (`channelActive`) and, for `https`, the `SslHandler`'s handshake future; `doOnRequest` runs when the request goes out on a usable connection, new or reused. The call's Reactor `Context` reaches both, so each call's own timers get the moments. Measured on Spring Boot 4.1.3 (Spring Framework 7.0.11, Reactor Netty 1.3.9), 2026-12-02: the checking tool's connect-limit probe measured 5,006 ms against the example's 5,000 ms connect timer. Three more measured defaults: the client adds `User-Agent: ReactorNetty/1.3.9`, and `Accept: */*` when none is set, so remove both per request (R7); `HttpClient.secure` verifies the host name (a certificate for another name was refused); and a body read one piece at a time with `request(1)` can lose its first request, because on a pooled connection the subscription arrives later, on that connection's own event loop, and a `BaseSubscriber` ignores a request made before `onSubscribe`, so keep the first request until the subscription arrives. | [WebClient configuration](https://docs.spring.io/spring-framework/reference/web/webflux-webclient/client-builder.html), [Reactor Netty HTTP client](https://projectreactor.io/docs/netty/release/reference/http-client.html); measured |
| Spring WebFlux on Reactor Netty (the server) | Measured on Spring Boot 4.1.3 (Spring Framework 7.0.11, Reactor Netty 1.3.9), 2026-12-02: once the headers are sent, Reactor Netty's single-object send (`HttpServerOperations.sendObject`) drops the content it is given (an early build of the example lost its answers' bodies this way; the source logs it at DEBUG as "Dropped HTTP content, since response has been sent already"). A `HEAD` request's response is a decorator, so a cast to Spring's Reactor Netty response fails. Spring Boot's default event loops are Reactor Netty's global ones, disposed when an application context stops. Measured on Spring Boot 4.1.3 (Spring Framework 7.0.11, Reactor Netty 1.3.9) with Kotlin coroutines (`kotlinx-coroutines-reactor` 1.10.2, the version Boot manages), 2026-12-03: a `CoWebFilter` runs each request as one coroutine, and with the connection's event loop as its dispatcher the example passed the checking tool's R14, R16 ("at once") and R18 rows. | Write each piece to the connection's channel with `writeAndFlush` and use its future (R18): read the next piece while `channel.isWritable()` (Netty's default high-water mark is 64 KiB), and stop reading until every pending write completes when it is not; while paused, each completed write restarts the paused-writer deadline (section 4). Reach the Reactor Netty response through `ServerHttpResponseDecorator.getNativeResponse`. The global event loops matter only where one process runs several application contexts, such as tests: give each its own `ReactorResourceFactory` with `useGlobalResources` set to `false`. | measured; the Kotlin/Spring example (section 13) |
| Ktor server Compression | "By default, Ktor doesn't compress specific content types, such as audio, video, image, and text/event-stream." | Keep that exclusion if you install Compression. | [Compression](https://ktor.io/docs/server-compression.html) |
| Ktor client `HttpTimeout` | `requestTimeoutMillis` is "a timeout for a whole HTTP call, from sending a request to receiving a response"; `connectTimeoutMillis` "for establishing a connection"; `socketTimeoutMillis` "the maximum time in between two data packets". | Run the five clocks yourself, as the paragraph above says. `connectTimeoutMillis` 5,000 is a backstop. The documentation does not say whether "receiving a response" means the headers or the body's last byte, so `requestTimeoutMillis` is none of §4's clocks. On all four routes: no request timeout, and `socketTimeoutMillis` (per read) set to `HttpTimeoutConfig.INFINITE_TIMEOUT_MS` (Ktor 3.6.2's own message: "for infinite timeout use HttpTimeoutConfig.INFINITE_TIMEOUT_MS"). The sources read for this row show no report of either moment of a connection, so connect rests on the client's own limits and your two tests. | [Timeout](https://ktor.io/docs/client-timeout.html), [HttpTimeout.kt at 3.6.2](https://github.com/ktorio/ktor/blob/3.6.2/ktor-client/ktor-client-core/common/src/io/ktor/client/plugins/HttpTimeout.kt) |
| `java.net.http.HttpClient` | Redirects: "a default redirection policy of NEVER". `connectTimeout`: "if the connection cannot be established within the given duration" the call fails. `HttpRequest.Builder.timeout`: "If the response is not received within the specified timeout"; unset, it waits forever. | Keep NEVER. Run the five clocks yourself, as the paragraph above says. `connectTimeout` 5 s is a backstop. Never set the request `timeout` on the stream route: from JDK 26 the documentation says "The JDK built-in implementation applies timeout over the duration measured from the instant the request execution starts to the instant the response body is consumed", so it would end the stream. It is not R9's headers clock either: in OpenJDK 21 (`MultiExchange.responseAsyncImpl`) its timer belongs to one attempt, is cancelled when that attempt ends, and is registered again when the client retries the request inside the call. The `HttpClient` and `HttpRequest.Builder` documentation offers no callback for the completed connection: start your headers timer when the call starts, and connect rests on the client's own limits and your two tests. Read the body as a stream and write as you read. | [HttpClient.Builder](https://docs.oracle.com/en/java/javase/21/docs/api/java.net.http/java/net/http/HttpClient.Builder.html), [HttpRequest.Builder (21)](https://docs.oracle.com/en/java/javase/21/docs/api/java.net.http/java/net/http/HttpRequest.Builder.html), [HttpRequest.Builder (26)](https://docs.oracle.com/en/java/javase/26/docs/api/java.net.http/java/net/http/HttpRequest.Builder.html), [MultiExchange (21)](https://github.com/openjdk/jdk21u/blob/master/src/java.net.http/share/classes/jdk/internal/net/http/MultiExchange.java); read 2026-12-01 |

### 7.3 Python

| Product | What it does by default | What to do instead | Source |
|---|---|---|---|
| Starlette and FastAPI `GZipMiddleware` (Starlette 1.10.0) | It skips "by default `text/event-stream`, to avoid compressing server-sent events". | Keep that default. Stream with `StreamingResponse`. | [Starlette middleware](https://github.com/encode/starlette/blob/1.10.0/docs/middleware.md) |
| Django under WSGI | "Streaming responses will tie a worker process for the entire duration of the response." | Run the relay under ASGI with an async iterator; under ASGI, "If the client disconnects during a streaming response, Django will cancel the coroutine". | [Request and response objects](https://docs.djangoproject.com/en/5.2/ref/request-response/) |
| Django `GZipMiddleware` | Compresses unless, among others, "The response has already set the Content-Encoding header". | Leave it out of the relay's routes. | [Middleware](https://docs.djangoproject.com/en/5.2/ref/middleware/) |
| gunicorn | `timeout` "Default: 30 Workers silent for more than this many seconds are killed and restarted"; "Only set this noticeably higher if you're sure of the repercussions for sync workers." | Do not serve the stream route from sync workers; use an async worker or an ASGI server (R19). | [Settings](https://gunicorn.org/reference/settings/) |
| httpx | "raise a `TimeoutException` after 5 seconds of network inactivity"; "does **not follow redirects by default**"; gzip and deflate "will automatically be decoded". The connect timeout waits "until a socket connection to the requested host is established"; the read timeout is "the maximum duration to wait for a chunk of data to be received". | Run the five clocks yourself, as the paragraph above says, around the call. On all four routes: `httpx.Timeout(None, connect=5.0)` ("5s timeout on connect, no other timeouts", httpx 0.29.0's own docstring), so no read timer runs while you pause; `connect=5.0` is a backstop. Use `client.stream(...)` and `iter_raw()`, and send `Accept-Encoding: identity` yourself (R7). | [Timeouts](https://www.python-httpx.org/advanced/timeouts/), [_config.py at 0.29.0](https://github.com/encode/httpx/blob/0.29.0/httpx/_config.py), [Compatibility](https://www.python-httpx.org/compatibility/), [Quickstart](https://www.python-httpx.org/quickstart/) |
| requests | "By default, requests do not time out"; "By default Requests will perform location redirection for all verbs except HEAD". The read timeout is "the number of seconds that the client will wait between bytes sent from the server". | `allow_redirects=False`, `stream=True`; read raw chunks. On all four routes: `timeout=(5, None)` (requests 2.34.2 passes the tuple on as connect and read; `None` waits forever), so no read timer runs while you pause. The first value is connect ("to establish a connection to a remote machine"), a backstop; the second is per read. Run the five clocks yourself, as the paragraph above says. The call blocks, so your timers run on another thread and must be able to end it; the sources read for this row do not show how. The sources read for this row show no report of either moment of a connection, so connect rests on the client's own limits and your two tests. Blocking: one thread per stream (R19). | [Advanced usage](https://requests.readthedocs.io/en/latest/user/advanced/), [adapters.py at v2.34.2](https://github.com/psf/requests/blob/v2.34.2/src/requests/adapters.py), [Quickstart](https://requests.readthedocs.io/en/latest/user/quickstart/) |
| aiohttp client | "300 seconds (5min) total timeout, 30 seconds socket connect timeout by default"; `auto_decompress=True`; `allow_redirects=True`. `total` is "for the whole request"; `sock_connect` for "connecting to a peer for a new connection"; `sock_read` for "reading a portion of data from a peer". | `auto_decompress=False`, `allow_redirects=False`. On all four routes: `ClientTimeout(total=None, sock_connect=5)`: "None or 0 disables a particular timeout check". The default `total` of 300 s, for the whole request, would end a long stream; `sock_read`, per read, stays off; `sock_connect=5` is a backstop. Run the five clocks yourself, as the paragraph above says. The sources read for this row show no report of either moment of a connection, so connect rests on the client's own limits and your two tests. | [Client reference](https://docs.aiohttp.org/en/stable/client_reference.html), [Client quickstart: Timeouts](https://docs.aiohttp.org/en/stable/client_quickstart.html#timeouts) |

### 7.4 Go

| Product | What it does by default | What to do instead | Source |
|---|---|---|---|
| `net/http` server | `WriteTimeout` "is the maximum duration before timing out writes of the response"; zero means none. A `ResponseWriter` flushes through `http.Flusher`: "ResponseWriter wrappers may not" support it. | Keep `WriteTimeout` at zero, or above the refresh limit, on the server that runs the stream route: it is one deadline for the whole answer. Check `http.Flusher` at run time; a middleware whose wrapper drops it holds the stream (R14). | [net/http](https://pkg.go.dev/net/http) |
| chi middleware | `Compress(level, types...)` compresses the types it is given; with none, its default list includes `application/json` (not `text/event-stream`). `Timeout` "cancels ctx after a given timeout and return a 504". | Mount neither on the relay's routes. | [middleware](https://pkg.go.dev/github.com/go-chi/chi/v5/middleware), [compress.go](https://github.com/go-chi/chi/blob/master/middleware/compress.go) |
| `net/http/httputil.ReverseProxy` | "The FlushInterval is ignored when ReverseProxy recognizes a response as a streaming response, or if its ContentLength is -1". | Fine for the stream; you still enforce R7's header set and R10's timers yourself. | [httputil](https://pkg.go.dev/net/http/httputil) |
| `net/http` client | `Client.Timeout` "includes connection time, any redirects, and reading the response body"; the redirect policy is "to stop after 10 consecutive requests"; the Transport asks for gzip "when the Request contains no existing Accept-Encoding value"; the default dialer waits 30 s. `Transport.ResponseHeaderTimeout` waits "for a server's response headers after fully writing the request (including its body, if any)". | No `Client.Timeout` on any route: it includes reading the body, so it would end a long stream. A `CheckRedirect` that returns `http.ErrUseLastResponse`, then turn the 3xx into 502 (R9); `Accept-Encoding: identity` (R7). Run the five clocks yourself, as the paragraph above says; they cancel the request's context. Connect: a `net.Dialer`'s `Timeout` bounds the dial only and `Transport.TLSHandshakeTimeout` the handshake only ("Zero means no timeout", which is what a `Transport` you build has); set both to 5 s as backstops. | [net/http](https://pkg.go.dev/net/http), [client.go and transport.go at go1.27.4](https://github.com/golang/go/tree/go1.27.4/src/net/http) |

## 8. The hops in front

| Rule | What must hold | Why | How to check |
|---|---|---|---|
| H1 | No hop holds the answer of the stream route to pass it on in larger pieces. | A held stream shows nothing until the refresh is over. Measured: nginx 1.30.7 with compression on for the event stream delivered no frame in 4 s (2026-11-23). | You: the arrival-time command below, through every hop. |
| H2 | No hop compresses the stream. R12's `no-transform` asks for that; a hop that ignores it must be set by hand. | Compression holds bytes to fill its window. | You: the command below shows no `content-encoding`. |
| H3 | Every hop's limit on silence is 60 s or more, in both directions. | The heartbeat comes every 15 s; a limit below it cuts every quiet refresh. | Tool: `PASS H3.heartbeat-arrival`, with `--through-hops`: a heartbeat-only stream stays open through the hops for 90 s. The rule's own line stays `MANUAL`: each hop's settings are a person's to read (the table below). |
| H4 | Every hop's limit on the whole request is above the dashboard's refresh limit (600 s by default, 900 s at most), or the dashboard's `timeouts.refresh_seconds` is set below the hop's limit. | A platform that ends every request at 30, 60 or 300 s cuts long refreshes at that mark. | You: compare the table below with the refresh limit. |
| H5 | The browser reaches the relay over HTTP/2 or HTTP/3. | Over HTTP/1.1 a browser opens six connections to one origin, and each running refresh holds one ([MDN EventSource](https://developer.mozilla.org/en-US/docs/Web/API/EventSource), read 2026-11-30: "set to a very low number (6)"). | You: the browser's network panel shows `h2` or `h3`. |
| H6 | A platform that cannot pass an answer on as it is produced, or cannot meet H3 or H4, cannot host the relay. | A platform that buffers whole answers (some function platforms) or ends requests early (some gateways) breaks every refresh. | You: the table below; for a platform not listed, the command below. |
| H7 | H1 to H4 hold on the way from the relay to Datapipelines too. | The same failures, one hop further in. | You: run the command below from the relay's host to `DP`. |

Read each row before you deploy. "Not confirmed" means we did not find it in the product's documentation; check it
yourself with the command after the table. "—" means the product has no such setting or the question does not apply.
Every source was read on 2026-11-30, except the two rows marked measured.

| Product | Holds a streamed answer by default? | How to stop it | Compresses event streams? | Silence limit (setting) | Whole-request limit (setting) | Source |
|---|---|---|---|---|---|---|
| nginx | Yes: `proxy_buffering on` | `X-Accel-Buffering: no` from the relay (R12), or `proxy_buffering off` | Only if you add `text/event-stream` to `gzip_types`; measured (1.30.7, 2026-11-23): it still compresses under `no-transform` | 60 s between reads (`proxy_read_timeout`) | none for the whole answer | [proxy](https://nginx.org/en/docs/http/ngx_http_proxy_module.html), [gzip](https://nginx.org/en/docs/http/ngx_http_gzip_module.html); measured |
| Caddy | No: flushed at once for `text/event-stream` | — | No when `no-transform` is set (measured 2.10.2, 2026-11-23) | none by default (`read_timeout`) | none by default | [reverse_proxy](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy), [encode](https://caddyserver.com/docs/caddyfile/directives/encode); measured |
| Apache httpd 2.4, HTTP proxy (`mod_proxy_http`) | not confirmed: `flushpackets` "is in effect only for mod_proxy_ajp and mod_proxy_fcgi" | — | Only for types you configure in `mod_deflate` | `ProxyTimeout`, "Network timeout for proxied requests" (default: the value of `TimeOut`, 60 s) | not confirmed | [mod_proxy](https://httpd.apache.org/docs/2.4/mod/mod_proxy.html), [mod_proxy_http](https://httpd.apache.org/docs/2.4/mod/mod_proxy_http.html), [core](https://httpd.apache.org/docs/2.4/mod/core.html), [mod_deflate](https://httpd.apache.org/docs/2.4/mod/mod_deflate.html) |
| HAProxy 3.2 | not confirmed | — | Only when `compression` is configured | `timeout server` and `timeout client` (inactivity; unset is infinite, with a warning) | — | [configuration](https://docs.haproxy.org/3.2/configuration.html) |
| Envoy | not confirmed | — | Only with the compressor filter; it skips `no-transform` | 5 min (`stream_idle_timeout`) | 15 s per route (`timeout`; 0 turns it off) | [route](https://www.envoyproxy.io/docs/envoy/latest/api-v3/config/route/v3/route_components.proto), [timeouts FAQ](https://www.envoyproxy.io/docs/envoy/latest/faq/configuration/timeouts), [compressor](https://www.envoyproxy.io/docs/envoy/latest/configuration/http/http_filters/compressor_filter) |
| Traefik | No: streaming answers are flushed at once | — | Only with the compress middleware; use `excludedContentTypes` | none by default (`forwardingTimeouts.readTimeout` 0s) | none by default (entry point `writeTimeout` 0s) | [service](https://doc.traefik.io/traefik/reference/routing-configuration/http/load-balancing/service/), [serversTransport](https://doc.traefik.io/traefik/reference/routing-configuration/http/load-balancing/serverstransport/), [entry points](https://doc.traefik.io/traefik/reference/install-configuration/entrypoints/), [compress](https://doc.traefik.io/traefik/reference/routing-configuration/http/middlewares/compress/) |
| Kubernetes ingress-nginx | No: `proxy-buffering` is `off` | — | No: `use-gzip` is `false` | 60 s (`proxy-read-timeout`) | none for the whole answer | [ConfigMap](https://github.com/kubernetes/ingress-nginx/blob/main/docs/user-guide/nginx-configuration/configmap.md) |
| AWS Application Load Balancer | not confirmed | — | not confirmed | 60 s (idle timeout attribute) | — | [attributes](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/edit-load-balancer-attributes.html) |
| AWS API Gateway, HTTP API | not confirmed | — | not confirmed | — | 30 s maximum integration timeout, a hard limit ("Can be increased: No") | [HTTP API quotas](https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-quotas.html) |
| AWS API Gateway, REST API | Yes: the transfer mode is `BUFFERED` by default | Transfer mode `STREAM` (REST APIs only, proxy integrations) | not confirmed | In `STREAM`: 5 min idle (Regional or private endpoint), 30 s (edge-optimized); no setting documented | In `STREAM`: 15 minutes at most | [transfer mode](https://docs.aws.amazon.com/apigateway/latest/developerguide/response-transfer-mode.html) |
| AWS CloudFront | not confirmed | — | No: `text/event-stream` is not in its list of compressed types | 30 s (origin response timeout) | not confirmed | [origin settings](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/DownloadDistValuesOrigin.html), [compression](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/ServingCompressedFiles.html) |
| Google Cloud Application Load Balancer | not confirmed | — | not confirmed | — | 30 s for the whole response (backend service timeout) | [timeouts](https://cloud.google.com/load-balancing/docs/https/request-distribution) |
| Google Cloud Run | not confirmed | — | not confirmed | — | 5 min by default, 60 min at most (request timeout) | [request timeout](https://cloud.google.com/run/docs/configuring/request-timeout) |
| Azure Application Gateway | Yes: response buffering is on by default | Turn response buffering off | not confirmed | — | 20 s (request timeout) | [settings](https://learn.microsoft.com/en-us/azure/application-gateway/configuration-http-settings), [buffers](https://learn.microsoft.com/en-us/azure/application-gateway/proxy-buffers) |
| Azure Front Door | not confirmed | — | not confirmed | not confirmed | not confirmed | — |
| Cloudflare | not confirmed | — | No: `text/event-stream` is not in its list of compressed types; `no-transform` keeps it from changing compression | 125 s (Proxy Read Timeout) | — | [connection limits](https://developers.cloudflare.com/fundamentals/reference/connection-limits/), [compression](https://developers.cloudflare.com/speed/optimization/content/compression/) |
| Fastly | not confirmed | — | not confirmed | 15 s between bytes (`between_bytes_timeout`); 15 s to the first byte | — | [between bytes](https://www.fastly.com/documentation/reference/vcl/variables/backend-connection/bereq-between-bytes-timeout/), [first byte](https://www.fastly.com/documentation/reference/vcl/variables/backend-connection/bereq-first-byte-timeout/) |
| AWS Lambda | streams only on Node.js managed runtimes, through function URLs | — | — | — | 1,800 s (function timeout) | [quotas](https://docs.aws.amazon.com/lambda/latest/dg/gettingstarted-limits.html), [response streaming](https://docs.aws.amazon.com/lambda/latest/dg/configuration-response-streaming.html) |
| Azure Functions | not confirmed | — | — | — | 230 s for an HTTP-triggered function | [scale and hosting](https://learn.microsoft.com/en-us/azure/azure-functions/functions-scale) |
| Vercel Functions | not confirmed | — | — | — | 300 s by default | [duration](https://vercel.com/docs/functions/configuring-functions/duration) |

What this means in practice. The table holds two kinds of limit. A **setting** you can change: the defaults of
Google Cloud's load balancer (30 s), Azure Application Gateway (20 s), Envoy (15 s) and Fastly (15 s between bytes) cut
a refresh until you raise them (H3, H4). A **hard limit** you cannot change, so the product either fits or cannot
host the relay (H6). API Gateway's HTTP API ends every integration at 30 s: it cannot host the relay. API Gateway's
REST API can stream only in `STREAM` mode, for at most 15 minutes: use a Regional or private endpoint (an
edge-optimized endpoint's 30 s idle limit is below H3's 60 s) and keep the dashboard's refresh limit below
15 minutes (H4). An AWS Lambda stream is not stopped when the browser leaves ("streamed responses are not interrupted
or stopped when the invoking client connection is broken"), so it cannot meet R16.

**Checking the hops yourself.** For a product not listed, and to see your own chain, run the hop check. It runs on
a **test deployment you own**: your relay behind its real hops, wired to the checking tool's stand-in for
Datapipelines, with the fake key and a test sign-in. Never point it at a relay that holds a real key or shows real
data.

1. Start a test deployment of your relay with the same hops in front as production. Give it the fake key
   `relay-check-fake-key` that `node check.mjs --print-setup` prints, and set its Datapipelines address to the
   stand-in's address that the same command prints. Allow the stand-in's dashboard ids, and create a test sign-in.
2. Run the tool where the relay can reach the stand-in. The tool starts the stand-in itself, on `127.0.0.1` unless
   you pass `--stand-in-host`. It listens on the loopback by default because it accepts any key and answers any
   dashboard id. So run the tool on the machine the test relay runs on. If the relay runs elsewhere, pass
   `--stand-in-host` with an address on a private network that only the test relay reaches.
3. Run the hop check against the test deployment's public address. `--relay` takes the address without a path; the
   mount path `B` goes in `--base-path`:

```text
node examples/dashboard-relay-check/check.mjs --through-hops \
  --relay 'https://test-app.example' --base-path '/dp' \
  --sign-in-header 'X-Your-Test-Sign-In: test-person-1'
```

**What the result means.** The hop check runs only the exchanges a hop can change, and its run is partial by design:
it always exits 1. Its lines are observations of this one path: the frames as they arrive (R14), the answer's headers
(R12: no `Content-Encoding`, the three set headers), the browser leaving (R16), and the heartbeats of a stream that
stays open for 90 s in the full profile (`H3.heartbeat-arrival`). The `H3` line itself stays `MANUAL`. Heartbeats
that arrive do not show that a hop allows 60 s of silence: each heartbeat resets the hop's silence timer, so a hop
whose limit is 20 s passes them all. Judge H3 and H4 from each hop's settings (the table above). The 90 s window
adds one fact: no hop on this path ended the stream within 90 s. The run does not see the hops between your relay
and Datapipelines (H7): the stand-in sits beside the relay.

**Watching the arrival times by hand.** This script prints each line of the stream with the time it arrived, the
answer's headers first. It needs bash 5 or later (for `EPOCHREALTIME`) and curl 7.76 or later (for
`--fail-with-body`), on Linux or macOS. Fill in the four values. Against the test deployment, `DASHBOARD_ID` is the
"main answer and 20-frame stream" id that `--print-setup` prints, and the body may be `{}`.

```bash
#!/usr/bin/env bash
set -euo pipefail
[ "${BASH_VERSINFO[0]}" -ge 5 ] || { echo "needs bash 5 or later" >&2; exit 2; }
RELAY='https://test-app.example/dp'
DASHBOARD_ID='<the dashboard id>'
SIGN_IN='X-Your-Test-Sign-In: test-person-1'
BODY_FILE='refresh-body.json'
curl --no-buffer --silent --show-error --include --fail-with-body \
  --header 'Accept: text/event-stream' --header 'Content-Type: application/json' \
  --header "$SIGN_IN" --data-binary "@$BODY_FILE" \
  "$RELAY/api/v1/dashboards/$DASHBOARD_ID/runtime/visualizations" |
  while IFS= read -r line || [ -n "$line" ]; do printf '%s %s\n' "$EPOCHREALTIME" "$line"; done
```

The first lines are the status and the headers: H2 is read there (no `content-encoding`). Then each frame and each
heartbeat has its own time. Lines that arrive in steps, as they are written, show that this path does not hold the
stream (H1). One block of lines at the end shows a hop that holds it. A status of 400 or more, a refused connection or
a cut stream ends the script with a non-zero exit. This shows H1 and H2 on this one path. It does not show H3 or H4:
read those from each hop's settings.

## 9. The browser side

**The page's files (S1).** Way (a), from the Datapipelines address:

```html
<link rel="stylesheet" href="https://datapipelines.example/css/datapipelines.css">
<script src="https://datapipelines.example/js/datapipelines.js"></script>
```

Content security policy for way (a): `script-src 'self' https://datapipelines.example; style-src
https://datapipelines.example; font-src https://datapipelines.example; connect-src 'self'`. `'self'` in `script-src`
is for your own initialization script (below), served as a file from your page's origin; `connect-src 'self'` is the
relay's origin when the page is on the same origin as the relay.

Way (b), through your relay under `B` (S2):

```html
<link rel="stylesheet" href="/dp/css/datapipelines.css">
<script src="/dp/js/datapipelines.js"></script>
```

Content security policy for way (b): `script-src 'self'; style-src 'self'; font-src 'self'; connect-src 'self'`. No
`'unsafe-inline'` is needed in either way, as long as your initialization code is a file. Written inline in the page,
it needs a nonce or a hash in `script-src` ([MDN script-src](https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Headers/Content-Security-Policy/script-src),
read 2026-11-30: "a nonce-source or a hash-source that matches the inline block").

Way (b) suits a page on the relay's own origin. The relay answers the files without cross-origin headers (S4), and a
browser loads fonts from another origin only with them ([MDN CORS](https://developer.mozilla.org/en-US/docs/Web/HTTP/Guides/CORS),
read 2026-11-30, lists "CSS: Web Fonts via @font-face" among the requests that use it), so a page on another origin
would have its fonts refused. Such a page takes the files by way (a).

**Theme sheets and fonts.** Add a theme sheet after the stylesheet (`/css/datapipelines-theme-dark.css`, or under `B`
in way (b)) and set `data-theme="dark"` on each element you hand to the client. The stylesheet asks for its fonts at
`../vendor/fonts/<family>/<file>`, relative to its own address. So a stylesheet served at `B/css/datapipelines.css`
asks for its fonts at `B/vendor/fonts/…`, which S2 serves; in way (a) they come from the Datapipelines address, whose
successful font answers carry `Access-Control-Allow-Origin: *`, so a page of any origin may use them. The full list
of themes and the stylesheet's rules are in [Dashboards §6.4](dashboards.md#64-the-chart-engine-on-the-page).

**`init` with `proxyBaseUrl`.** `proxyBaseUrl` is the relay's origin followed by `B`. The client sends the four routes
to `{proxyBaseUrl}/api/v1/dashboards/{id}/runtime/…`.

```js
var adapter = DatapipelinesDashboard.adapters(container, { parametersContainer: paramsEl });
var instance = DatapipelinesDashboard.init({
  server: { credentials: { proxyBaseUrl: "https://app.example/dp" } },
  dashboard: { id: DASHBOARD_ID, version: "released" },
  container: container,
  adapter: adapter,
  host: {
    credentials: "same-origin",
    requestHeaders: () => ({ "X-Your-Anti-Forgery": token }),
    onSessionEnded: () => signInAgain(),
  },
});
await instance.ready;
```

**The host hooks a relay needs.** The full table is [Dashboards §6.1](dashboards.md#61-the-api).

- `host.credentials` — `"same-origin"` by default: the browser sends the relay's own origin's cookies. `"include"`
  sends cookies to another origin (R25); `"omit"` sends none.
- `host.requestHeaders(request)` — returns extra headers for each request: your anti-forgery header (R5) or a header
  sign-in. A name that starts with `dp-`, or is `Accept` or `Content-Type`, is refused (`host.header_refused`).
- `host.onSessionEnded(info)` — called once when any route answers 401: sign the person in again, then call
  `instance.recover("retry")`.
- `host.reload()` — what the client does where it would reload the page; the default is `location.reload()`.

**Another origin (R25).** The page's `connect-src` names the relay's origin. Set `host.credentials: "include"` if your
sign-in is a cookie, and send `Access-Control-Allow-Credentials: true` from the relay. When the page and the relay are
on different sites, not only different origins, the cookie needs `SameSite=None; Secure`: such a cookie is sent "with
both cross-site and same-site requests", and "The Secure attribute must also be set"
([MDN Set-Cookie](https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Headers/Set-Cookie), read 2026-11-30).
Every header your `host.requestHeaders` adds (an anti-forgery or sign-in header) must be named in the preflight's
`Access-Control-Allow-Headers`. The relay sends `Access-Control-Expose-Headers: Retry-After, DP-Correlation-Id`:
"Only the CORS-safelisted response headers are exposed by default"
([MDN](https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Headers/Access-Control-Expose-Headers),
read 2026-11-30), so without it the client cannot read `Retry-After` and cannot tell a person when to try again.

## 10. Sizing and limits

- **Streams are counted by the person, requests by the key.** Forward `DP-End-User-Id` (section 3.10) and one person's
  open dashboards never refuse another person. Every request the relay sends counts against one rate, the key's.
- **Streams:** for each person the relay names, at most 6 open streams of one key
  (`datapipelines.sse.max-streams-per-end-user`), and for all of them together at most 500
  (`datapipelines.sse.max-streams-per-dashboard-key`). Streams opened without the header have their own limit instead,
  50 for the key (`datapipelines.sse.max-streams-per-user`). Each limit is per Datapipelines instance.
- **A refused stream:** 429 `rate_limit.exceeded` **without** `Retry-After`: nobody knows when a stream will end. Its
  `error.details.scope` says which limit: `end_user` (this person has too many dashboards loading), `key` (the
  application has) or `user` (the streams without the header have). Pass it on as it is; the client shows its text and
  the person tries again. A busy Datapipelines is another answer, 429 `dashboard.refresh.saturated`, **with**
  `Retry-After`. The relay's own limit (R19) is a third, 503, and is yours to size.
- **Requests:** 100 per second and 1,000 per minute per key (`datapipelines.rate-limit.requests-per-second`,
  `datapipelines.rate-limit.requests-per-minute`), shared by all instances. Above it: 429 `rate_limit.exceeded`.
- **A refresh's limit:** the dashboard's `timeouts.refresh_seconds`, 600 s when the dashboard states none, 900 s at
  most. Every hop's whole-request limit must be above it (H4).
- **Leaving:** when the browser leaves, Datapipelines stops the refresh after a grace of 30 s
  (`datapipelines.sse.disconnect-grace-seconds`), unless the abort arrives first.
- **Connections per origin:** over HTTP/1.1 a browser holds at most six connections to one origin, and each running
  refresh holds one (H5). Serve the relay over HTTP/2.
- **Many people at once:** each person who has the dashboard open while it refreshes holds one stream. Ask the
  Datapipelines operator to size the key's limit for your peak — `datapipelines.sse.max-streams-per-dashboard-key` when
  the relay sends `DP-End-User-Id`, `datapipelines.sse.max-streams-per-user` when it does not — and size your own
  relay's stream limit (R19) the same way. Use one key per application and environment (R6), so one application's peak
  does not use another's limit.

## 11. When it goes wrong

First open the error reference `dashboards-errors` (section 3.7 says where): every code the four routes, the stream, the client and the relay
can give, with what to do. Then this table, for what a code cannot show.

| What you see | Likely cause | Rule | Where to look |
|---|---|---|---|
| Nothing appears until the refresh is over, then everything at once | A hop or a middleware holds the stream | R14, R15, H1, H2 | The arrival-time command (section 8) at each hop; section 7 for your stack |
| The dashboard stops at a round number of seconds (15, 20, 30, 60, 100, 300) | A hop's whole-request or silence limit | R10, H3, H4 | The hops table (section 8) |
| Every refresh ends with `transport.stalled` | A hop holds even the heartbeats | H1, H2 | The arrival-time command: do `:` lines arrive every 15 s? |
| The person is asked to sign in again and again (401 loops) | The cookie is not sent: another origin without `credentials: "include"`, or `SameSite` | R3, R25 | The request's cookies in the browser's network panel |
| The relay's own 404 on a valid dashboard | The path under `B` is wrong, the id is the name, or your rule refuses this person | R1, R2, R4 | The relay's log line; the id from section 2 |
| Datapipelines' 404 `dashboard.not_found` on a valid route | The key's folders do not cover this dashboard, or it has no release | R1 | Ask the person to check the key's folders and the release |
| 429 under load | A stream limit is full, the key's request rate is spent, or Datapipelines is busy | Section 10 | The code; `error.details.scope` names a full stream limit; `Retry-After` is there for the other two |
| A refresh keeps running after the tab closed | The relay does not close the upstream when the browser leaves | R16 | Tool: `R16` |
| The relay's memory grows | No back-pressure: the relay reads faster than the browser takes | R18 | Tool: `R18`; ten slow readers at once |
| The relay stops answering while streams are open | Each stream holds a worker | R19 | Your server's worker model (section 7) |
| A cross-origin page never shows "try again in …" | `Retry-After` is not exposed | R25 | `Access-Control-Expose-Headers` on the real answers |
| Charts show numbers or dates in the wrong language | `host.locale` is not set; the chart engine's own text does not follow the hooks in this version | — | [Dashboards §6.1](dashboards.md#61-the-api) |

## 12. Security checklist

A reviewer ticks each line.

- [ ] **The key** is read from the secret configuration at start, and is in no page, answer, error or log (R6, R24).
- [ ] **The four paths** are the only ones relayed; everything else is the relay's 404 with no upstream call (R1, R2).
- [ ] **No `DP-` header** from the browser travels upstream, nor any other header outside section 3.6 (R7).
- [ ] **Sign-in** is checked before any upstream call; nobody signed in is 401 (R3).
- [ ] **The allow decision** is made per person and per dashboard id; a refusal is the 404 of an unknown id (R4).
- [ ] **Forged requests:** with a cookie sign-in, every POST carries your anti-forgery check (R5).
- [ ] **Cross-origin:** an exact origin, never `*` with cookies; or same origin (R25).
- [ ] **Logs** hold the seven fields of R24 and nothing else.
- [ ] **Limits:** the body bound, the timers and the stream limit are in place (R8, R9, R10, R19).
- [ ] **Who is asking:** the dashboard shows only data that every person allowed to open it may see (section 3,
  section 14).

## 13. The two worked examples and the tool

All four are in the Datapipelines source repository,
[github.com/msabiransari/datapipelines](https://github.com/msabiransari/datapipelines), under `examples/`.

- **The reference relay:** `examples/dashboard-proxy/` (Node 18 or later, no dependency). Run it with
  `DP_BASE_URL=<DP> DASHBOARD_KEY=<the dashboard key, from your secret store> RELAY_SIGN_IN=header
  RELAY_ALLOWED_DASHBOARDS=<the dashboard id> node examples/dashboard-proxy/proxy.mjs`. Its README names every
  setting and its default.
- **The reference relay's own tests:** `modules/web/src/test/js/dashboard-proxy.test.mjs` drives `proxy.mjs` against a
  stand-in upstream (the bytes passed unchanged, the header sets, the four-route fence, the stream's timing, the
  answers that are not a success, the relay's own answers and the timers) and fails on a relay that holds the stream;
  `tests/integration-tests/src/test/kotlin/co/datapipelines/integration/DashboardKeyE2eTest.kt` runs the script against
  the real application with a real key. They test the reference relay; your relay's tests are your own (section 6).
- **The Kotlin/Spring example:** `examples/dashboard-relay-spring/` (Kotlin coroutines on Spring WebFlux and Reactor
  Netty, a Gradle build of its own; measured on Spring Boot 4.1.3 with `kotlinx-coroutines` 1.10.2, 2026-12-03). Its
  README also says where a host's own sign-in and forged-request check run (R5). It reads the same settings as the reference relay;
  run it with `./gradlew -p examples/dashboard-relay-spring run`. Its tests
  (`./gradlew -p examples/dashboard-relay-spring check`) hold each rule on its own stand-in, the refusals the tool
  prints `MANUAL` among them, and run the tool against it twice: the full profile with its observation records, both
  certificate pairs, the client's files and an origin, then the connect-limit probe. Its README says how each run is
  read.
- **The page:** `examples/dashboard-embed/` (`index.html` and `embed.js`): the two files, the two data attributes and
  `init` against the relay.
- **The checking tool:** `examples/dashboard-relay-check/` (Node, no dependency). `node check.mjs --print-setup`
  prints the address of its stand-in for Datapipelines, a fake key (`relay-check-fake-key`) and the dashboard ids it
  will ask for. Point your relay at that address with that key, then run
  `node check.mjs --relay <your relay> --sign-in-header '<a test sign-in>' --log <your relay's log>`.
  Add `--origin <your page's origin>` for R25, `--base-path <B>`, and `--slow` for the four 60-second timers. Its
  README explains every option, profile and line.

**The verdict.** The tool prints one line per rule (`PASS`, `FAIL`, `MANUAL`, `SKIP`) and one indented line per
subcheck, which may also say `UNVERIFIED`. `--json` prints the same verdict as JSON. The exit code is 0 only when every
mandatory subcheck passed; 1 when one failed or could not be judged (the run is then incomplete); 2 for a usage or
setup error. `MANUAL` lines are the obligations a person checks (section 3 says how); they are listed apart and do not
change the exit code. A run limited with `--only` is partial and always exits 1.

**The kinds of run and line.** A baseline run (the sign-in option and `--log`, in the default full profile) is quick
and incomplete: the four 60-second checks print `SKIP` and the run says so. The full run adds `--slow` and takes about
4 minutes. A scoped run (`--only`, or `--through-hops` in section 8) runs part of the rules; it is partial and always
exits 1. Some checks run only when their option is given: `--origin` for R25 and `--expect-client-files` for the
client's files. A `MANUAL` line is either a refusal your own tests prove on your own fixture (section 6) or a
person's check; neither becomes a pass. The `fast` profile shrinks every timer for a quick test and cannot certify
the 60-second ones.

**What a run cannot see from outside.** Five subchecks need more than the full run, and stay `UNVERIFIED` without
it:

- `R9.tls`, the relay's certificate check: a TLS stand-in with a pair your relay trusts (`--stand-in-tls-cert`,
  `--stand-in-tls-key`) and a second pair it does not (`--stand-in-tls-untrusted-cert`,
  `--stand-in-tls-untrusted-key`), and in the full profile the instrumented build below, whose records show the
  handshakes;
- `R9.connect-timer`, the 5 s connect limit: its own run with `--expect-pending-connect <port>`, your relay's
  upstream pointed at a listener the tool keeps pending, and the instrumented build. That run measures the one limit,
  reports it and stops; it is not the full run;
- `R18.retained`, `R18.release` and `S5.pause-resume`, the memory one stream holds, its release when the browser
  leaves, and a file passed on as it arrives: an instrumented build of the relay that writes the tool's observation
  records (`--observations <dir> --relay-build <sha256>`).

**Where the reference relay's result for these five comes from.** The tool's own self-test in the full profile,
`RELAY_CHECK_PROFILE=full node --test modules/web/src/test/js/dashboard-relay-check.test.mjs` (about 14 minutes),
builds an instrumented copy of the reference relay and names its build `ref-` and the first 12 hex digits of the
SHA-256 of `proxy.mjs`. Its round "A.1 full profile" runs that copy at the production timers behind a TLS stand-in
with both pairs, with `--slow` and `--observations`: there `R9.tls`, `R18.retained`, `R18.release` and
`S5.pause-resume` pass, and `R9.connect-timer` stays unverified. Its round "R9.connect-timer" measures the connect
limit with `--expect-pending-connect` on the same copy, at the fast profile's 100 ms. Each result belongs to that
build and that run. So four of the five passed at the production timers on that build. `R9.connect-timer` was
measured only on the fast build, at its 100 ms limit, and stayed unverified in the production-timer round: this
document shows no measurement of a 5 s connect limit. A result at a shortened timer covers the shortened build only.
A team proves `R9.tls` and the three memory subchecks for its own relay with the same setups, or by its own tests of
R9 and R18. A claim about its relay's connect limit needs an exchange that measures the limit that relay is configured
with, where it runs: `--expect-pending-connect` against that build with its configured timers, or the team's own test
at that value.

**A real run.** The reference relay at its defaults (5 s, 60 s, 60 s, 60 s), header sign-in, the client's files on,
one allowed origin; the tool in the full profile with `--slow`, `--origin` and `--log`, run on 2026-11-30 (Node
24.21.0). This is the whole output, with two kinds of edit: the log file's path is written `relay.log`, and the
tool's references to internal records are left out (one shown as `…`).

```text
PASS R1
  PASS R1.config the sign-in you gave: GET config answered 200; the stand-in saw GET /api/v1/dashboards/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa01/runtime/config
  PASS R1.parameters the sign-in you gave: POST parameters answered 200; the body passed byte for byte
  PASS R1.abort the sign-in you gave: POST abort answered 200; the stand-in saw POST /api/v1/dashboards/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa01/runtime/refreshes/631118e2-5d5d-4504-8538-71b3eb037985/abort
  PASS R1.visualizations POST visualizations answered 200; the stand-in saw the request
MANUAL R2
  MANUAL R2 another method, a fifth path, a query string, a non-UUID id, `..` and encoded separators are refused with 404 proxy.not_found and nothing upstream — the fixture regression suite (modules/web/src/test/js/dashboard-proxy.test.mjs) checks this on the reference; a person checks their own build's behavior
MANUAL R3
  MANUAL R3.fixture nobody signed in: 401 proxy.unauthenticated, no upstream call — the fixture regression suite holds this for the reference
MANUAL R4
  MANUAL R4 who may open which dashboard: the relay decides by the host's own rules (a refusal is the same 404 as an unknown id, no upstream call) — the host's wiring is a person's check
MANUAL R5
  MANUAL R5 when sign-in rides a cookie, every POST carries the host's usual protection against forged cross-site requests — the host's own behavior
PASS R6
  PASS R6.headers the fake key appears in no answer header
  PASS R6.bodies the fake key appears in no answer body
  MANUAL R6.startup the key is read from the host's secret configuration and the relay refuses to start without it — the fixture regression suite covers the reference's behavior
PASS R7
  PASS R7.closed-set 49 upstream requests carried exactly DP-API-Key, Accept, Content-Type, Accept-Encoding: identity, DP-Correlation-Id (fresh each time) and the transport framing; …; nothing the browser sent traveled
PASS R8
  PASS R8.at-limit-declared a 262,144-byte body with Content-Length declared: answered 200, the stand-in saw 262144 bytes
  PASS R8.at-limit-chunked the same body sent in two chunks (Transfer-Encoding): answered 200, the stand-in saw 262144 bytes
  MANUAL R8.over-limit a body above 262,144 bytes is refused with 413 proxy.body_too_large before any upstream call — checked by the fixture regression suite, not this CLI
SKIP R9
  PASS R9.redirect the stand-in answered 302; the relay must not follow it — browser saw 502 proxy.upstream_invalid; the redirect target was asked 0 times
  PASS R9.no-headers the stand-in accepted and never answered; the relay cut at 60003.719979 ms (expected 60000 ± 100/1000) with 504 proxy.upstream_timeout
  PASS R9.port-closed with the stand-in's port closed: 502 proxy.upstream_unreachable, and after it returned the relay answered 200
  UNVERIFIED R9.tls no --observations given: the TLS handshake is not visible to the browser side
  UNVERIFIED R9.connect-timer no --observations given and no --expect-pending-connect: the connect deadline is not visible to the browser side
PASS R10
  PASS R10.non-stream-total a drip that outlives the total-answer deadline: the read ended error at 60001.890687 ms (expected 60000 ± 100/1000); 32 bytes arrived
  PASS R10.stream-idle a stream that goes silent after its headers: the read ended error at 60001.74374799999 ms after the headers (expected 60000 ± 100/1000)
  PASS R10.idle-reset a stream that writes one frame and falls silent: the read ended error at 60002.124866 ms after the last write (expected 60000 ± 100/1000; a relay that armed the timer on the headers alone would cut about 100.51841300001252 ms early)
PASS R11
  PASS R11.statuses the stand-in answered 400, 403, 404, 409, 429, 500; the browser saw the same
PASS R12
  PASS R12.pass-headers Content-Type, Retry-After and DP-Correlation-Id passed on a success, all six refusals and the stream (the client sent Accept-Encoding: gzip, br)
  PASS R12.set-headers every answer of these routes carries Cache-Control: no-store, no-transform, X-Accel-Buffering: no, X-Content-Type-Options: nosniff (8 answer kinds ran)
  PASS R12.forbidden-absent no Set-Cookie, no Content-Encoding, no Content-Length on the stream
PASS R13
  PASS R13.stream-hash the main stream's byte hash matches on both sides (frames, the split frame, the coalesced pair and the comment line; 857 bytes)
PASS R14
  PASS R14.headers-first headers reached the browser at 3 ms (within 300); the first body byte at 503 ms (the stand-in sent it at 500)
  PASS R14.frame-latency 20 frames (seq 0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19); 0 of them arrived more than 150 ms after the stand-in wrote them
PASS R15
  PASS R15.report R14 passed and R12 passed; what usually breaks it: a hop or server that buffers, compresses or caches the answers of these routes (proxy buffering, gzip, entity-tag filters, loggers that capture a body)
PASS R16
  PASS R16.heartbeat-arrival 1 heartbeat comment line reached the browser while the stream was open
  PASS R16 at once
PASS R17
  PASS R17.upstream-break the upstream socket broke mid-stream: the read ended error after 3 frames, no error body written into the stream
  PASS R17.normal-end the upstream ended normally: the read ended end after 5 frames; the hash matches on both sides
SKIP R18
  PASS R18.backpressure the reader blocked 3000 ms; the relay took 11599872 bytes upstream in that window (bound 33554432)
  PASS R18.ordered-completion after the block the stream completed: read ended end with 50331648 of 50331648 bytes; the hash matches both the stand-in and the independent pattern
  UNVERIFIED R18.retained retained bytes need the instrumented build (--observations with --relay-build); run the self-test's instrumented round
  UNVERIFIED R18.release after the browser left mid-stream the stand-in's socket closed at 2 ms (cap 10000 ms); but the release's ownership half is unverified without the relay's observation record (the observation run is absent, stale or unclaimable)
MANUAL R19 (served 20 of 20 together) a person checks the relay's own stream-limit policy — an open stream must not occupy a scarce worker; the relay may refuse beyond its limit with 503 proxy.busy and Retry-After
PASS R20
  PASS R20.error-passage six refusal answers passed with status, Content-Type, Retry-After and body; the texts may differ
PASS R21
  PASS R21.envelope-passive 3 relay-made answers all had the envelope shape, a known code with its status, a message text and object details
MANUAL R22
  MANUAL R22 a sign-in that ends while a stream is open does not cut the stream (it ends by itself within the refresh limit); the next request is answered by R3 — the fixture holds this
PASS R23
  PASS R23.abort-open-stream with a stream of the same caller open, the abort was answered in 5 ms (limit 2000); the stream was still open
PASS R24
  PASS R24.log-hygiene the fake key and the marker text are in no line of relay.log
PASS R25
  PASS R25.preflight the preflight answered 204 with the exact origin, both methods, the needed headers, the exposed headers and Vary: Origin
  PASS R25.real-answers the real answers of the runtime routes carry the same CORS headers
  PASS R25.wildcard-credentials never Access-Control-Allow-Origin: * beside credentials
PASS S2
  PASS S2.allowed-paths GET and HEAD of the js, the css, a theme sheet and a font answered with the stand-in's bytes and headers, Cache-Control: no-cache included
PASS S3
  PASS S3.file-headers 8 file requests went upstream with only Accept, Accept-Encoding: identity and If-None-Match; no key, no cookie
PASS S4
  PASS S4.conditional GET and HEAD with If-None-Match answered 304 with the validator, no body, no Set-Cookie, and nosniff set
  PASS S4.upstream-404 GET and HEAD of a pattern-valid but unknown theme answered the upstream's own 404 text/plain, forwarded with no Set-Cookie and nosniff set
SKIP S5
  PASS S5.completeness the 3 MiB script arrived complete and in order (3145728 of 3145728 bytes, byte for byte the stand-in's pattern)
  UNVERIFIED S5.pause-resume the file passed on as it arrives needs the instrumented build (--observations); run the self-test's instrumented round
  MANUAL S5.bounded R18's bounded memory for files — verified by the pause-resume observation above when the instrumented build is used
MANUAL S6
  MANUAL S6 sign-in for the client's files is the host's choice; they hold no data and are the same for everyone — the examples serve them without sign-in, behind a setting that is off by default
RESULT: 20 rules PASS, 0 FAIL, 7 MANUAL, 3 SKIP — INCOMPLETE: R18.retained is unverified without --observations; R18.release is unverified without a claimable observation run; S5.pause-resume is unverified without --observations; R9.tls needs --observations in the full profile; R9.tls did not pass (UNVERIFIED) — a complete verdict requires it; R9.connect-timer did not pass (UNVERIFIED) — a complete verdict requires it
```

Exit 1, with no rule failed: five subchecks are unverified without the setups above, so the run is incomplete. The
`RESULT` line gives six reasons for the five (`R9.tls` twice: once for the missing records, once as not passed).
`SKIP R9`, `SKIP R18` and `SKIP S5` are rule lines whose judged subchecks passed while one stayed `UNVERIFIED`. The
`MANUAL` lines are listed apart. The words after each `MANUAL` line's dash are the tool's own. For `MANUAL R22`, the
reference relay's test suite covers the sign-in when a request arrives (R3); it has no case yet for a sign-in that
ends while a stream is open, so that case is not shown for the reference. A team writes that test for its own relay,
as R22's row in section 3 says. The same configuration, run again at once with `--json`, wrote a document with
the same outcome for every rule and subcheck printed above, the same six reasons under `incomplete_reasons`, and
`"exit_code": 1`, and the process exited 1. The document also lists `H3` with the status `—` and no subchecks: the
hop rule is judged only in a `--through-hops` run (section 8).

That run predates the end user's id (section 3.10). From 2026-12-04 the same run prints one more row under `PASS R7`,
`MANUAL R7.end-user`, whose text says the obligation, that the tool sent no end user's id and did not check it, and
which tests do; and the clause of the `R7.closed-set` line shown as `…` reads "a relay may also send DP-End-User-Id,
and this tool does not check where its value comes from (R7.end-user)". Neither changes a status, a reason or the exit
code. The row is in every report the tool prints, in both forms: this complete run, the connect-limit probe
(`--expect-pending-connect`) and the run that stops at its first request when the relay answers 401 and no sign-in was
given. In those two it is R7's only row, so R7 reads `MANUAL R7`; their exit codes and reasons are unchanged.

## 14. What this contract does not cover

- **Resume of a cut stream.** A cut stream is lost; the client offers a retry, which starts a new refresh. Nothing
  reads `Last-Event-ID`.
- **Who the person is.** Datapipelines does not sign your users in and does not know them. The relay names the
  person with `DP-End-User-Id` (section 3.10); what that person may see is the query's own join, written by the
  dashboard's author. For pipelines called through a published endpoint the same rule works without the header: your
  backend calls the endpoint with the signed-in person's id as a parameter, and the query joins the request to that
  person's own rows.
- **The language of the chart text.** `host.locale` sets numbers and dates in tables, KPI cards and parameter
  controls; the chart engine's own text does not follow the hooks in this version.

## Appendix A: Change Log

| Date | Version | Change |
|---|---|---|
| 2026-11-30 | v1.0 | First version: the relay rules R1 to R25, the client's files S1 to S6, the hops H1 to H7, the timers, the reference algorithm, the ten steps, the stack and hop tables, sizing, the troubleshooting table, the security checklist, the examples and the tool. |
| 2026-12-10 | v1.1 clarification | Section 10: with `DP-End-User-Id` forwarded, streams are counted by the person and then by the key, in place of the limit for streams without the header; which setting to size; a refused stream's 429 carries no `Retry-After`, a busy Datapipelines' does. |
| 2026-12-09 | v1.1 clarification | Section 3.10 distinguishes the Datapipelines View-as session sender from the bound dashboard key used by the relay. |
| 2026-12-04 | v1.1 | The end user's id: R7 and section 3.6 add `DP-End-User-Id`, built from the relay's own sign-in; the reference algorithm sets it; section 3.10 "The end user's id" (where it comes from, who may send it and who is refused first, what the relay's own tests assert, form, missing, what is recorded (each execution's parameters and its own `execution_started` event's parameter list, nothing else), adoption over the pipeline, parameter-set, dashboard and template versions, and rollback); the checking tool sends no end user's id and prints `MANUAL R7.end-user` in every report, the connect-limit probe and the early stop at a 401 with no sign-in included (R7's row, section 13); section 14 no longer says per-person values are unavailable. |
