# The dashboard reference relay

`proxy.mjs` is the **reference relay** — the host-application backend that relays the four dashboard
runtime routes, and (optionally) the client's public files, to Datapipelines behind a key the browser
never sees. It is **an example, not a product**: a host copies it, sets its own environment, and
replaces the two marked places below with its own sign-in and its own per-dashboard authorization.
Dependency-free Node >= 18 (`node:http`, `node:https`, `node:crypto`).

## First: who may call, and which dashboards

The two places a host replaces for its own rules are both near the top of the file:

- **`whoIsCalling(req)`** — the host's sign-in. The example has two modes (set `RELAY_SIGN_IN`):
  `header` reads the caller from the `x-example-user` request header; `none` admits every caller and
  prints a warning at start. A real host replaces this with its own session check (a cookie, a token,
  a session store) and returns null when nobody is signed in.
- **`isAllowedDashboard(caller, id)`** — whether this person may open this dashboard. The example
  checks the `RELAY_ALLOWED_DASHBOARDS` list. A real host replaces this with its own lookup.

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

The rules this relay implements are written in the relay document
`docs/dashboard-relay.md`, once that document lands (#1120).
