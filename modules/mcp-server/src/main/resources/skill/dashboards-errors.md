---
area: dashboards
layer: reference
purpose: Every error an embedded dashboard's callers can meet — the four runtime routes' 400+ answers, the refresh stream's failure frames, the client library's own codes and the reference relay's codes — with what each side does with them.
---

# Errors an embedded dashboard can answer

You are implementing the client half of an embedded dashboard: a host page, or the backend relay
in front of it (`examples/dashboard-proxy/proxy.mjs`). This is what the four runtime routes can
refuse with, what the refresh stream can say when it goes wrong, and which of your own layers can
fail — one code vocabulary, so a relay decides handling from the answer itself. The embedding
lifecycle itself is the `dashboards-embedding` reference; this one is only what goes wrong.

Every HTTP refusal is the same envelope (rest-api §4.2): `error{code, message, user_message,
details, doc_url}` plus `schema_version` and `correlation_id`. The status, `error.code` and the
members of `error.details` are the contract — the relay's, the host's and the client's decisions
branch on them. `message` (technical) and `user_message` (the person's) are texts: they may change
between versions, a relay may replace either and drop `doc_url` (D10), and nothing acts on their
wording. This page quotes both as they are today, `<angle-bracketed>` where a variable part sits;
in relay mode the person reads `user_message` only (D15).

What fills a `<…>` part: `<id>`, `<refresh_id>`, `<version>` — an id the CALLER named; `<path>` —
the request's own field name; `<limit>`, `<max>`, `<n>`, `<c>`, `<bytes>` — configured numbers;
`<kind>`, `<name>`, `<key>`, `<window>` — a kind word, an object name an author or operator chose,
a setting key, the window's own name. Nothing else ever enters a text, a `details` value or a
stream reason: no row, no selection, no credential, no driver message. A pinning test replays a
marker-bearing board and asserts the marker never surfaces.

## Before the stream — any of the four routes first

Whatever the route (config GET, parameters POST, refresh POST, abort POST), these answer before
the handler judges anything:

| status | code | details members | Retry-After | message (as sent) | user_message (as sent) | who fixes |
| ---- | ---- | ---- | ---- | ---- | ---- | ---- |
| 401 | `auth.api_key.missing` | — | no | "No credentials provided" | "You are not signed in. Sign in and try again." | operator — the relay's key is missing from its environment |
| 401 | `auth.api_key.invalid` | — | no | "API key not recognized or revoked" | "That key is not valid. An MCP key is created on the Keys page; an API key is created there too." | operator — rotate or re-mint the key |
| 401 | `auth.api_key.expired` | — | no | "API key past expiration" | "That key has expired. Create a new one on the Keys page." | operator |
| 401 | `auth.principal_deactivated` | — | no | "Account deactivated" | "This account has been deactivated. Contact an administrator." | operator — the key is valid; its owner's account is not (deactivation kills every credential within one liveness window) |
| 404 | `auth.key_workspace_inactive` | `workspace` | no | "The workspace '<name>' this key is pinned to is deactivated" | "This API key's workspace has been deactivated. Contact an administrator." | operator — the key's workspace was deactivated; a 404, not a 403, so the pinned workspace's state is not confirmed to a caller without it |
| 503 | `auth.secret_verification.unavailable` | — | no | "Secret verification is temporarily unavailable" | "Sign-in is temporarily unavailable on our side. Try again in a moment; if it keeps happening, contact an administrator." | operator — the native Argon2 check itself failed (#847: fail-closed like `rate_limit.unavailable`; nothing is known about the credential, so the client may retry with the same one) |
| 429 | `rate_limit.exceeded` | `limit`, `window`, `retry_after_seconds` | yes | "Per-user rate limit of <limit> requests per <window> exceeded." | "You're sending requests faster than we allow. Wait a moment and try again." | host's team — one key is one budget; pace or size it |
| 429 | `rate_limit.unavailable` | `retry_after_seconds` | yes | "The rate limiter could not evaluate this request and refused it." | "We couldn't check your request against our limits just now, so it wasn't run. Try again shortly." | operator — the limiter's own dependency is down (fail-closed by design, 083); the 429 is shared so a `rate_limit.*` back-off needs no change |
| 413 | `request.body_too_large` | `limit_bytes` | no | "Request body exceeded the <bytes>-byte cap; refused before any parser read it." | "That request is too large. Send less data and try again." | host's team |
| 403 | `endpoint.key_kind_refused` | `reason: dashboard_key_off_surface \| mcp_key_off_surface \| endpoint_key_off_surface \| server_key_off_surface` | no | "A dashboard key may only call the runtime routes of the dashboards its folder bindings cover — a dashboard with no binding on any ancestor of its name is served to no one." (each kind's own sentence on its own off-surface route) | "This kind of API key can't be used here." | host's team — a `dashboard` key off the runtime routes, or another kind's key on them |
| 400 | `dashboard.validation.body_invalid` | `reason: malformed_json` | no | "Request body is not valid JSON: <parser text, at most 200 characters>" (the parser's own diagnostic — it may quote a fragment of the body; a relay may replace the message per D10) | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — the body is not JSON |
| 400 | `pipeline.execution.invalid_parameter_type` | `parameter` | no | "Parameter '<name>' is missing or not of the expected type." | "The pipeline run couldn't be completed." | host's team — the path id is not an id |
| 405 | `pipeline.execution.aborted` | `reason: method_not_allowed`, `allowed` | no | "<METHOD> is not supported on this endpoint." (the `Allow` header lists the verbs) | "That action isn't available on this address." | host's team — the verb is wrong; the stand-in code is deliberate (§13 has no 405 row) |
| 406 | `endpoint.not_acceptable` | `produces` | no | "This route cannot produce a representation the request's Accept header admits." | "This address can't answer in the format the request asked for." | host's team — fix the relay's `Accept` |

An unknown path under `/api` answers `404 pipeline.execution.not_found` (`reason:
endpoint_not_found`, "No endpoint serves <METHOD> <uri>.") — but a relay never reaches that: its
own `proxy.not_found` refuses a misrouted call first. A 401 in browser mode ends the session
(`host.session_ended`); in relay mode it means the RELAY's key, not the person.

## Per route — the handler's own answers

Judged in this order; `configuration_stale`, `dependency_missing` and `not_found` hide a foreign
board as the same 404 — an id proves nothing about what the caller may not see. Reading others'
refreshes is `refresh_not_found` without `execution.read_all`.

| route | status | code | details members | Retry-After | message (as sent) | user_message (as sent) | who fixes |
| ---- | ---- | ---- | ---- | ---- | ---- | ---- | ---- |
| config | 404 | `dashboard.not_found` | `id` | no | "Dashboard '<id>' not found." | "We couldn't find that dashboard." | host's team — the key's folder binding does not cover the board, or it is absent |
| config | 404 | `dashboard.not_found` | `id`, `version` | no | "The dashboard '<id>' has no version <version>." | "We couldn't find that dashboard." | host's team — a session caller naming an absent version |
| config | 409 | `dashboard.runtime.dependency_missing` | `dependency`, `name`, `reason: not_found \| not_released \| not_read_only` | no | "A <kind> this dashboard pins no longer holds." (a gone pin, or a source a refresh may not run) / "A <kind> this dashboard pins is not released — release it first, then try this board again." | "This dashboard changed while it was open. Reload it and try again." | the dashboard's author — re-pin, release, or re-source; nothing a caller retries |
| config | 403 | `dashboard.key.kind_refused` | `reason: version_is_session_only` | no | "A dashboard key may not name a dashboard version — the version routes are the preview page's, a session's." | "This key can't be used here." | host's team — drop the `?version=` query |
| parameters | 400 | `dashboard.validation.body_invalid` | `path`, `reason: missing \| wrong_type \| malformed \| too_large \| unknown_value \| unexpected` | no | "The request's '<path>' is not acceptable." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — the body is judged whole before anything is looked up |
| parameters | 409 | `dashboard.runtime.dependency_missing` | `dependency`, `name`, `reason: not_found \| not_released \| not_read_only` | no | (as config — the resolver runs before the parameters evaluation) | (as config) | (as config) |
| parameters | 409 | `dashboard.runtime.configuration_stale` | `configuration_id` | no | "This dashboard changed while it was open. Reload it and try again." | (same sentence) | the dashboard's author changed it — reload the configuration; the client also flags `configurationStale` |
| parameters | 404 | `dashboard.not_found` | `id` | no | "Dashboard '<id>' not found." | "We couldn't find that dashboard." | host's team |
| refresh | 403 | `dashboard.key.kind_refused` | `reason: version_is_session_only` | no | (as config) | "This key can't be used here." | host's team |
| refresh | 429 | `rate_limit.exceeded` | `limit`, `window: concurrent_streams` | yes | "Per-user limit of <max> concurrent execution streams reached." | "You're sending requests faster than we allow. Wait a moment and try again." | host's team — close a stream first; one key's every visitor shares the cap |
| refresh | 400 | `dashboard.validation.body_invalid` | `path: refresh_id`, `reason: reused \| malformed` | no | "The request's 'refresh_id' is not acceptable." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — a refresh id is single-use even for a failed start; mint a new one |
| refresh | 404 | `dashboard.not_found` | `id` | no | "Dashboard '<id>' not found." | "We couldn't find that dashboard." | host's team |
| refresh | 409 | `dashboard.runtime.configuration_stale` | `configuration_id` | no | (as parameters) | (same sentence) | reload |
| refresh | 400 | `dashboard.validation.body_invalid` | `path: selections`, `reason: selections_invalid`, `parameters` (≤20 names) | no | "The selections are not valid for this dashboard's parameters." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — re-fetch the parameter state and re-validate |
| refresh | 400 | `dashboard.validation.body_invalid` | (path, reason — the scope/targets shape) | no | "The request's '<path>' is not acceptable." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — `scope` and `targets` disagree |
| refresh | 400 | `dashboard.validation.empty_targets` | `field: targets` | no | "A refresh with scope 'targets' must name at least one visualization." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team |
| refresh | 400 | `dashboard.validation.target_not_visualization` | `field: targets`, `name` (≤120 chars) | no | "A refresh target must be a visualization occurrence of this dashboard." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — a target names no occurrence of this board |
| refresh | 409 | `dashboard.runtime.dependency_missing` | (as config) | no | (as config) | "This dashboard changed while it was open. Reload it and try again." | the author |
| refresh | 429 | `dashboard.refresh.saturated` | `retry_after_seconds`, `reason: busy` | yes | "This instance has no room for another refresh right now. Try again shortly." | "This dashboard couldn't be refreshed right now. Try again in a moment." | operator — room frees itself; retry after `Retry-After` (only this row and the two 429s above set the header) |
| refresh | 429 | `dashboard.refresh.saturated` | `+ reason: never_admissible`, `invocations`, `ceiling`, `key` | yes | "This dashboard needs <n> distinct executions per refresh, and this instance admits at most <c> (<key>). It is never admissible here until an operator raises that setting." | "This dashboard couldn't be refreshed right now. Try again in a moment." | operator — DO NOT retry; raise the named setting. The client offers no Retry on this one |
| abort | 400 | `dashboard.validation.body_invalid` | `path`, `reason: missing` | no | "The request's 'instance_id' is not acceptable." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — `instance_id` is required |
| abort | 404 | `dashboard.refresh.not_found` | `refresh_id` | no | "Refresh '<refresh_id>' not found." | "This dashboard couldn't be refreshed right now. Try again in a moment." | nothing — the refresh already ended, never started, or is another caller's |
| abort | 404 | `dashboard.not_found` | `id`, `version` | no | "The dashboard '<id>' has no version <version>." | "We couldn't find that dashboard." | host's team — the preview page named a version that no longer serves; re-open it from the list |


A failed parameter evaluation is not an HTTP error on `POST /runtime/parameters`: the answer is `200` with `valid: false` and each parameter's own error list — the client renders those inline. The 400 above is the route's BODY shape refusals (`intent`, `configuration_id`, `instance_id`, `selections`).
The refresh reads (`GET /refreshes`, `GET /refreshes/{id}`) answer only the 404s and the
pre-handler table above.

## Inside the stream — the failure frames

A refresh answers `200` and then SSE frames: `refresh_started`, `source_started`,
`source_completed`, `source_failed`, `visualization_status`, `visualization_data`, and
`refresh_completed` always last. The frames never carry a row, a selection or a SQL text: a
failure names a code. A relay never reads these (R13); the client and the host's hooks do.

| frame | payload | codes it can carry | closed? | fixed reason message |
| ---- | ---- | ---- | ---- | ---- |
| `source_failed` | `source`, `execution_id?`, `error{code, message}` | `pipeline.execution.timeout`, `pipeline.execution.aborted`, `pipeline.execution.instance_lost`, `dashboard.runtime.dependency_missing`, `dashboard.validation.source_not_read_only`, `dashboard.refresh.result_too_large` — plus the propagated code of the delegated read-only execution (the §13 execution, node and validation families; a bind failure is `pipeline.validation.<…>`) | OPEN — whatever the execution throws | "The source did not produce a result." (always this sentence; the code is the handle) |
| `visualization_status` `error` | `name`, `state`, `stage`, `reason{code, message}` | stage `source`: the source's code, `dashboard.validation.input_contract_mismatch`, `dashboard.validation.input_unbound`; stage `transform`: `dashboard.runtime.dependency_missing`, `pipeline.script.row_shape_mismatch` and the §13.18 script family (open — whatever the script evaluation throws); stage `budget`: `dashboard.refresh.result_too_large`; stage `timeout`: `pipeline.execution.timeout` | source and transform OPEN, budget and timeout closed | per stage: "A source this visualization reads failed (column '<column>')." / "The visualization's transform refused its input." / "The result was larger than this dashboard may hold." / "The visualization did not finish in time."; no reason matches → "The visualization could not be produced." |
| `refresh_completed` | `status: COMPLETED \| PARTIAL \| FAILED \| ABORTED \| TIMED_OUT`, `targets{name: {outcome, stage?, reason?}}` | — (per-target `outcome: ok \| no-data \| error \| abort` carries the stage/reason of `visualization_status`) | closed | — |

`state: abort` and `no-data` carry no reason. Two comment lines, not events: `: heartbeat` (the
keepalive — three missed arm the client's stall watchdog) and `: revoked` (the key lost its
authority; the stream is cut). A stream that ends WITHOUT `refresh_completed` is a transport
failure: content stays on the page, the client marks the refresh interrupted and offers Retry —
the frames already delivered are not replayed, and a retry is always a NEW refresh with a NEW
refresh id.

## The client's own codes

The client library (`/js/datapipelines-dashboard.js`) fails with `DashboardError{code, message,
details}` — the same shape as the server's. `host.*` codes pass through as-is. Every HTTP failure
is logged once to `host.log` as `{level, code, message, userMessage, retryAfterSeconds, status,
details}` (D11) and published to `onNotification`.

| code | when | what the person sees | retry offered |
| ---- | ---- | ---- | ---- |
| `transport.network` / `transport.stream` / `transport.disconnected` / `transport.stalled` | the fetch, the stream open, the connection, or three heartbeats with no bytes | "the server could not be reached" / "the connection to the refresh was lost" / the stall sentence | yes — content is retained |
| `transport.bad_answer` | a non-JSON or non-envelope error body — a hop is rewriting answers | "the server answered with an unreadable error" | no — fix the hop |
| `transport.failed` | a non-DashboardError failure (the fallback code) | the cause's text | case by case |
| `transport.status_429` | this instance refuses to run a refresh needing more executions than it admits (the client's own admission, never the server's envelope) | the admissions sentence | no — never admissible from this instance |
| `host.session_ended` | a 401 in browser mode | the sign-in ended notification (deduped once) | `instance.recover("retry")` after re-sign-in |
| `session.ended` | any request while suspended | "the session ended; recover before sending" | as above |
| `init.invalid` / `init.version_unsupported` | the host configuration is wrong — `details.member` names it (locale, timeZone, credentials, a doubled hook) — or the dashboard version is neither "released" nor a positive integer | the member sentence / the version sentence | no — fix the host config |
| `host.hook_failed` / `host.header_refused` | a host hook threw / asked for a forbidden header | warned once per hook per instance | no — fix the hook |
| `bootstrap.failed` | a bootstrap step failed without its own code | the step's text | fresh `init` on a clean container |
| `dashboard.disposed` / `actions.not_ready` / `actions.locked` / `parameters.invalid` / `session.ended` | the action gate's refusals, in order — `dashboard.disposed` is the client's own code, catalogued client-side in the platform's error catalog (HTTP `—`, #1156) | the gate's own sentence | no — the gate reopens by itself |
| `parameters.locked` / `parameters.superseded` / `parameters.lock_timeout` / `parameters.render_failed` / `parameters.failed` | an evaluation is pending / a late answer after its deadline / the lock timed out / the host's render failed / no code | each fixed sentence | superseded and locked need no action |
| `render.layout_timeout` / `render.timeout` / `render.failed` / `render.status_failed` | the host did not mount, the renderer did not acknowledge, or the render failed | the stage sentence | re-render follows the next refresh |
| `actions.invalid_scope` / `actions.unknown` / `actions.failed` / `actions.availability_failed` | scope not `all`/`targets` / unknown action / action failed | each fixed sentence | scope is fixed by the caller |
| `stream.revoked` | the `: revoked` comment arrived | "the session lost its authority to read this refresh" | no — the credential must be fixed |

The client marks 429/503 with `details.retryAfterSeconds` (from `Retry-After`, whole seconds or
an HTTP date) and treats 429 as retryable EXCEPT `dashboard.refresh.saturated` with
`reason: never_admissible` — that one never offers Retry (#771). A 409
`dashboard.runtime.configuration_stale` additionally sets `configurationStale` on the error.

## The relay's own codes

The reference relay answers with its own envelope when IT refuses — the same shape, `proxy.*`
codes, before or without the upstream ever being asked:

| status | code | when | who fixes |
| ---- | ---- | ---- | ---- |
| 404 | `proxy.not_found` (`reason: not_relayed \| query_string \| not_allowed`) | the path or method is outside the four routes, the id is not a UUID, or any query string is present | host's team — fix the caller |
| 401 | `proxy.unauthenticated` | `DASHBOARD_KEY` is not configured | operator |
| 413 | `proxy.body_too_large` (`limit_bytes`) | the body is over `RELAY_MAX_BODY_BYTES` | host's team (or raise the env cap) |
| 502 | `proxy.upstream_unreachable` / `proxy.upstream_invalid` | connect failed / the upstream answered a redirect (never followed) | operator |
| 504 | `proxy.upstream_timeout` | `RELAY_CONNECT_MS` or `RELAY_HEADERS_MS` exceeded | operator |
| 503 | `proxy.busy` (`Retry-After: 1`) | the relay's single-flight slot is taken | retry |
| 500 | `proxy.failed` | an unexpected relay fault | operator |

## What to do, by class

| class | decide from | the relay does | the client does | log (status, code, correlation id — never a text or a body) |
| ---- | ---- | ---- | ---- | ---- |
| the sign-in ended | 401 | pass the answer once, alert the operator | suspend the session, show the sign-in notification | 401, `auth.<…>`, id |
| not found or not permitted | 403/404 | pass it, never retry | keep the shell, mark the pane | the code, id |
| a limit | 429, 503 with `Retry-After` | never retry, pass it | wait `retryAfterSeconds`, then offer Retry (never on `never_admissible`) | the code, id, the seconds |
| the board is not servable | 409 `dependency_missing`/`configuration_stale`, a draft named by a key | pass it, page the host's team and the author | reload the configuration or show the author's card | the code, id |
| the request is wrong | 400, 413 | pass it, fix the page or the relay | show the person's text | the code, id |
| Datapipelines failed or is unreachable | 500, 502, 503, 504 | the host's own text and alert | the transport sentence + Retry | the code, id |

## Codes that cannot reach these callers

- The dashboard authoring families — `dashboard.validation.*` save-time codes beyond the runtime
  ones above, `dashboard.version.*`, `dashboard.release.*`, `dashboard.import.*`,
  `dashboard.authoring.*`, `dashboard.binding.*` — the runtime routes never author; they answer
  through the resolver only. `dashboard.key.kind_refused` reaches a runtime caller only as
  `version_is_session_only`; off-surface it is `endpoint.key_kind_refused`.
- The auth families beyond the key's 401s — `auth.login.*`, `auth.csrf.*`, `auth.role_required`,
  key-minting, promotion — those surfaces are the app's own, not the runtime's. `auth.session.*`
  reaches a runtime caller in browser mode; a relay's key never sessions.
- The mcp surface's own codes, and `docs_get` errors — different surfaces entirely.
- `pipeline.script.*` and the execution/node families reach a caller ONLY inside
  `source_failed`/`visualization_status` reason fields — never as an HTTP status on these routes
  (the delegated act runs without a second authorization event; a failure of the launch itself is
  the closed set in `source_failed` above).

## Both directions, held by tests

Forward: `DashboardErrorReferenceE2eTest` walks this page's tables against a running instance —
every row it names is provoked and its status, code, `details` members and both texts compared
against the table, with a marker-bearing board asserting no text ever carries a row, a selection
or a credential; rows it cannot stage name the sibling test that proves them. Backward:
`DashboardErrorReferenceCoverageTest` scans this page — every code the runtime's code, the
client's script and the example relay can produce has a row here or a place in the list above,
with the reason; a code added later without either fails by its name.
