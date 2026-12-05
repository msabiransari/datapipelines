# The dashboard reference relay

`proxy.mjs` is the **reference relay** — the host-application backend that relays the four dashboard
runtime routes, and (optionally) the client's public files, to Datapipelines behind a key the browser
never sees. It is **an example, not a product**: a host copies it, sets its own environment, and
replaces the two marked places below with its own sign-in and its own per-dashboard authorization.
Dependency-free Node >= 18 (`node:http`, `node:https`, `node:crypto`).

## First: who may call, and which dashboards

The places a host replaces for its own rules are all near the top of the file:

- **`whoIsCalling(req)`** — the host's sign-in. The example has two modes (set `RELAY_SIGN_IN`):
  `header` reads the caller from the `x-example-user` request header; `none` admits every caller and
  prints a warning at start. A real host replaces this with its own session check (a cookie, a token,
  a session store) and returns null when nobody is signed in.
- **`isAllowedDashboard(caller, id)`** — whether this person may open this dashboard. The example
  checks the `RELAY_ALLOWED_DASHBOARDS` list. A real host replaces this with its own lookup.
- **`endUserIdFor(caller)`** — the end user's id the relay sends upstream as `DP-End-User-Id` on all
  four runtime routes, for dashboards whose pipelines filter rows by the person (`end_user_id`,
  #1124; `docs/dashboard-relay.md` §3.10). It is built only from the relay's own sign-in result, never
  from the request's body, query or headers; the browser cannot set it, because the relay drops every
  `DP-` header the browser sends (R7). The example sends the caller for `header` and nothing for
  `none` (`anonymous` is not a person, so a dashboard that reads the end user answers `missing`).
  A real host returns the id it agreed with the dashboard's author — an id, never a name or an email
  address — or null when there is no person.

## Settings

All settings come from the environment. A missing required setting, or a value that is not valid,
ends the start with exit 2 and one line naming the setting (never its value).

| Setting | Required | Default | What it does |
|---|---|---|---|
| `DP_BASE_URL` | yes | — | The Datapipelines origin to serve from (an `http://` or `https://` origin). |
| `DASHBOARD_KEY` | yes | — | The `dashboard`-kind API key (minted on the Keys page). Sent server-side only. |
| `RELAY_SIGN_IN` | yes | — | `none` (every caller admitted) or `header` (read the caller from `x-example-user`). |
| `RELAY_ALLOWED_DASHBOARDS` | yes | — | A comma-separated list of dashboard ids, or `*` for every dashboard the key covers. |
| `PORT` | no | `8080` | The port to listen on; `0` lets the system pick one. |
| `RELAY_BASE_PATH` | no | (empty) | The mount path `B` the relay is served under, e.g. `/dp`. |
| `RELAY_ALLOWED_ORIGIN` | no | (unset) | One exact HTTP(S) origin for cross-origin pages; unset = no cross-origin answer at all. |
| `RELAY_CLIENT_FILES` | no | `off` | `off` (the client's files stay the relay's 404) or `on` (serve them, below). |
| `RELAY_MAX_STREAMS` | no | `100` | The most open streams at once; beyond it the relay answers 503. |
| `RELAY_MAX_BODY_BYTES` | no | `262144` | A POST body above this is refused 413 before any upstream call. |
| `RELAY_CONNECT_MS` | no | `5000` | How long the upstream may take to connect. |
| `RELAY_HEADERS_MS` | no | `60000` | How long the upstream's answer may take to send its headers. |
| `RELAY_ANSWER_MS` | no | `60000` | The whole-answer deadline for the three non-stream routes. |
| `RELAY_SILENCE_MS` | no | `60000` | The stream's silence limit: this long without one upstream byte cuts the stream. |

## The client's files (S1, S6)

A page loads the client's files one of two ways, chosen per deployment:

- **(a) from the Datapipelines address.** The browser then has to reach Datapipelines directly, and the
  page's content security policy must name that address for scripts, styles and fonts.
- **(b) through this relay**, under the base `B`. Set `RELAY_CLIENT_FILES=on`. The relay answers `GET` and
  `HEAD` for exactly `/js/datapipelines.js`, `/css/datapipelines.css`, the theme sheets and the fonts, and
  forwards them to Datapipelines **with no key** — they are public and the same for everyone, so a key sent
  where none is needed is a key exposed for nothing.

Either way the files are never copied into the host's build or repository: the script and the server are one
release, and a copied file drifts from the server that writes the configuration it reads.

There is **no sign-in** on these paths. The files hold no data and are identical for every caller, so this
example serves them without sign-in behind a setting (`RELAY_CLIENT_FILES`) that is off by default. A host
that wants its own sign-in even on public files may add its own check at the same marked place in the file.

## What the relay answers by itself

The relay's own answers use the product envelope (`{"error": {"code": …, "message": …, "details": …}}`)
with these codes and no others:

| Code | Status | When |
|---|---|---|
| `proxy.not_found` | 404 | a path or method outside the four routes, a non-UUID id, a query string, or a dashboard outside the allow-list |
| `proxy.unauthenticated` | 401 | nobody is signed in |
| `proxy.body_too_large` | 413 | a POST body above `RELAY_MAX_BODY_BYTES` |
| `proxy.busy` | 503 | at the open-stream limit (with `Retry-After`) |
| `proxy.upstream_unreachable` | 502 | Datapipelines cannot be reached, or its certificate did not verify |
| `proxy.upstream_invalid` | 502 | Datapipelines answered a redirect (the relay never follows one) |
| `proxy.upstream_timeout` | 504 | Datapipelines did not send its answer's headers in time |
| `proxy.failed` | 500 | an unexpected relay failure |

## Running it

```
DP_BASE_URL=https://dp.example.co DASHBOARD_KEY=dpk_… \
RELAY_SIGN_IN=none RELAY_ALLOWED_DASHBOARDS='*' \
node proxy.mjs
```

The first line it prints is the start line (`dashboard-proxy listening on :<port> -> <DP_BASE_URL>
(four runtime routes, key in env)`); with `RELAY_SIGN_IN=none` a warning line follows it.

## Running the tests

`node --test modules/web/src/test/js/dashboard-proxy.test.mjs` (the relay rules, against a stub
upstream) and `node --test modules/web/src/test/js/dashboard-embed-example.test.mjs` (the embedded
example). The full-duration timer cases run separately with
`env RELAY_TEST_PROFILE=full node --test modules/web/src/test/js/dashboard-proxy.test.mjs`.

The backpressure tests read the relay's retained-buffer telemetry through the test-only setting
`RELAY_BUFFER_TELEMETRY=<file>` (a file path): when set, the relay appends one JSON line per finished
request with the retained buffer's high-water mark. It is a test instrument, not a deployment setting.

The rules this relay implements are written in the relay document
[`docs/dashboard-relay.md`](../../docs/dashboard-relay.md).
