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

What fills a `<…>` part: `<id>`, `<refresh_id>`, `<version>`, `<workspace>` — an id or name the CALLER sent;
`<METHOD>`, `<uri>` — the caller's own request line; `<path>` — the request's own field name;
`<limit>`, `<max>`, `<c>`, `<max_bytes>`, `<timeout_seconds>` — configured numbers; `<bytes>`, `<n>` — a size or count measured;
`<alg>` — the session token's own algorithm name (only a token signed with this instance's secret gets that far);
`<kind>`, `<name>`, `<key>`, `<window>` — a kind word, an object name an author or operator chose,
a setting key, the window's own name. The malformed-JSON message below also includes a bounded
parser diagnostic that may quote the caller's request body. Failure diagnostics exclude result
rows, selection values, credentials and driver messages. The marker-bearing board checks that
result and selection markers appear only in their typed data fields.

## Before the stream — any of the four routes first

Whatever the route (config GET, parameters POST, refresh POST, abort POST), these answer before
the handler judges anything:

| status | code | details members | Retry-After | message (as sent) | user_message (as sent) | who fixes |
| ---- | ---- | ---- | ---- | ---- | ---- | ---- |
| 503 | `configuration.unavailable` | — | no | "Managed configuration is unavailable on this server" | "Settings are temporarily unavailable on this server. Try again in a moment." | operator — this instance latched on a configuration history it must not go on with and refuses every request but its readiness probes, before the key is read; only a restart of a compatible build serves again (not provoked: a latch is permanent for the process and the walk shares its database) |
| 401 | `auth.api_key.missing` | — | no | "No credentials provided" | "You are not signed in. Sign in and try again." | operator — the relay's key is missing from its environment |
| 401 | `auth.api_key.invalid` | — | no | "API key not recognized or revoked" | "That key is not valid. An MCP key is created on the Keys page; an API key is created there too." | operator — rotate or re-mint the key |
| 401 | `auth.api_key.expired` | — | no | "API key past expiration" | "That key has expired. Create a new one on the Keys page." | operator |
| 401 | `auth.principal_deactivated` | — | no | "Account deactivated" | "This account has been deactivated. Contact an administrator." | operator — the key is valid; its owner's account is not (deactivation kills every credential within one liveness window); in browser mode the session's person is deactivated or no longer exists |
| 404 | `auth.key_workspace_inactive` | `workspace` | no | "The workspace '<name>' this key is pinned to is deactivated" | "This API key's workspace has been deactivated. Contact an administrator." | operator — the key's workspace was deactivated; a 404, not a 403, so the pinned workspace's state is not confirmed to a caller without it |
| 503 | `auth.secret_verification.unavailable` | — | no | "Secret verification is temporarily unavailable" | "Sign-in is temporarily unavailable on our side. Try again in a moment; if it keeps happening, contact an administrator." | operator — the native Argon2 check itself failed (#847: fail-closed like `rate_limit.unavailable`; nothing is known about the credential, so the client may retry with the same one) |
| 429 | `rate_limit.exceeded` | `limit`, `window`, `retry_after_seconds` | yes | "Per-user rate limit of <limit> requests per <window> exceeded." | "You're sending requests faster than we allow. Wait a moment and try again." | host's team — one key is one budget; pace or size it |
| 429 | `rate_limit.unavailable` | `retry_after_seconds` | yes | "The rate limiter could not evaluate this request and refused it." | "We couldn't check your request against our limits just now, so it wasn't run. Try again shortly." | operator — the limiter's own dependency is down (fail-closed by design, 083); the 429 is shared so a `rate_limit.*` back-off needs no change |
| 413 | `request.body_too_large` | `limit_bytes` | no | "Request body exceeded the <bytes>-byte cap; refused before any parser read it." | "That request is too large. Send less data and try again." | host's team |
| 403 | `endpoint.key_kind_refused` | `reason: dashboard_key_off_surface` | no | "A dashboard key may only call the runtime routes of the dashboards its folder bindings cover — a dashboard with no binding on any ancestor of its name is served to no one." | "This kind of API key can't be used here." | host's team — a `dashboard` key used off the runtime routes |
| 403 | `endpoint.key_kind_refused` | `reason: mcp_key_off_surface` | no | "An MCP key connects an MCP client to /mcp and nothing else; REST and the UI take a signed-in session." | "This kind of API key can't be used here." | operator — the relay holds an MCP key; mint a `dashboard` key |
| 403 | `endpoint.key_kind_refused` | `reason: endpoint_key_off_surface` | no | "An API key may only call the published endpoints it is bound to, and page the results of the executions it started, under those endpoints' paths." | "This kind of API key can't be used here." | operator — the relay holds a published-endpoint key; mint a `dashboard` key |
| 403 | `endpoint.key_kind_refused` | `reason: server_key_off_surface` | no | "A server key may only be presented as DP-Promotion-Key on the promotion routes of a receiving deployment." | "This kind of API key can't be used here." | operator — the relay holds a promotion server key; mint a `dashboard` key |
| 400 | `workspace.header_forbidden` | — | no | "DP-Workspace is not accepted on API-key requests; the key's workspace is pinned at issuance" | "API keys are pinned to one workspace. Remove the DP-Workspace header and try again." | host's team — the relay forwarded a `DP-Workspace` header; a key's workspace is fixed |
| 401 | `auth.session.invalid` | — | no | "Session JWT malformed or signature invalid" / "Session token has no expiry" / "Unexpected JWT algorithm: <alg>" / "Session subject is not a person" / "Session subject no longer exists" (not provoked: only a person deleted between two reads of one request) | "Your session is no longer valid. Please sign in again." | browser mode only — the session cookie does not verify, or names a key's identity instead of a person; sign in again |
| 401 | `auth.session.expired` | — | no | "Session JWT past its expiry" | "Your session has expired. Please sign in again." | browser mode only — sign in again |
| 401 | `auth.mfa_required` | — | no | "Session lacks valid MFA assurance claims" / "Session MFA assurance is no longer valid" | "Authenticator verification is required. Please sign in again." | browser mode only — the session carries no authenticator verification this instance accepts (none, or one older than a session may be), or the authenticator it was verified with is no longer the person's active one (for example after an assisted recovery); sign in again and complete the authenticator step |
| 503 | `auth.authorization_unavailable` | — | no | "Authorization authority is temporarily unavailable" | "Sign-in and authorization are temporarily unavailable on our side. Try again in a moment." | browser mode only — operator: the instance could not read the session's person or workspace from its own database, so nothing was decided and the session is kept; retry the same request (not provoked: the walk shares one database with every other suite, and this answer needs that database unreachable) |
| 403 | `auth.csrf.invalid` | `reason: missing \| mismatch` | no | "CSRF token missing or mismatched" | "Your page is out of date. Reload it and try again." | browser mode only — a session POST without the double-submit token; a key is never asked for one |
| 403 | `auth.password.change_required` | — | no | "Password change is required before any other operation" | "You must set a new password before continuing." | browser mode only — a password session whose person must set a new password first |
| 404 | `workspace.not_found` | `operation` | no | "No active workspace resolved for this principal" | "We couldn't find that workspace." | browser mode only — the person is a member of no active workspace |
| 404 | `workspace.not_found` | `workspace` | no | "Workspace '<workspace>' not found." | "We couldn't find that workspace." | browser mode only — the `DP-Workspace` switch names a workspace the person may not use (absent, foreign or deactivated: one answer) |
| 400 | `dashboard.validation.body_invalid` | `reason: malformed_json` | no | "Request body is not valid JSON: <parser text, at most 200 characters>" (the parser's own diagnostic — it may quote a fragment of the body; a relay may replace the message per D10) | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — the body is not JSON |
| 400 | `pipeline.execution.invalid_parameter_type` | `parameter` | no | "Parameter '<name>' is missing or not of the expected type." | "The pipeline run couldn't be completed." | host's team — the path id is not an id |
| 405 | `pipeline.execution.aborted` | `reason: method_not_allowed`, `allowed` | no | "<METHOD> is not supported on this endpoint." (the `Allow` header lists the verbs) | "That action isn't available on this address." | host's team — the verb is wrong; the stand-in code is deliberate (§13 has no 405 row) |
| 406 | `endpoint.not_acceptable` | `produces` | no | "This route cannot produce a representation the request's Accept header admits." | "This address can't answer in the format the request asked for." | host's team — fix the relay's `Accept` |
| 404 | `pipeline.execution.not_found` | `reason: endpoint_not_found` | no | "No endpoint serves <METHOD> <uri>." | "We couldn't find that address." | host's team — the path is none of the four routes (a misrouted relay or a typo in the path) |
| 500 | `pipeline.execution.aborted` | `reason: internal_error` | no | "Unexpected server error." | "Something went wrong on our side. Quote the correlation id when reporting this." | operator — the backstop for a fault no handler names; quote `correlation_id` (not provoked: an unexpected fault has no request that stages it) |

The unknown-path 404 above echoes the caller's own method and path — but the example relay never
reaches it: its own `proxy.not_found` refuses a misrouted call first. A 401 in browser mode ends the session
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
| parameters | 400 | `dashboard.validation.body_invalid` | `path: $ \| intent \| configuration_id \| instance_id \| selections`, `reason: missing \| wrong_type \| malformed \| too_large \| unknown_value` | no | "The request's '<path>' is not acceptable." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — the body is judged whole before anything is looked up |
| parameters | 409 | `dashboard.runtime.dependency_missing` | `dependency`, `name`, `reason: not_found \| not_released \| not_read_only` | no | (as config — the resolver runs before the parameters evaluation) | (as config) | (as config) |
| parameters | 409 | `dashboard.runtime.configuration_stale` | `configuration_id` | no | "This dashboard changed while it was open. Reload it and try again." | (same sentence) | the dashboard's author changed it — reload the configuration; the client also flags `configurationStale` |
| parameters | 404 | `dashboard.not_found` | `id` | no | "Dashboard '<id>' not found." | "We couldn't find that dashboard." | host's team |
| parameters | 403 | `dashboard.end_user.refused` | `reason: caller_may_not_send` | no | "This caller may not send DP-End-User-Id. A bound dashboard key or a session with dashboard.view_as may name an end user." | "The application showing this dashboard sent who is viewing it in a way this server refuses. Ask that application's team to check how it sends the viewer's id." | a bound `dashboard` key or a Datapipelines member session with `dashboard.view_as` may send the header; the caller is checked before the value, and other key kinds are refused by kind first |
| parameters | 400 | `dashboard.end_user.refused` | `reason: empty \| too_long \| bad_character \| repeated` | no | "The DP-End-User-Id header must be sent once, 1 to 256 visible ASCII characters (! to ~)." | "The application showing this dashboard sent who is viewing it in a way this server refuses. Ask that application's team to check how it sends the viewer's id." | host's team — the relay builds the id from its own sign-in record, once, in that form; the value is never echoed in a message or `details` |
| parameters | 400 | `dashboard.end_user.missing` | — | no | "This dashboard shows each person their own data. It shows data when it is opened in the application that embeds it." | "This dashboard shows each person their own data. It shows data when it is opened in the application that embeds it." | host's team — a dashboard that reads the end user was called with no `DP-End-User-Id`; or the dashboard was opened where no end user exists (the application's own page). Nothing is evaluated or started |
| parameters | 400 | `parameter.evaluate.unknown_parameter` | `unknown` (≤20 of the keys, each ≤64 characters), `count` | no | "selections names <n> key(s) that are no parameter of this set — send exactly the set's parameters." or, when a key is `end_user_id`, "selections names 'end_user_id', which is never a selection: only a dashboard's trusted header carries the end user's id." | "These parameter values couldn't be evaluated. The details say why." | host's team — the `unknown` member echoes the selection KEYS the caller sent (never their values); send exactly the set's parameters. A key named `end_user_id` is always refused, before the set is read and whether or not the dashboard pins one: the end user comes from the relay's header, never from a selection. That refusal carries the second message, and its details are exactly `unknown` = [end_user_id] and `count` = 1, even when other unknown keys were sent with it |
| parameters | 409 | `parameter.evaluate.end_user_required` | `reason: undecided` | no | "This set shows each person their own options. It is evaluated through a dashboard." (both reasons send this message; `details.reason` tells them apart) | "This set shows each person their own options. It is evaluated through a dashboard." | the dashboard's author — the set's pickers cannot be read to know whether they show each person their own options (a stored parameter carries the reserved name, or a pin no longer resolves); re-pin a set version that saves today. The header was judged first: a missing one is `dashboard.end_user.missing` |
| parameters | 413 | `parameter.evaluate.response_too_large` | `bytes`, `max_bytes` | no | "The evaluate response would be <bytes> bytes; the limit is <max_bytes> (datapipelines.parameters.max-evaluate-response-bytes) — lower the selectors' rows or the option caps." | "These parameter values couldn't be evaluated. The details say why." | the dashboard's author — the set's selectors answer more than the instance's response budget; lower their rows or option caps (or the operator raises the key). Nothing is truncated |
| parameters | 504 | `parameter.evaluate.timeout` | `timeout_seconds` | no | "The evaluate did not finish within <timeout_seconds> s (datapipelines.parameters.evaluate-timeout-seconds)." | "These parameter values couldn't be evaluated. The details say why." | operator or author — a selector outlived the evaluate deadline (not provoked: the deadline is reached only by a selector queue held past it, a race against the selector's own statement timeout, and the key is instance-wide) |
| refresh | 403 | `dashboard.key.kind_refused` | `reason: version_is_session_only` | no | (as config) | "This key can't be used here." | host's team |
| refresh | 429 | `rate_limit.exceeded` | `limit`, `window: concurrent_streams`, `scope: end_user` | no | "Per-end-user limit of <max> concurrent dashboard streams reached." | "Too many dashboards are loading for this person. Try again in a moment." | the viewer — this person already has `<max>` refreshes running, through this `dashboard` key or this "View as" session: show the text and let the person retry. Nobody else behind the key is refused. This 429 carries no `Retry-After` (see #1160) (not provoked: staging it needs a caller carrying an admitted `DP-End-User-Id`, which this walk never holds at its limit — `DashboardEndUserStreamCapE2eTest` provokes it) |
| refresh | 429 | `rate_limit.exceeded` | `limit`, `window: concurrent_streams`, `scope: key` | no | "Per-key limit of <max> concurrent dashboard streams reached." | "Too many dashboards are loading in this application. Try again in a moment." | host's team — the application is at capacity: every stream its `dashboard` key may hold for the people it names is open. Raise `datapipelines.sse.max-streams-per-dashboard-key` or add an instance (the limit is each instance's own). This 429 carries no `Retry-After` (see #1160) (not provoked: staging it needs a `dashboard` key, which this walk never holds — `DashboardEndUserStreamCapE2eTest` provokes it) |
| refresh | 429 | `rate_limit.exceeded` | `limit`, `window: concurrent_streams`, `scope: user` | no | "Per-user limit of <max> concurrent execution streams reached." | "You're sending requests faster than we allow. Wait a moment and try again." | host's team — close a stream first; this is the caller's own limit, for every request without `DP-End-User-Id` and for a "View as" session whose person is within theirs. This 429 carries no `Retry-After` (see #1160) |
| refresh | 400 | `dashboard.validation.body_invalid` | `path: refresh_id`, `reason: missing \| wrong_type \| malformed \| reused` | no | "The request's 'refresh_id' is not acceptable." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — a refresh id is single-use even for a failed start; mint a new one |
| refresh | 404 | `dashboard.not_found` | `id` | no | "Dashboard '<id>' not found." | "We couldn't find that dashboard." | host's team |
| refresh | 403 | `dashboard.end_user.refused` | `reason: caller_may_not_send` | no | "This caller may not send DP-End-User-Id. A bound dashboard key or a session with dashboard.view_as may name an end user." | "The application showing this dashboard sent who is viewing it in a way this server refuses. Ask that application's team to check how it sends the viewer's id." | a bound `dashboard` key or a Datapipelines member session with `dashboard.view_as` may send the header; the caller is checked before the value, and other key kinds are refused by kind first |
| refresh | 400 | `dashboard.end_user.refused` | `reason: empty \| too_long \| bad_character \| repeated` | no | "The DP-End-User-Id header must be sent once, 1 to 256 visible ASCII characters (! to ~)." | "The application showing this dashboard sent who is viewing it in a way this server refuses. Ask that application's team to check how it sends the viewer's id." | host's team — the relay builds the id from its own sign-in record, once, in that form; the value is never echoed in a message or `details` |
| refresh | 400 | `dashboard.end_user.missing` | — | no | "This dashboard shows each person their own data. It shows data when it is opened in the application that embeds it." | "This dashboard shows each person their own data. It shows data when it is opened in the application that embeds it." | host's team — a dashboard that reads the end user was called with no `DP-End-User-Id`; or the dashboard was opened where no end user exists (the application's own page). Nothing is evaluated or started |
| refresh | 409 | `dashboard.runtime.configuration_stale` | `configuration_id` | no | (as parameters) | (same sentence) | reload |
| refresh | 400 | `dashboard.validation.body_invalid` | `path: selections`, `reason: selections_invalid`, `parameters` (≤20 names) | no | "The selections are not valid for this dashboard's parameters." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — re-fetch the parameter state and re-validate |
| refresh | 400 | `parameter.evaluate.unknown_parameter` | `unknown` (≤20 of the keys, each ≤64 characters), `count` | no | (as parameters) | (as parameters) | host's team — a refresh evaluates its selections first; the same refusal as the parameters route |
| refresh | 409 | `parameter.evaluate.end_user_required` | `reason: undecided` | no | (as parameters) | (as parameters) | the dashboard's author — a refresh evaluates its selections first; the same refusal as the parameters route, before any source starts |
| refresh | 413 | `parameter.evaluate.response_too_large` | `bytes`, `max_bytes` | no | "The evaluate response would be <bytes> bytes; the limit is <max_bytes> (datapipelines.parameters.max-evaluate-response-bytes) — lower the selectors' rows or the option caps." | "These parameter values couldn't be evaluated. The details say why." | the author — a refresh evaluates the selections first; same budget as the parameters route |
| refresh | 504 | `parameter.evaluate.timeout` | `timeout_seconds` | no | "The evaluate did not finish within <timeout_seconds> s (datapipelines.parameters.evaluate-timeout-seconds)." | "These parameter values couldn't be evaluated. The details say why." | operator or author (not provoked: as the parameters row) |
| refresh | 400 | `dashboard.validation.body_invalid` | `path: $ \| parameter_revision \| scope \| selections \| configuration_id \| instance_id \| targets`, `reason: missing \| wrong_type \| malformed \| too_large \| unknown_value \| unexpected` | no | "The request's '<path>' is not acceptable." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — the body is judged whole, field by field in this order, before anything is looked up; `targets` must be empty when `scope` is `all` (`$` — the body is not an object) |
| refresh | 400 | `dashboard.validation.empty_targets` | `field: targets` | no | "A refresh with scope 'targets' must name at least one visualization." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team |
| refresh | 400 | `dashboard.validation.target_not_visualization` | `field: targets`, `name` (≤120 chars) | no | "A refresh target must be a visualization occurrence of this dashboard." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — a target names no occurrence of this board |
| refresh | 409 | `dashboard.runtime.dependency_missing` | (as config) | no | (as config) | "This dashboard changed while it was open. Reload it and try again." | the author |
| refresh | 429 | `dashboard.refresh.saturated` | `retry_after_seconds`, `reason: busy` | yes | "This instance has no room for another refresh right now. Try again shortly." | "This dashboard couldn't be refreshed right now. Try again in a moment." | operator — room frees itself; retry after `Retry-After` (only the two saturated rows and Table A's two 429s set the header) |
| refresh | 429 | `dashboard.refresh.saturated` | `retry_after_seconds`, `reason: never_admissible`, `invocations`, `ceiling`, `key` | yes | "This dashboard needs <n> distinct executions per refresh, and this instance admits at most <c> (<key>). It is never admissible here until an operator raises that setting." | "This dashboard couldn't be refreshed right now. Try again in a moment." | operator — DO NOT retry; raise the named setting. The client offers no Retry on this one |
| abort | 400 | `dashboard.validation.body_invalid` | `path: $ \| instance_id`, `reason: missing \| wrong_type \| malformed` | no | "The request's '<path>' is not acceptable." | "This dashboard isn't valid yet. Every problem is listed with the field it concerns." | host's team — `instance_id` is required |
| abort | 404 | `dashboard.refresh.not_found` | `refresh_id` | no | "Refresh '<refresh_id>' not found." | "This dashboard couldn't be refreshed right now. Try again in a moment." | nothing — the refresh already ended, never started, or is another caller's |
| abort | 404 | `dashboard.not_found` | `id`, `version` | no | "The dashboard '<id>' has no version <version>." | "We couldn't find that dashboard." | host's team — the preview page named a version that no longer serves; re-open it from the list |


A parameter that fails to evaluate is not an HTTP error on `POST /runtime/parameters`: the answer is `200` with `valid: false` and each parameter's own `state.errors` — the client renders those inline (the table below). Only the WHOLE evaluation fails as HTTP: the unknown-key 400, the undecided 409, the 413 and the 504 rows above. The 400 above is the route's BODY shape refusals (`intent`, `configuration_id`, `instance_id`, `selections`).
The refresh reads (`GET /refreshes`, `GET /refreshes/{id}`) answer only the 404s and the
pre-handler table above.

## First-party end-user search

This session route requires `dashboard.view_as` and the CSRF token. A successful response
carries `Cache-Control: no-store` and the choices and truncation flag.

| status | code | details members | Retry-After | message (as sent) | user_message (as sent) |
|---|---|---|---|---|---|
| 400 | `dashboard.end_user_lookup.invalid_request` | `field: search \| version` | no | "Check the search text or dashboard version." | "Check the search text or dashboard version." |
| 409 | `dashboard.end_user_lookup.absent` | — | no | "This dashboard version has no end-user lookup." | "This dashboard version has no end-user lookup." |
| 409 | `dashboard.end_user_lookup.dependency_unavailable` | — | no | "A dependency of this lookup is unavailable." | "A dependency of this lookup is unavailable." |
| 409 | `dashboard.end_user_lookup.invalid_row` | `reason: columns \| type \| value \| label \| duplicate` | no | "The lookup returned an invalid result." | "The lookup returned an invalid result." |
| 504 | `dashboard.end_user_lookup.timeout` | — | no | "The lookup timed out." | "The lookup timed out." |
| 429 | `dashboard.end_user_lookup.saturated` | — | 1 second | "The lookup is busy. Try again shortly." | "The lookup is busy. Try again shortly." |
| 502 | `dashboard.end_user_lookup.query_failed` | — | no | "The lookup query could not be completed." | "The lookup query could not be completed." |

## Inline errors — a parameter's own `state.errors`

Through a `dashboard` key (the relay), each inline error carries exactly three members: `code`; `message`, a fixed
sentence chosen by the code; and `details`, holding only `reason` when its word is one of `no_options`, `no_default`,
`no_row`, `min`, `max`, `min_length`, `max_length`, `pattern`, `precision`, `scale`, `columns` or `timeout`. Nothing
else crosses: no driver text, no datasource name, no bound value (the end user's id included). A signed-in page
receives the engine's error as it is, with one exception: when the evaluation carries an end user's id, a failed
picker's technical detail (the driver's text) is withheld from every answer, keyed or signed in, and only the code and
the fixed sentence remain. A set's members read the engine's own message and details by evaluating the set themselves
only for a set that does not read the end user: an identity-dependent set is never evaluated alone, a member included
(the 409 `parameter.evaluate.end_user_required` above). The set's evaluation history keeps each failed picker's code and
`reason`, never a value or the driver's text.

| code | details members | message (as sent through a dashboard key) | who fixes |
| ---- | ---- | ---- | ---- |
| `parameter.evaluate.required_missing` | `reason` when allowlisted | "Choose a value to continue." | the person — choose a value |
| `parameter.evaluate.invalid_value_type` | `reason` when allowlisted | "This value isn't accepted here." | the person — the value is not of the parameter's type |
| `parameter.evaluate.constraint_violation` | `reason: min \| max \| min_length \| max_length \| pattern \| precision \| scale` | "This value isn't accepted here." | the person — the value breaks one of the parameter's rules |
| `parameter.evaluate.too_many_values` | — | "Too many values are selected." | the person — select fewer (a multi-value picker over `datapipelines.parameters.max-multi-bind-values`) |
| `parameter.evaluate.selectors_saturated` | — | "These choices are busy right now. Try again in a moment." | the operator — the instance's selector queue was full; the person retries |
| `pipeline.execution.datasource_unreachable` | — | "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team." (not provoked: the walk's one datasource stays reachable; the projection of this code is checked where it is built) | the operator — the picker's datasource could not be reached |
| `datasource.not_found` | — | "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team." | the operator — the picker's datasource is no longer visible from the dashboard's workspace (its grant was withdrawn, or it was deleted, after the set saved) |
| `pipeline.node.query_execution_failed` | `reason` when allowlisted | "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team." | the dashboard's author — the picker's query failed in the database (or is not one read-only statement); its members read the cause on the set's own evaluate |
| `pipeline.node.query_timeout` | `reason: timeout` | "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team." (not provoked: no walk query is held past its timeout; the projection is checked where it is built) | the dashboard's author or the operator — the picker's query ran past its timeout |
| `datasource.table_forbidden` | — | "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team." (not provoked: the walk's datasource account reads every table; the projection is checked where it is built) | the operator — the datasource's account may not read a table the picker's query names |
| `pipeline.node.sql_parameter_missing` | — | "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team." (not provoked: a request supplies every name a saved query binds — the end user's id included, or the dashboard refuses first; the selector translation's refusal is checked where it is built) | the dashboard's author — the query binds a name the evaluation does not supply |
| `parameter.evaluate.too_many_binds` | — | "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team." (not provoked: the walk's queries bind few values; the translation's refusal is checked where it is built) | the dashboard's author — the query binds more values than the datasource accepts |
| `pipeline.node.template_render_failed`, `pipeline.node.template_not_found` | — | "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team." (not provoked: the walk's templates render; the runner's refusal is checked where it is built) | the dashboard's author — the picker's template could not be rendered |
| `parameter.evaluate.selector_rows_invalid`, `parameter.evaluate.selector_value_type_mismatch`, `parameter.evaluate.too_many_options`, `parameter.evaluate.input_source_multiple_rows` | `reason` when allowlisted | "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team." (not provoked: the walk's pickers return well-formed rows; the row reader's refusals are checked where they are built) | the dashboard's author — the picker's rows are not the picker's columns, type or size |
| every other code a failed picker reports | `reason` when allowlisted | "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team." (not provoked: only a defect raises a code outside the rows above — the selector lease's own refusal inside a metadata transaction — and no request can stage one) | the operator — report it with the request's correlation id |

Every closed code an evaluation writes into `state.errors` has its row above, even where rows share the last row's
sentence; the last row is kept for codes no row names. The client renders the sentence, never only a code; an error
that arrives with no sentence shows the last row's words.

A picker that reads the end user's id on an H2 datasource (#1135) reports `pipeline.node.query_execution_failed`
without running its statement: H2 never receives the id. A signed-in page reads `details.reason`
`end_user_unsupported` beside the withheld technical detail (the evaluation carries the id); through a dashboard key the
row above applies unchanged (the fixed sentence, and no `reason`, since the word is not allowlisted). Its siblings keep their options, and a refresh is refused
`dashboard.validation.body_invalid` (`selections_invalid`) before any source starts. Who fixes: the dashboard's author,
by moving the picker to a supported datasource in a new set version and re-pinning the dashboard.

## Inside the stream — the failure frames

A refresh answers `200` and then SSE frames: `refresh_started`, `source_started`,
`source_completed`, `source_failed`, `visualization_status`, `visualization_data`, and
`refresh_completed` as the terminal event. Failure diagnostics name codes and omit result rows,
selection values and SQL text. The `bindings` member of `visualization_data` can carry authorized
result values, including values derived from the current selection. The relay passes the stream
through (R13). The client and the host's hooks read the events.

| frame | payload | codes it can carry | closed? | fixed reason message |
| ---- | ---- | ---- | ---- | ---- |
| `source_failed` | `refresh_id`, `source`, `execution_id?` (not provoked: absent when the delegated start refuses before an execution is recorded — the three refusals below; every source the walk starts is recorded), `error{code, message}` | `pipeline.execution.timeout`, `pipeline.execution.aborted` (not provoked every run: an abort cancels the execution and the refresh's own work at once; the frame goes out only when the execution's end arrives first), `pipeline.execution.instance_lost` (not provoked: the execution record could not be written; the walk's metadata database stays up), `dashboard.runtime.dependency_missing` (not provoked: the source's pipeline version stops being eligible between the refresh's own check and the start, a race), `dashboard.validation.source_not_read_only` (not provoked: a source turned writing between the refresh's own check and the start; the configuration refuses a writing board before any stream), `dashboard.refresh.result_too_large` — plus the propagated code of the delegated read-only execution (the §13 execution, node and validation families; a bind failure is `pipeline.validation.<…>`) | OPEN — whatever the execution throws | "The source did not produce a result." (always this sentence; the code is the handle) |
| `visualization_status` `error` | `refresh_id`, `name`, `type`, `state`, `stage`, `reason{code, message}` | stage `source`: the source's code, `dashboard.validation.input_contract_mismatch`, `dashboard.validation.input_unbound` (not provoked: no input, or several with no transform, which the validator refuses at save); stage `transform`: `dashboard.runtime.dependency_missing` (not provoked: the transform's template stops being released between the refresh's own check and the evaluation, a race), `pipeline.script.row_shape_mismatch` (not provoked: an output that is not a table, which the binding rules make unreachable for a saved visualization), `template.contract_invalid` (a pinned template with no script contract) and the §13.18 script family (open — whatever the script evaluation throws); stage `budget`: `dashboard.refresh.result_too_large`; stage `timeout`: `pipeline.execution.timeout`; stage `abort`: `pipeline.execution.aborted` (not provoked: the harness stages neither executor-initiated cancellation nor a refresh abort that becomes visible after the error status frame. In the latter case, the refresh can end `ABORTED` with target outcome `abort` in `refresh_completed`) | source and transform OPEN, budget, timeout and abort closed | stage `source`: "A source this visualization reads failed." / "A source this visualization reads failed (column '<column>')."; stage `transform`: "The visualization's transform refused its input."; stage `budget`: "The result was larger than this dashboard may hold."; stage `timeout`: "The visualization did not finish in time."; stage `abort` (the execution ended aborted) and any stage without a dedicated message: "The visualization could not be produced." (not provoked: as the abort stage's code) |
| `refresh_completed` | `refresh_id`, `status: COMPLETED \| PARTIAL \| FAILED \| ABORTED \| TIMED_OUT`, `targets{<target>{outcome: ok, rows, bytes}}`, `targets{<target>{outcome: error, stage, reason{code}}}`, `targets{<target>{outcome: no-data}}`, `targets{<target>{outcome: abort}}` (one span per outcome: a target carries exactly the members of its own outcome) | — (an error target names its stage and its code, with no message: the stage and code that target's `visualization_status` `error` frame carried in the same refresh; an ok target its rows and bytes; no-data and abort the outcome alone) | closed | — |

`state: abort` and `no-data` carry no reason. Two comment lines, not events: `: heartbeat` (the
keepalive — three missed arm the client's stall watchdog) and `: revoked` (the key lost its
authority; the stream is cut). A stream that ends WITHOUT `refresh_completed` is a transport
failure: content stays on the page, the client marks the refresh interrupted and offers Retry —
the frames already delivered are not replayed, and a retry is always a NEW refresh with a NEW
refresh id.

## The client's own codes

The client library (`/js/datapipelines-dashboard.js`) fails with `DashboardError{code, message,
details}`. For an HTTP refusal, it keeps the server's details under `details.server` and the person's text
in `userMessage`. `host.*` codes pass through as-is. Every HTTP failure is logged once to
`host.log` as `{level, code, message, userMessage, retryAfterSeconds, status, details}` (D11).

| code | when | what the person sees | retry offered |
| ---- | ---- | ---- | ---- |
| `transport.network` / `transport.stream` / `transport.disconnected` / `transport.stalled` | the fetch, the stream open, the connection, or three heartbeats with no bytes | "the server could not be reached" / "the connection to the refresh was lost" / the stall sentence | yes — content is retained |
| `transport.bad_answer` | a non-JSON or non-envelope error body — a hop is rewriting answers | "the server answered with an unreadable error" | no — fix the hop |
| `transport.failed` | a non-DashboardError failure (the fallback code) | the cause's text | case by case |
| `transport.status_429` | fallback when a never-admissible refresh refusal reaches the interruption handler without a code | the admissions sentence | no — never admissible from this instance |
| `host.session_ended` | a 401 in browser mode | the sign-in ended notification (deduped once) | `instance.recover("retry")` after re-sign-in |
| `session.ended` | any request while suspended | "the session ended; recover before sending" | as above |
| `init.invalid` / `init.version_unsupported` | the host configuration is wrong — `details.member` names it (locale, timeZone, credentials, a doubled hook) — or the dashboard version is neither "released" nor a positive integer | the member sentence / the version sentence | no — fix the host config |
| `host.hook_failed` / `host.header_refused` | a host hook threw / asked for a forbidden header | warned once per hook per instance | no — fix the hook |
| `bootstrap.failed` | a bootstrap step failed without its own code | the step's text | fresh `init` on a clean container |
| `dashboard.disposed` / `session.ended` / `actions.locked` / `actions.not_ready` / `parameters.invalid` | the action gate's refusals, in order — `dashboard.disposed` is the client's own code, catalogued client-side in the platform's error catalog (HTTP `—`, #1156) | the gate's own sentence | the action stays blocked until its gate permits it |
| `parameters.locked` / `parameters.superseded` / `parameters.lock_timeout` / `parameters.render_failed` / `parameters.failed` | an evaluation is pending / a late answer after its deadline / the lock timed out / the host's render failed / no code | each fixed sentence | superseded and locked need no action |
| `render.layout_timeout` / `render.timeout` / `render.failed` / `render.status_failed` | the host did not mount, the renderer did not acknowledge, or the render failed | the stage sentence | re-render follows the next refresh |
| `actions.invalid_scope` / `actions.unknown` / `actions.failed` / `actions.availability_failed` | scope not `all`/`targets` / unknown action / action failed | each fixed sentence | scope is fixed by the caller |
| `stream.revoked` | the `: revoked` comment arrived | "the session lost its authority to read this refresh" | yes — content is retained |

On 429 and 503 the client sets `details.retryAfterSeconds` when it can parse `Retry-After` as
whole seconds or an HTTP date. It marks valid error envelopes at status 429 or 500 and above
as retryable, except when the server details say `reason: never_admissible`. That refresh
refusal has no Retry offer (#771). A 409
`dashboard.runtime.configuration_stale` additionally sets `configurationStale` on the error.

## The relay's own codes

The reference relay emits `proxy.*` errors in the envelope `{error: {code, message, details}}`.
Some refusals occur before forwarding, and others report an upstream failure.

| status | code | when | who fixes |
| ---- | ---- | ---- | ---- |
| 404 | `proxy.not_found` (`reason: not_relayed \| query_string \| not_allowed`) | the route or UUID is invalid, a query string is present, or the dashboard falls outside the relay's allowlist | host's team — correct the request or the allowlist |
| 401 | `proxy.unauthenticated` | the relay's sign-in check has no caller | the caller signs in through the host |
| 413 | `proxy.body_too_large` | the body is over `RELAY_MAX_BODY_BYTES` | host's team (or raise the env cap) |
| 502 | `proxy.upstream_unreachable` / `proxy.upstream_invalid` | the connection failed or exceeded `RELAY_CONNECT_MS` / the upstream answered a redirect the relay does not follow | operator |
| 504 | `proxy.upstream_timeout` | `RELAY_HEADERS_MS` or the non-stream `RELAY_ANSWER_MS` deadline expired before response headers were sent | operator |
| 503 | `proxy.busy` (`Retry-After: 1`) | the relay is already serving `RELAY_MAX_STREAMS` refresh streams | retry |
| 500 | `proxy.failed` | an unexpected relay fault | operator |

## What to do, by class

| class | decide from | the relay does | the client does | log (status, code, correlation id — never a text or a body) |
| ---- | ---- | ---- | ---- | ---- |
| the sign-in ended | 401 | pass the answer once, alert the operator | in browser mode, suspend the session and show the sign-in notification | 401, `auth.<…>`, id |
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
- `auth.role_required` and `auth.key_issuer_role_lost`: every member role and the `dashboard` key
  role hold `dashboard.execute`, and every other key kind is refused by kind first.
  `auth.permission.undeclared`: the four routes declare their permission (a build guard holds it).
- Sign-in, key minting and promotion codes (`auth.login.*`, `auth.api_key.expiry_invalid`,
  `auth.key_name_taken`, `auth.promotion.key_invalid`) — the app's own surfaces, not these routes.
- The mcp surface's own codes, and `docs_get` errors — different surfaces entirely.
- Failures from delegated script, execution and node work are reported in the refresh stream
  after the HTTP response opens. See `source_failed`, `visualization_status` and the error outcomes
  of `refresh_completed`. The pre-handler table lists HTTP refusals that reuse execution codes.
- `workspace.membership_required`: a principal with no workspace is refused first, by the
  permission check, as the `workspace.not_found` row above — before any handler asks.
- The other route families' malformed-body codes (`template.*`, `datasource.*`, `endpoint.*`,
  `visualization.*`, `parameter.validation.*`) and the screenshot upload cap
  (`visualization.test.screenshot_too_large`): the same filter and advice answer them only under
  their own route prefixes; these four routes get `dashboard.validation.body_invalid` and
  `request.body_too_large`.
- `parameter.validation.name_reserved` for the name `end_user_id`: a set's save, import, release and restore refuse
  it — authoring, never these routes. A stored set that still carries it is the undecided 409 above.
- `parameter.validation.end_user_unsupported` (400) for a picker that reads the end user's id, or cannot be read, on an
  H2 datasource: a set's create, update, import, release and restore refuse it — authoring, never these routes.
  A stored one is the `query_execution_failed` picker error above.

## Both directions, held by tests

Forward: `DashboardErrorReferenceE2eTest` walks the Datapipelines HTTP and stream tables against
a running instance. It compares each observed HTTP refusal's status, code, `details` members,
`Retry-After` and both texts with its own row, and compares observed failure frames with the stream
table, and each inline error a `dashboard` key observes with its row of the inline-errors table. A marker-bearing
board checks for data and credential disclosure outside the intended fields.
The tables explain which cases the walk cannot reliably stage. At least four HTTP rows in five
must be provoked.
Backward: `DashboardErrorReferenceCoverageTest` derives the codes the routes' filters, entry
point, interceptors, handlers and stream code can produce from their own call sites, plus the
client's script and the example relay — each has a row here or a reason in the list above; a
code added later without either fails by its name. The inline producers (the evaluator, the
selector runner and the selector's row reader) are read the same way: each closed code they write
into `state.errors` names its row in the inline-errors table.

## Dashboard test tools

The search tool uses the seven lookup codes above. The test tool returns an invalid definition with the
validation paths and codes. A valid test can return a failed picker or card with its own code and the request's
correlation ID. An absent required identity returns `dashboard.end_user.missing`. A malformed id returns
`dashboard.end_user.refused`. A selection refusal preserves the runtime error, including
`parameter.evaluate.unknown_parameter` when the selection names `end_user_id`. Capacity refusal returns
`dashboard.refresh.saturated` with the runtime's reason and limit details.

Until the definition has a validation verdict, cancellation returns `pipeline.execution.aborted` and expiry
returns `pipeline.execution.timeout`. After a valid verdict, a stopped test answers with its summary and marks
unfinished items cancelled or timed out. When cleanup is pending, the server still holds capacity for workers
that are exiting.
