# Dashboard relay

**Status:** v1.0 (normative: the contract every host's relay follows, in any language)
**Owner:** datapipelines.co core
**Last updated:** 2026-11-30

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
| R7 | The upstream request carries exactly these headers: `DP-API-Key` (the key); `Accept` and, on a POST, `Content-Type`, both as the browser sent them; `Accept-Encoding: identity`; `DP-Correlation-Id`, a fresh version-4 UUID (or the host's own request id when that is one). Nothing else the browser sent travels: no `Cookie`, no `Authorization`, no anti-forgery header, no `Origin`, no `Referer`, no forwarding header, no `Last-Event-ID`, and never a `DP-` header from the browser. | Datapipelines trusts only the key. A header from the browser could carry your users' cookies to another server, or pretend to be something only your relay may say. `identity` keeps the stream uncompressed. | Tool: `PASS R7` (`R7.closed-set`). The full list is the table in section 3.6. |
| R8 | A POST body is passed byte for byte: not parsed, not rewritten. A body above 262,144 bytes is refused with 413 `proxy.body_too_large` before any upstream call. | Parsing and writing again changes bytes (numbers, key order) that Datapipelines checks. The bound stops one request from filling the relay's memory. | Tool: `PASS R8` (`R8.at-limit-declared`, `R8.at-limit-chunked`); its `MANUAL R8.over-limit` line: send 262,145 bytes, with `Content-Length` and without it, and see 413 and no upstream call. |
| R9 | The upstream call verifies the certificate, never follows a redirect (a 3xx answer becomes 502 `proxy.upstream_invalid`), waits 5 s at most to connect and 60 s at most for the answer's headers. Cannot connect: 502 `proxy.upstream_unreachable`. Headers too late: 504 `proxy.upstream_timeout`. The relay keeps serving after either. | A redirect could send the key to another address. Without the two limits, a dead Datapipelines would hold the browser's request open forever. | Tool: `PASS R9` (`R9.redirect`, `R9.no-headers`, `R9.port-closed`; `R9.tls` and `R9.connect-timer` need the setups in section 13). |
| R10 | On the three routes that are not the stream, the whole answer has 60 s. On the stream there is **no** limit on the whole answer; the only limit is silence: 60 s without one byte from upstream (four missed heartbeats) is a broken upstream, R17. | A refresh may run for many minutes (section 10) and sends a heartbeat every 15 s, so silence, not length, shows that it is broken. | Tool: `PASS R10` (`R10.non-stream-total`, `R10.stream-idle`, `R10.idle-reset`). Section 4 has the exact timers. |

### 3.4 The answer to the browser

| Rule | What the relay does | Why | How to check |
|---|---|---|---|
| R11 | The status is the one Datapipelines sent. | The client decides what to do from the status and the code. A changed status changes that decision. | Tool: `PASS R11` (`R11.statuses`). |
| R12 | Three headers pass from the upstream answer when present: `Content-Type`, `Retry-After`, `DP-Correlation-Id`. The relay sets three on every answer of these routes: `Cache-Control: no-store, no-transform`, `X-Accel-Buffering: no`, `X-Content-Type-Options: nosniff`. Nothing else passes: no `Set-Cookie`, no `Content-Encoding`, no `Content-Length` on the stream. | `no-transform` and `X-Accel-Buffering: no` ask the hops in front not to compress or hold the answers. Datapipelines' own cookies and lengths do not belong to your origin. | Tool: `PASS R12` (`R12.pass-headers`, `R12.set-headers`, `R12.forbidden-absent`). |
| R13 | The body is the upstream's bytes, in order, unchanged: never parsed, re-framed, compressed or added to. The one exception is section 3.7: the two texts and the `doc_url` of an error envelope. | The client reads the stream frame by frame; a changed byte breaks a frame. | Tool: `PASS R13` (`R13.stream-hash`). |
| R14 | On the stream, the answer's headers are sent when the upstream's headers arrive, and each piece of the body is written and flushed when it arrives. A frame is never held for the next one. | A held frame is a chart that does not move. The tool allows 150 ms from the moment Datapipelines writes a frame. | Tool: `PASS R14` (`R14.headers-first`, `R14.frame-latency`). |
| R15 | Nothing in the host's stack between the relay's code and the socket may hold or wrap the answers of these routes: compression, caching and entity-tag filters, loggers that capture a body, error wrappers. | Each of these holds bytes or rewrites the body. Section 7 lists the usual ones per framework. | Tool: `PASS R15` (`R15.report`, by R14 and R12). |
| R16 | When the browser leaves, the relay closes the upstream request: within one second on a stack that is told of a closed connection as it happens; on a stack that learns of it only when a write fails, at the latest at the second write after it (two heartbeats, 30 s). A relay prefers the first kind of stack. | A refresh nobody watches still runs queries and holds one of the key's streams (section 10). | Tool: `PASS R16` (`R16.heartbeat-arrival` and a line saying which of the two kinds it saw). |
| R17 | When the upstream ends normally, the answer ends normally. When the upstream breaks, or R10's silence limit passes, after the answer has started, the relay cuts the browser's connection without a normal end and writes nothing more. An error body is never written into a started stream. | After the status line is sent, the only way to say "broken" is to cut. A body written into the stream would look like data. The client shows a cut stream as a lost connection. | Tool: `PASS R17` (`R17.upstream-break`, `R17.normal-end`). |
| R18 | When the browser reads slowly, the relay stops reading the upstream until the browser has taken what it holds. What one stream may hold in memory is bounded (1 MiB is ample). | Without this, one slow phone makes the relay hold a whole refresh in memory, and many make it run out. | Tool: `PASS R18` (`R18.backpressure`, `R18.ordered-completion`; `R18.retained` and `R18.release` need the instrumented round, section 13). |
| R19 | An open stream does not occupy a scarce worker. The relay uses non-blocking I/O, or a pool sized for the number of streams it expects at once. It may refuse beyond its own limit with 503 `proxy.busy` and `Retry-After`. | A stream stays open for the whole refresh. Twenty open streams on twenty workers of a pool of twenty stop every other page of your application. | Tool, MANUAL line: `MANUAL R19` (it reports how many of 20 streams it held at once). Check your server's worker model in section 7. |
| R20 | An answer from Datapipelines that is not a success passes with its status, `Content-Type`, `Retry-After` and body (section 3.7 aside). | The client reads `error.code` and `error.details` to decide what to show and whether to retry. | Tool: `PASS R20` (`R20.error-passage`). |
| R21 | The relay's own answers use the product's envelope in its smallest form, `{"error": {"code": …, "message": …, "details": {…}}}`, with the eight codes of section 3.5 and no others. A relay may add `user_message`, the text for a person. The host may add members beside `error` or inside it (a request id). | The client reads every refusal the same way, whoever made it. | Tool: `PASS R21` (`R21.envelope-passive`). |
| R22 | A sign-in that ends while a stream is open does not cut the stream (it ends by itself within the refresh limit); the next request is answered by R3. | Cutting a running refresh gains nothing: its data was allowed when it started. | Tool, MANUAL line: `MANUAL R22`. A test: end the sign-in during a stream; the stream completes; the next request gets 401. |
| R23 | The abort route is relayed like the others and is answered while a stream of the same person is open. | The client posts an abort when a person changes a filter or leaves. A relay that runs one request per person at a time never answers it. | Tool: `PASS R23` (`R23.abort-open-stream`). |
| R24 | One log line per request: the route's name, the dashboard id, the status, the duration, the bytes sent, the correlation id, whether the browser left. Never the key, a body, a selection or the upstream's message text. | These seven fields answer "what happened to this request"; the rest is a secret or a person's data. | Tool: `PASS R24` (`R24.log-hygiene`, when you pass `--log`). |
| R25 | A page on another origin than the relay is supported but not recommended. Then the relay answers the preflight for the four paths: the exact allowed origin (never `*` with cookies), `Access-Control-Allow-Methods: GET, POST`, the allowed request headers by name, `Access-Control-Allow-Credentials: true` when cookies are used, `Access-Control-Expose-Headers: Retry-After, DP-Correlation-Id`, `Vary: Origin`. The real answers carry the same allowed origin, `Access-Control-Allow-Credentials` when cookies are used, `Access-Control-Expose-Headers` and `Vary: Origin`. | Without `Expose-Headers` the page cannot read `Retry-After`. Another origin also means cross-site cookies and an extra round trip for every POST. | Tool: `PASS R25` (`R25.preflight`, `R25.real-answers`, `R25.wildcard-credentials`, when you pass `--origin`). |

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
is in the error reference `dashboards-errors`, served by Datapipelines at `DP/skill/dashboards-errors.md` (Markdown, no key needed). Use its table
of classes to write your branches: one branch per class, not per code. A class that says "retry" is where your page
waits for `Retry-After`; a class that says "sign in" is where your page signs the person in again; every other class is
shown as it is. Read it before you write the relay's error branches, and before you write the page's handling.

### 3.8 The client's files

The client is one script, `/js/datapipelines.js`, and one stylesheet, `/css/datapipelines.css`. A theme sheet is
`/css/datapipelines-theme-<name>.css`. The stylesheet asks for its fonts by addresses relative to itself
(`../vendor/fonts/<family>/<file>`). All of these are public: no key, no sign-in.

| Rule | What the relay does | Why | How to check |
|---|---|---|---|
| S1 | A page gets the client's files in one of two ways, chosen per deployment: (a) from the Datapipelines address, which the browser must then reach and the page's content security policy must name for scripts, styles and fonts; (b) through the host, under the relay's base `B`. The files are never copied into the host's build or repository. | A copied file stops matching the server on its next update. Way (b) keeps the Datapipelines address away from the browser. | You: choose a way per deployment; section 9 has the page lines for each. |
| S2 | For way (b) the host answers `GET` and `HEAD` for exactly these: `B/js/datapipelines.js`; `B/css/datapipelines.css`; `B/css/datapipelines-theme-<name>.css`, `<name>` of 1 to 40 lower-case letters; `B/vendor/fonts/<family>/<file>`, each of the two segments of 1 to 100 characters from letters, digits, `.`, `_`, `-`, and neither `.` nor `..`. Any other path is R2's 404, with no upstream request. | An exact list keeps the file routes from becoming a way to reach anything else on Datapipelines. | Tool: `PASS S2` (`S2.allowed-paths`). |
| S3 | The upstream request is the same path without `B`, with the headers `Accept`, `Accept-Encoding: identity` and, when the browser sent it, `If-None-Match`. **It carries no `DP-API-Key`**: the files are public, and a key sent where none is needed is a key exposed for nothing. | — | Tool: `PASS S3` (`S3.file-headers`). |
| S4 | The answer passes the status (200, 304, 404) and the headers `Content-Type`, `Content-Length`, `ETag`, `Cache-Control`; the relay sets `X-Content-Type-Options: nosniff`; nothing else passes. A 304 has no body. | `ETag` and `Cache-Control` let the browser keep the files and ask only "has it changed?". | Tool: `PASS S4` (`S4.conditional`, `S4.upstream-404`). |
| S5 | R9 (limits, no redirects), R10 (the answer's 60 s), R18 (bounded memory: the file is passed on as it arrives) and R24 (the log line) hold. The stream rules do not apply; a hop in front may compress these answers. | The script is a few megabytes; holding it whole in memory for many browsers at once adds up. | Tool: `PASS S5` (`S5.completeness`; `S5.pause-resume` needs the instrumented round). |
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
| Close upstream after the browser leaves | 1,000 ms | R16 |
| Memory one stream may hold | 1 MiB | R18 |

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

One request, from arrival to end. Translate it into your language. Each step names its rule.

```text
on request(method, path, query, headers, body):
  route = match(path without B)                                 # R1: four routes, UUID ids
  if route is none or query is not empty or method is wrong:
      return own_error(404, "proxy.not_found")                  # R2
  if route is a client file:                                    # S2; only when you serve them
      return relay_file(route, headers)                         # S3, S4, S5
  person = your_sign_in(headers)                                # R3
  if person is none: return own_error(401, "proxy.unauthenticated")
  if not your_rule_allows(person, route.dashboard_id):          # R4
      return own_error(404, "proxy.not_found")
  check_anti_forgery(method, headers)                           # R5, cookie sign-in only
  if method is POST:
      body = read_at_most(262144 + 1)                           # R8
      if size(body) > 262144: return own_error(413, "proxy.body_too_large")
  if route is visualizations and open_streams >= your_limit:    # R19: the stream
      return own_error(503, "proxy.busy", retry_after = 1)
  up_headers = { DP-API-Key: KEY,                               # R6, R7
                 Accept-Encoding: identity,
                 DP-Correlation-Id: new_uuid_v4() }
  copy Accept; on POST copy Content-Type                        # R7: nothing else
  connect to DP with certificate check, within 5 s              # R9
      on failure: return own_error(502, "proxy.upstream_unreachable")
  send method, DP + path without B, up_headers, body            # R1, R8
  wait for answer headers, within 60 s of connect               # R9
      on timeout: return own_error(504, "proxy.upstream_timeout")
  if status is 3xx: return own_error(502, "proxy.upstream_invalid")   # R9: no redirect
  answer_headers = pass(Content-Type, Retry-After, DP-Correlation-Id) # R12
                   + Cache-Control: no-store, no-transform
                   + X-Accel-Buffering: no
                   + X-Content-Type-Options: nosniff
  send status and answer_headers now; flush                     # R11, R14
  loop:
      chunk = read upstream                                     # R10 timers run here
      if chunk is end: end the answer normally; break           # R17
      if upstream broke or a timer fired: cut the connection; break   # R17: no error body
      write chunk; flush                                        # R13, R14
      if the write did not complete:                            # R18
          stop reading; wait for the write (paused-writer timer)
  on browser gone at any point: close the upstream request      # R16, within 1 s
  log one line: route, dashboard id, status, duration,          # R24
                bytes, correlation id, browser left
```

`own_error(status, code)` writes `{"error": {"code": code, "message": "…", "details": {}}}`, the message a short
text of your own for a developer (never the key or a body), with `Content-Type: application/json` and the three headers the relay sets (R12, R21). For a plain route the 60 s whole-answer timer (R10)
runs from "send method"; if it fires before you sent your headers, answer 504 `proxy.upstream_timeout`; after, cut.

## 6. Build it in ten steps

Each step ends with a check that fails when the step is wrong. Keep the checks as automated tests.

1. **The four routes and the 404.** Match the four paths under `B`, with UUID ids, and refuse everything else with
   `proxy.not_found`. *Check:* a test sends each of R2's cases and asserts 404 and no upstream call.
2. **Sign-in and the allow decision.** Use your sign-in; apply your rule per dashboard id. *Check:* no sign-in → 401;
   a person not allowed → 404; both with no upstream call (R3, R4). With cookies: a POST without the anti-forgery
   token is refused (R5).
3. **The upstream request with its exact headers.** Build the header set from section 3.6 only. *Check:* a test
   upstream records the headers and asserts the exact set; a browser `Cookie` and a `DP-` header do not arrive (R7).
4. **The three plain routes end to end.** Config, parameters and abort, with the body passed byte for byte and the
   answer's three headers. *Check:* the test upstream answers 200, 400, 404, 429 with `Retry-After`, and 500; the
   browser side sees the same status, the three passed headers, the three set headers and the same body bytes (R8,
   R11, R12, R13, R20).
5. **The stream, unbuffered.** Send the headers when they arrive and flush every chunk. *Check:* the test upstream
   writes one frame every 250 ms; each arrives within 150 ms of being written (R14). Run it through your real
   middleware stack, not around it (R15).
6. **Leaving, cut and silence.** *Check:* close the browser side mid-stream → the upstream connection closes within
   1 s (R16); break the upstream mid-stream → the browser's connection ends without a normal end and with no extra
   bytes (R17); upstream silent for 60 s → cut (R10).
7. **Back-pressure.** *Check:* the browser side stops reading while the upstream writes many megabytes; the relay's
   memory for that stream stays under 1 MiB, and the upstream is not read while the writer is paused (R18).
8. **Limits and the relay's own errors.** *Check:* a 262,145-byte body → 413 before any upstream call; a closed
   upstream port → 502; no headers for 60 s → 504; a 302 → 502 and the redirect target is never asked; more open
   streams than your limit → 503 with `Retry-After` (R8, R9, R19, R21).
9. **Logging.** *Check:* after a run, search the log for the key and for a marker text you put in a body: neither is
   there; each request has one line with the seven fields (R6, R24).
10. **Run the checking tool, then the hop check.** Run the tool against your relay on your own machine (section 13)
   until it reports no `FAIL`, and paste its result in your review. Then deploy, and run it with `--through-hops`
   against the public address, to check every hop in front (section 8).

## 7. What in your stack will break it

These are defaults of common frameworks and HTTP clients that buffer, compress, wrap or limit an answer (R15) or hold
a worker (R19). Every row was read in the product's own documentation on 2026-11-30; the link is in the row. What
was not confirmed is not listed. Check the version you use: defaults change.

### 7.1 JavaScript and TypeScript

| Product | What it does by default | What to do instead | Source |
|---|---|---|---|
| Express with the `compression` middleware | Buffers to compress: "this module does not work out of the box with server-sent events". | Do not apply it to the relay's routes, or call `res.flush()` after every write. | [README](https://github.com/expressjs/compression#server-sent-events) |
| Fastify with `@fastify/compress` | "The global compression hook is enabled by default." | Set `compress: false` on the relay's routes, or register it with `{ global: false }`. | [README](https://github.com/fastify/fastify-compress) |
| Fastify | `bodyLimit` defaults to 1 MiB. | Your own 262,144-byte limit still applies (R8). | [Server reference](https://fastify.dev/docs/latest/Reference/Server/) |
| Next.js | "By default, Next.js uses gzip to compress rendered content and static files when using next start or a custom server." | Turn `compress` off for the server that runs the relay, or run the relay outside it. | [compress](https://nextjs.org/docs/app/api-reference/config/next-config-js/compress) |
| `fetch` (browser standard, also in Node) | `redirect` "Defaults to follow". | Pass `redirect: "manual"` and treat a 3xx as `proxy.upstream_invalid` (R9). | [MDN RequestInit](https://developer.mozilla.org/en-US/docs/Web/API/RequestInit) |
| axios (Node) | `decompress: true` by default; `timeout` "default is `0` (no timeout)"; following redirects "buffers the entire stream in RAM". | Use `responseType: "stream"`, `maxRedirects: 0`, `decompress: false`, and your own R9/R10 timers. | [README](https://github.com/axios/axios#request-config) |

### 7.2 Java and Kotlin

| Product | What it does by default | What to do instead | Source |
|---|---|---|---|
| Spring Boot response compression | Off by default (`server.compression.enabled` is `false`); when on, it compresses the listed types. | Leave it off, or keep `text/event-stream` out of `server.compression.mime-types`. | [Application properties](https://docs.spring.io/spring-boot/appendix/application-properties/index.html) |
| Spring MVC async answers (`ResponseBodyEmitter`, `SseEmitter`, `StreamingResponseBody`) | "The default timeout value for async requests depends on the underlying Servlet container"; Tomcat's is "30000 (30 seconds)". | Set the timeout for the stream route above the dashboard's refresh limit (section 10), or to none, and rely on R10's silence timer. | [Spring MVC async](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html), [Tomcat connector](https://tomcat.apache.org/tomcat-10.1-doc/config/http.html) |
| Spring `WebClient` | Codecs buffer "By default those are set to 256KB". | Read the stream as a flux of buffers and write each one; never collect the body. | [WebClient configuration](https://docs.spring.io/spring-framework/reference/web/webflux-webclient/client-builder.html) |
| Ktor server Compression | "By default, Ktor doesn't compress specific content types, such as audio, video, image, and text/event-stream." | Keep that exclusion if you install Compression. | [Compression](https://ktor.io/docs/server-compression.html) |
| Ktor client `HttpTimeout` | `requestTimeoutMillis` is "a timeout for a whole HTTP call"; `socketTimeoutMillis` is "the maximum time in between two data packets". | For the stream, no request timeout; socket timeout 60 s (R10). For the other routes, request timeout 60 s. | [Timeout](https://ktor.io/docs/client-timeout.html) |
| `java.net.http.HttpClient` | Redirects: "a default redirection policy of NEVER". | Keep it; read the body as a stream (an input stream or a subscriber) and write as you read. | [HttpClient.Builder](https://docs.oracle.com/en/java/javase/21/docs/api/java.net.http/java/net/http/HttpClient.Builder.html) |

### 7.3 Python

| Product | What it does by default | What to do instead | Source |
|---|---|---|---|
| Starlette and FastAPI `GZipMiddleware` (Starlette 1.10.0) | It skips "by default `text/event-stream`, to avoid compressing server-sent events". | Keep that default. Stream with `StreamingResponse`. | [Starlette middleware](https://github.com/encode/starlette/blob/1.10.0/docs/middleware.md) |
| Django under WSGI | "Streaming responses will tie a worker process for the entire duration of the response." | Run the relay under ASGI with an async iterator; under ASGI, "If the client disconnects during a streaming response, Django will cancel the coroutine". | [Request and response objects](https://docs.djangoproject.com/en/5.2/ref/request-response/) |
| Django `GZipMiddleware` | Compresses unless, among others, "The response has already set the Content-Encoding header". | Leave it out of the relay's routes. | [Middleware](https://docs.djangoproject.com/en/5.2/ref/middleware/) |
| gunicorn | `timeout` "Default: 30 Workers silent for more than this many seconds are killed and restarted"; "Only set this noticeably higher if you're sure of the repercussions for sync workers." | Do not serve the stream route from sync workers; use an async worker or an ASGI server (R19). | [Settings](https://gunicorn.org/reference/settings/) |
| httpx | "raise a `TimeoutException` after 5 seconds of network inactivity"; "does **not follow redirects by default**"; gzip and deflate "will automatically be decoded". | Set `timeout=httpx.Timeout(60.0, connect=5.0)`, use `client.stream(...)` and `iter_raw()`, and send `Accept-Encoding: identity` yourself (R7). The 60 s for a whole plain answer (R10) is a timer of your own. | [Timeouts](https://www.python-httpx.org/advanced/timeouts/), [Compatibility](https://www.python-httpx.org/compatibility/), [Quickstart](https://www.python-httpx.org/quickstart/) |
| requests | "By default, requests do not time out"; "By default Requests will perform location redirection for all verbs except HEAD". | `timeout=(5, 60)`, `allow_redirects=False`, `stream=True`; read raw chunks. Blocking: one thread per stream (R19). | [Advanced usage](https://requests.readthedocs.io/en/latest/user/advanced/), [Quickstart](https://requests.readthedocs.io/en/latest/user/quickstart/) |
| aiohttp client | "300 seconds (5min) total timeout"; `auto_decompress=True`; `allow_redirects=True`. | `ClientTimeout(total=None, connect=5, sock_read=60)` for the stream, `auto_decompress=False`, `allow_redirects=False`. | [Client reference](https://docs.aiohttp.org/en/stable/client_reference.html) |

### 7.4 Go

| Product | What it does by default | What to do instead | Source |
|---|---|---|---|
| `net/http/httputil.ReverseProxy` | "The FlushInterval is ignored when ReverseProxy recognizes a response as a streaming response, or if its ContentLength is -1". | Fine for the stream; you still enforce R7's header set and R10's timers yourself. | [httputil](https://pkg.go.dev/net/http/httputil) |
| `net/http` `Client` | `Timeout` "includes connection time, any redirects, and reading the response body"; the default redirect policy is "to stop after 10 consecutive requests"; the Transport asks for gzip unless the request has its own `Accept-Encoding`. | No `Client.Timeout` on the stream; a `CheckRedirect` that returns `http.ErrUseLastResponse`; set `Accept-Encoding: identity` (R7). | [net/http](https://pkg.go.dev/net/http) |

### 7.5 C\#

| Product | What it does by default | What to do instead | Source |
|---|---|---|---|
| ASP.NET Core response compression | "specifies a set of default MIME types that it can encode". | Do not apply it to the relay's routes. | [Response compression](https://learn.microsoft.com/en-us/aspnet/core/performance/response-compression?view=aspnetcore-9.0) |
| `HttpClient` | `Timeout` "The default value is 100,000 milliseconds (100 seconds)"; `AllowAutoRedirect` "The default value is true". | `HttpCompletionOption.ResponseHeadersRead` ("the timeout applies only up to where the headers end"), `AllowAutoRedirect = false`, your own silence timer. | [Timeout](https://learn.microsoft.com/en-us/dotnet/api/system.net.http.httpclient.timeout?view=net-9.0), [AllowAutoRedirect](https://learn.microsoft.com/en-us/dotnet/api/system.net.http.httpclienthandler.allowautoredirect?view=net-9.0), [HttpCompletionOption](https://learn.microsoft.com/en-us/dotnet/api/system.net.http.httpcompletionoption?view=net-9.0) |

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
| Apache httpd 2.4 | Yes: `flushpackets off` | `flushpackets=on` on the `ProxyPass` | Only for types you configure in `mod_deflate` | 60 s (`ProxyTimeout`, default `Timeout 60`) | not confirmed | [mod_proxy](https://httpd.apache.org/docs/2.4/mod/mod_proxy.html), [core](https://httpd.apache.org/docs/2.4/mod/core.html), [mod_deflate](https://httpd.apache.org/docs/2.4/mod/mod_deflate.html) |
| HAProxy 3.2 | not confirmed | — | Only when `compression` is configured | `timeout server` and `timeout client` (inactivity; unset is infinite, with a warning) | — | [configuration](https://docs.haproxy.org/3.2/configuration.html) |
| Envoy | not confirmed | — | Only with the compressor filter; it skips `no-transform` | 5 min (`stream_idle_timeout`) | 15 s per route (`timeout`; 0 turns it off) | [route](https://www.envoyproxy.io/docs/envoy/latest/api-v3/config/route/v3/route_components.proto), [timeouts FAQ](https://www.envoyproxy.io/docs/envoy/latest/faq/configuration/timeouts), [compressor](https://www.envoyproxy.io/docs/envoy/latest/configuration/http/http_filters/compressor_filter) |
| Traefik | No: streaming answers are flushed at once | — | Only with the compress middleware; use `excludedContentTypes` | none by default (`forwardingTimeouts.readTimeout` 0s) | none by default (entry point `writeTimeout` 0s) | [service](https://doc.traefik.io/traefik/reference/routing-configuration/http/load-balancing/service/), [serversTransport](https://doc.traefik.io/traefik/reference/routing-configuration/http/load-balancing/serverstransport/), [entry points](https://doc.traefik.io/traefik/reference/install-configuration/entrypoints/), [compress](https://doc.traefik.io/traefik/reference/routing-configuration/http/middlewares/compress/) |
| Kubernetes ingress-nginx | No: `proxy-buffering` is `off` | — | No: `use-gzip` is `false` | 60 s (`proxy-read-timeout`) | none for the whole answer | [ConfigMap](https://github.com/kubernetes/ingress-nginx/blob/main/docs/user-guide/nginx-configuration/configmap.md) |
| AWS Application Load Balancer | not confirmed | — | not confirmed | 60 s (idle timeout attribute) | — | [attributes](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/edit-load-balancer-attributes.html) |
| AWS API Gateway | REST: yes, transfer mode `BUFFERED` by default | REST: transfer mode `STREAM` | not confirmed | REST streaming: 5 min (regional), 30 s (edge-optimized) | HTTP API: 30 s maximum integration timeout | [transfer mode](https://docs.aws.amazon.com/apigateway/latest/developerguide/response-transfer-mode.html), [HTTP API quotas](https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-quotas.html) |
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

What this means in practice: the defaults of Google Cloud's load balancer (30 s), Azure Application Gateway (20 s),
Envoy (15 s), API Gateway's HTTP API (30 s) and Fastly (15 s between bytes) cut a refresh; each needs its setting
raised (H3, H4) before it can carry the stream. An AWS Lambda stream is not stopped when the browser leaves ("streamed
responses are not interrupted or stopped when the invoking client connection is broken"), so it cannot meet R16.

**For a product not listed.** Run the checking tool's hop check against the public address:
`node check.mjs --relay https://your-app.example/dp --through-hops`. Or watch the arrival times yourself: a stream
that arrives in pieces every 15 s or faster passes H1 to H3; one that arrives all at once, or ends at a round number of
seconds, fails.

```text
curl -N -s -H 'Accept: text/event-stream' -H 'Content-Type: application/json' \
  -H '<your sign-in header>' --data-binary @refresh-body.json \
  https://your-app.example/dp/api/v1/dashboards/<the dashboard id>/runtime/visualizations \
  | while IFS= read -r line; do printf '%s %s\n' "$(date +%T.%N)" "$line"; done
```

`refresh-body.json` is the body the client sends for a refresh: copy it from the browser's network panel.

## 9. The browser side

**The page's files (S1).** Way (a), from the Datapipelines address:

```html
<link rel="stylesheet" href="https://datapipelines.example/css/datapipelines.css">
<script src="https://datapipelines.example/js/datapipelines.js"></script>
```

Content security policy for way (a): `script-src https://datapipelines.example; style-src
https://datapipelines.example; font-src https://datapipelines.example; connect-src 'self'` (the relay's origin, when
the page is on the same origin as the relay).

Way (b), through your relay under `B` (S2):

```html
<link rel="stylesheet" href="/dp/css/datapipelines.css">
<script src="/dp/js/datapipelines.js"></script>
```

Content security policy for way (b): `script-src 'self'; style-src 'self'; font-src 'self'; connect-src 'self'`. No
`'unsafe-inline'` is needed in either way.

**Theme sheets and fonts.** Add a theme sheet after the stylesheet (`/css/datapipelines-theme-dark.css`, or under `B`
in way (b)) and set `data-theme="dark"` on each element you hand to the client. The stylesheet asks for its fonts at
`../vendor/fonts/<family>/<file>`, relative to its own address. So a stylesheet served at `B/css/datapipelines.css`
asks for its fonts at `B/vendor/fonts/…`, which S2 serves; in way (a) they come from the Datapipelines address, which
allows any origin to use them. The full list of themes and the stylesheet's rules are in
[Dashboards §6.4](dashboards.md#64-the-chart-engine-on-the-page).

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
  sign-in. A name that starts with `dp-`, `Accept` or `Content-Type` is refused (`host.header_refused`).
- `host.onSessionEnded(info)` — called once when any route answers 401: sign the person in again, then call
  `instance.recover("retry")`.
- `host.reload()` — what the client does where it would reload the page; the default is `location.reload()`.

**Another origin (R25).** The page's `connect-src` names the relay's origin. Set `host.credentials: "include"` if your
sign-in is a cookie; the cookie then needs `SameSite=None; Secure`. The relay sends
`Access-Control-Expose-Headers: Retry-After, DP-Correlation-Id`; without it the client cannot read `Retry-After`
and cannot tell a person when to try again.

## 10. Sizing and limits

- **One key is one budget.** Datapipelines counts streams and requests by the key, not by the person behind it.
- **Streams:** at most 50 open streams per key on one Datapipelines instance (`datapipelines.sse.max-streams-per-user`;
  the counters are per instance). A refused stream is 429 with `Retry-After`; the client shows when to try again.
- **Requests:** 100 per second and 1,000 per minute per key (`datapipelines.rate-limit.requests-per-second`,
  `datapipelines.rate-limit.requests-per-minute`), shared by all instances. Above it: 429 `rate_limit.exceeded`.
- **A refresh's limit:** the dashboard's `timeouts.refresh_seconds`, 600 s when the dashboard states none, 900 s at
  most. Every hop's whole-request limit must be above it (H4).
- **Leaving:** when the browser leaves, Datapipelines stops the refresh after a grace of 30 s
  (`datapipelines.sse.disconnect-grace-seconds`), unless the abort arrives first.
- **Connections per origin:** over HTTP/1.1 a browser holds at most six connections to one origin, and each running
  refresh holds one (H5). Serve the relay over HTTP/2.
- **Many people at once:** each person who has the dashboard open while it refreshes holds one stream. Ask the
  Datapipelines operator to size `datapipelines.sse.max-streams-per-user` for your peak, and size your own relay's
  stream limit (R19) the same way. Use one key per application and environment (R6), so one application's peak does
  not use another's budget.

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
| 429 under load | The key's stream or rate budget is used up | R19, section 10 | `Retry-After`; the number of open streams |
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

All three are in the Datapipelines source repository,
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

**What a run cannot see from outside.** Three subchecks need more than the plain run, and are `UNVERIFIED` without it:

- the relay's certificate check and connect timer (`R9.tls`, `R9.connect-timer`): run against a TLS stand-in
  (`--stand-in-tls-cert`, `--stand-in-tls-key`, and an untrusted second pair), and `--expect-pending-connect <port>`;
- the memory one stream holds and its release (`R18.retained`, `R18.release`) and a file passed on as it arrives
  (`S5.pause-resume`): an instrumented build of the relay that writes the tool's observation records
  (`--observations <dir> --relay-build <sha256>`).

The reference relay passes these in the tool's own self-test, which builds the instrumented relay. A team proves them
for its own relay the same way, or by its own tests of R9 and R18.

**A real run.** The reference relay at its defaults (5 s, 60 s, 60 s, 60 s), header sign-in, the client's files on,
one allowed origin; the tool in its full profile with the four slow timers, run on 2026-11-30 (Node 24.21.0). This
is the whole output, with two edits: the log file's path is written `relay.log`, and the tool's references to
internal records are left out (one shown as `…`).

```text
PASS R1
  PASS R1.config the sign-in you gave: GET config answered 200; the stand-in saw GET /api/v1/dashboards/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa01/runtime/config
  PASS R1.parameters the sign-in you gave: POST parameters answered 200; the body passed byte for byte
  PASS R1.abort the sign-in you gave: POST abort answered 200; the stand-in saw POST /api/v1/dashboards/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa01/runtime/refreshes/cad38201-6b20-423c-accb-0372821cd4a2/abort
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
  PASS R9.no-headers the stand-in accepted and never answered; the relay cut at 60004.27692 ms (expected 60000 ± 100/1000) with 504 proxy.upstream_timeout
  PASS R9.port-closed with the stand-in's port closed: 502 proxy.upstream_unreachable, and after it returned the relay answered 200
  UNVERIFIED R9.tls no --observations given: the TLS handshake is not visible to the browser side
  UNVERIFIED R9.connect-timer no --observations given and no --expect-pending-connect: the connect deadline is not visible to the browser side
PASS R10
  PASS R10.non-stream-total a drip that outlives the total-answer deadline: the read ended error at 60000.84368500001 ms (expected 60000 ± 100/1000); 32 bytes arrived
  PASS R10.stream-idle a stream that goes silent after its headers: the read ended error at 60007.272151 ms after the headers (expected 60000 ± 100/1000)
  PASS R10.idle-reset a stream that writes one frame and falls silent: the read ended error at 60002.73519000001 ms after the last write (expected 60000 ± 100/1000; a relay that armed the timer on the headers alone would cut about 100.4456239999854 ms early)
PASS R11
  PASS R11.statuses the stand-in answered 400, 403, 404, 409, 429, 500; the browser saw the same
PASS R12
  PASS R12.pass-headers Content-Type, Retry-After and DP-Correlation-Id passed on a success, all six refusals and the stream (the client sent Accept-Encoding: gzip, br)
  PASS R12.set-headers every answer of these routes carries Cache-Control: no-store, no-transform, X-Accel-Buffering: no, X-Content-Type-Options: nosniff (8 answer kinds ran)
  PASS R12.forbidden-absent no Set-Cookie, no Content-Encoding, no Content-Length on the stream
PASS R13
  PASS R13.stream-hash the main stream's byte hash matches on both sides (frames, the split frame, the coalesced pair and the comment line; 857 bytes)
PASS R14
  PASS R14.headers-first headers reached the browser at 1 ms (within 300); the first body byte at 502 ms (the stand-in sent it at 500)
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
  PASS R18.backpressure the reader blocked 3000 ms; the relay took 11534336 bytes upstream in that window (bound 33554432)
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
  PASS R23.abort-open-stream with a stream of the same caller open, the abort was answered in 4 ms (limit 2000); the stream was still open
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

Exit 1, and that is the honest result for a run from outside: the certificate, connect-timer and memory subchecks
are unverified without the setups above, so the run is incomplete. No rule failed. The `MANUAL` lines are the
person's obligations of section 3, listed apart. The same session in the fast profile with `--json` exited 1 too, and
its document said `"exit_code": 1` with the same reasons under `incomplete_reasons`: the two verdicts agree.

## 14. What this contract does not cover

- **Resume of a cut stream.** A cut stream is lost; the client offers a retry, which starts a new refresh. Nothing
  reads `Last-Event-ID`.
- **Per-person values.** An embedded dashboard shows only data that every person allowed to open it may see. A
  dashboard whose rows must differ per person is not embedded until the dashboard can take the person's id from the
  host's backend (planned; not available in this version). For pipelines called through a published endpoint the
  rule already works today: your backend calls the endpoint with the signed-in person's id as a parameter (for
  example a parent's id), and the query joins the requested student to that parent's own children, so a changed
  student id returns no rows.
- **The language of the chart text.** `host.locale` sets numbers and dates in tables, KPI cards and parameter
  controls; the chart engine's own text does not follow the hooks in this version.

## Appendix A: Change Log

| Date | Version | Change |
|---|---|---|
| 2026-11-30 | v1.0 | First version: the relay rules R1 to R25, the client's files S1 to S6, the hops H1 to H7, the timers, the reference algorithm, the ten steps, the stack and hop tables, sizing, the troubleshooting table, the security checklist, the examples and the tool. |
