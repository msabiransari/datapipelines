---
area: dashboards
layer: reference
purpose: Building a dashboard whose rows depend on the person viewing it in the embedding application — the end user's id, the reserved pipeline parameter end_user_id, the query that checks access, the two refusals, testing, and what it does not hide.
---

# A dashboard that shows each person their own data

## 1. What the end user's id is

The *end user* is the person signed in to the application that embeds a dashboard. An end user is never a
Datapipelines member, and "user id" here always means a member or a key, so this page never calls the end user's id
a user id. The embedding application's backend relay takes the person from its own sign-in record and sends their id
with every request as the header `DP-End-User-Id`; Datapipelines gives it to every pipeline of the dashboard that
declares the parameter `end_user_id`. The browser cannot set it, a dashboard cannot bind it, and a selection cannot
fill it. Datapipelines never fills it from its own sign-in.

## 2. Decide first: do this dashboard's rows depend on the person?

Ask before you design. If every person allowed to open the dashboard may see the same rows, declare nothing: the
relay's choice of who may open the dashboard is enough. If the rows must differ per person — a parent sees their own
children, a manager their own regions — every pipeline whose rows depend on the person declares `end_user_id` and
checks access in its own query. One pipeline that forgets to is a leak.

## 3. Agree on the exact string

The id is opaque text, 1 to 256 visible ASCII characters. Agree with the embedding application's team on exactly what
their backend sends (for example "the account's numeric id, as decimal text"), and write that sentence into the
dashboard's `description` so the next author reads it. Send an id, never a name or an email address (section 7).

## 4. The pipeline

Declare the parameter exactly like this; any other shape is refused at save with
`pipeline.validation.end_user_parameter_shape` (`details.reason` `type`, `not_required` or `cardinality`):

```json
"parameters": {
  "end_user_id": { "type": "STRING", "required": true, "constraints": { "pattern": "^[0-9]{1,18}$" } },
  "region": { "type": "STRING", "required": true }
}
```

`constraints` are allowed and recommended: a value that breaks the pattern fails before any SQL runs, and the
failure names the parameter and the rule, never the value. Write the pattern for the string you agreed: `^[0-9]{1,18}$`
for a decimal account id, `^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$` for a UUID in lower case.
Every other parameter keeps its own type: a picked id from a `BIGINT` column is `BIGINTEGER` (`INTEGER` holds only
32-bit values); `pipelines-schema` lists the types. The query joins the person's selection to what that end
user may see, and returns no rows otherwise:

```sql
SELECT o.region, o.order_date, o.amount
FROM orders o
JOIN region_access a ON a.region = o.region
WHERE a.account_id = CAST(:end_user_id AS BIGINT)
  AND o.region = :region
ORDER BY o.order_date
```

This join returns each order once only when `region_access` holds each pair (the account, the region) once. If the
same pair is stored twice, every order comes back twice. When you do not know that each pair is stored once, check
that the pair exists instead: an existence check returns each order once, however many times the pair is stored.

```sql
SELECT o.region, o.order_date, o.amount
FROM orders o
WHERE o.region = :region
  AND EXISTS (SELECT 1 FROM region_access a WHERE a.region = o.region AND a.account_id = CAST(:end_user_id AS BIGINT))
ORDER BY o.order_date
```

The id always arrives as text: convert it to the column's type in the query (`CAST(:end_user_id AS BIGINT)` above;
the pattern guarantees the conversion succeeds), or compare a text column directly. Bind it with `:end_user_id`,
never by building a string.

The standing rule: A value chosen in a browser is a request, never proof. When rows depend on the person, the query checks the request against a value the host's backend sets and returns no rows otherwise.

## 5. What the dashboard does with it

Nothing: there is no binding to write. Every source whose pinned pipeline release declares `end_user_id` receives the
id, after every binding and override. A dashboard that binds `end_user_id` in a source's `parameters`, or overrides
it in `outgoing_overrides`, is refused at save (`dashboard.validation.body_invalid`, reason `end_user_bound` or
`end_user_overridden`); a required `end_user_id` is never reported unbound. `dashboards_validate` answers
`reads_end_user: true` for such a dashboard.

On the runtime routes, two refusals belong to it:

- `dashboard.end_user.missing` (400): the dashboard reads the end user and no `DP-End-User-Id` came — the relay sends
  none, or the dashboard was opened on Datapipelines' own page, where no end user exists. Nothing runs with an empty
  value. The application's page shows: "This dashboard shows each person their own data. It shows data when it is
  opened in the application that embeds it."
- `dashboard.end_user.refused`: 403 `caller_may_not_send` when a session without `dashboard.view_as` sends the header.
  A bound dashboard key or a session with that permission may send it on parameters and refresh. Other key kinds
  are refused before the header is checked, with 403 `endpoint.key_kind_refused`. Invalid header values get 400
  `empty`, `too_long`, `bad_character` or `repeated` for a malformed value.

The full rows are in `dashboards-errors`; how the relay builds the header is `dashboards-relay` (rule R7).

## 6. Testing the pipeline

Run the draft with `pipelines_execute` before you release it, with at least these three calls:

1. `{"end_user_id": "1001", "region": "north"}` — an id that may see `north`: its rows.
2. `{"end_user_id": "1002", "region": "south"}` — another id with its own region: only its rows.
3. `{"end_user_id": "1002", "region": "north"}` — an id asking for another's selection: zero rows.

The third is the one that proves the check. A query that answers it with rows is not ready, whatever the first two say.

## 7. What it does not hide

- **Members.** A workspace member who may execute a pipeline may run a released pipeline directly with any value of
  `end_user_id`. The end user's id protects end users from each other through a relay; it does not hide a
  workspace's data from its own members.
- **An API endpoint.** An endpoint over a pipeline that declares `end_user_id` takes it as an ordinary parameter from
  the host's backend. There is no header on that surface; the host's backend is the one that must set it.
- **What is recorded.** The id travels to each execution as the pipeline's parameter and is stored there like any
  parameter. That includes the parameter list of the execution's own `execution_started` event, kept with its event
  history and replayed to whoever reads that execution's events. A member who may read that execution can read
  both; nobody else can. The refresh record gains nothing. Datapipelines' own logs, traces, events and authorized
  records may contain the id — a query's trace can show it as the bound value of its parameter. Nothing the platform
  adds to the dashboard's stream carries it — but a column your query projects carries whatever you select. Do not
  select `end_user_id` into a result unless the dashboard must show it.
- **A failed run.** A run that received the end user's id, and every run it starts, keeps its error code and no
  database or engine text, which could quote the id. To see why it failed, run the pipeline yourself with
  `pipelines_execute` and an `end_user_id` value of your own (§6): that run's error carries the full text.
- **What you compute from it is yours.** A result column that projects the id, or a node output that copies it, is
  recorded as your pipeline wrote it, readable by the members who may read that execution's parameters.

## 8. Pickers whose options depend on the person

A picker of the dashboard's parameter set may list only the person's own choices — a parent picks among their own
children. Its query binds `:end_user_id`, exactly as a pipeline does; the set declares no parameter of that name (the
name is reserved in a set, `parameter.validation.name_reserved`). The full rules are `parameters`, section "A picker
that depends on the person"; what changes for the dashboard:

- The dashboard reads the end user as soon as one picker's query binds `:end_user_id`, even when no pipeline declares
  it: `dashboards_validate` answers `reads_end_user: true`, and the two refusals of section 5 apply.
- Bind it, never interpolate it and never test it in a conditional: both are refused at the set's save, in the picker's
  template and in every library it imports. The value is opaque text: compare the id column's canonical text form with
  it (`WHERE CAST(parent_id AS VARCHAR) = :end_user_id` for a numeric account id sent as decimal text, the same for a
  UUID sent in its canonical lower-case, hyphenated form), never convert the id itself — an id of another form then
  finds no row instead of failing the picker. `parameters` carries a complete numeric and a complete UUID picker query.
  Agree on that form first (section 3).
- A picker still offers only choices; the pipelines check access themselves (section 4). A selection outside the
  person's options is dropped, but a hand-written request can still send any value to a pipeline's bound parameter.
- Such a set is evaluated through a dashboard only: its own evaluate and `parameter_sets_evaluate` refuse it
  (`parameter.evaluate.end_user_required`, 409). Test it through a relay, or test its query alone with `sql_probe` and
  a value of your own.
- An embedded dashboard's picker error shows a fixed sentence and its code, never the database's text.
- Never on H2: a picker whose query reads the end user's id is unsupported on every H2 datasource, whatever its URL
  settings (H2 writes its own driver trace, which can quote a bound value). The set's create, update, release, restore
  and import refuse it `parameter.validation.end_user_unsupported` (400, `details.reason` `reads_end_user`, or
  `undecided` when the query cannot be read), and `dashboards_validate` reports a pinned version that holds one
  (`dashboard.validation.body_invalid`, `end_user_unsupported`). Put such a picker on a supported datasource; an
  ordinary picker on H2 is unaffected.

## 9. View as

Add `end_user_lookup` when a dashboard's source or picker reads the end user.

```json
{
  "end_user_lookup": {
    "template": {"id":"sales/people/search.sql","version":2},
    "datasource": "accounts"
  }
}
```

Pin a SQL template on a datasource visible to the dashboard's workspace. Return the agreed id and a label as text.
For a PostgreSQL deployment where the relay sends the decimal account id, search by id or name with a bound term:

```sql
SELECT CAST(account_id AS TEXT) AS value, CAST(display_name AS TEXT) AS display_value
FROM accounts
WHERE strpos(CAST(account_id AS TEXT), :search) > 0
   OR strpos(lower(display_name), lower(:search)) > 0
ORDER BY display_name, account_id;
```

If the relay sends `42`, `value` is `"42"`. Returning `"00042"` or the name `"Anna"` would test a different
identity. Use unique ids and stable ordering. Equal display labels are allowed. The save-time trial checks read-only
execution and the two text columns even when the sample finds zero rows. Search checks each of the first 21 candidates
and returns at most 20 choices.

An author, workspace administrator or super admin can use View as on the dashboard's page. Choose a result to run
that version as the selected end user. Stop clears the selection. The audit records authorized searches and refresh
starts. The search event includes the logical count and resolved version. The start event includes the exact selected id.

View as shows what the dashboard does for the chosen id. The embedding application's own tests must prove that its
relay maps two distinct sign-ins to the correct ids and replaces any identity header sent by the embedded browser.

For a custom privileged session, the version-specific configuration reports `requires_end_user_id`.
MCP validation reports `reads_end_user` for the working version. Configuration and abort do not consume
the identity header. After Stop, restart without a header only after configuration for the selected version
returns `requires_end_user_id: false`. For View as with custom rendering, use
`adapterFactory({container, parametersContainer})` to create fresh chart and filter roots for each identity.
The factory receives the containers. View as is available to the privileged session client.

The lookup travels with the released dashboard. A person's export carries the lookup's template and every library it
imports at their exact released versions, and the NAME of its datasource. No credential, address or row travels. The
other server must already have a datasource of that name, granted to the importing workspace, with the tables the
lookup's SQL reads, and the pipelines and parameter set the dashboard pins. Its import runs the lookup once and saves
the templates, the visualizations and the dashboard together, or nothing. A promotion sends the libraries, then the
lookup's template, then the dashboard, and refuses before the first step when the target lacks the datasource. Neither
brings test evidence or a chosen person: tell the person who moves the dashboard which datasource to register there.

## 10. A dashboard per person

1. **Agree on the identity.** Use `datasources_list` and `datasources_get_columns` on the datasource to find the
   column that represents a sign-in to the embedding application. If two columns could match, ask which value the
   relay sends and what text form it uses. Use `datasources_get_tables` for the exact table names and namespaces
   to pass to `datasources_get_columns`. Learn each table the pipeline's SQL reads before creating the pipeline.
2. **Put ownership in each pipeline's query.** Create the SQL template and pipeline with the required single
   `end_user_id` parameter of type `STRING`. Put the identity condition in the query's `WHERE`. Call
   `templates_render` with the pinned `{id,version,context}` before executing the draft. For a SQL node in
   `pipelines_create`, use `{"id":"read","type":"DQL","source":"accounts","template":{"id":"sales/rows.sql","version":1},"depends_on":[],"output":{"target":"caller"}}`.
   Run `pipelines_execute` with `{id,parameters:{end_user_id:"42"}}` and with a second real id. Read the results and
   check that each returns only that person's rows. If a picker also controls the query, include its submitted
   value and run a cross-person case that must return zero rows.
3. **Build the pickers.** Create and pin each SQL template that lists person-specific choices, binding
   `:end_user_id` in the query as described in `parameters`. Reference those templates in `parameter_sets_create`.
   An optional picker with no choice leaves its mapped pipeline argument unset. Declare that pipeline argument
   optional with no default when an empty picker should produce an empty card. The pipeline binds SQL `NULL` in
   that case. A predicate such as `p.child_id = :child_id` matches no rows.
4. **Try the lookup SQL.** Use the ordered `value` and `display_value` query in section 9. Call `sql_probe` on the
   lookup's visible datasource with the SQL and a typed search bind. For example,
   `{"name":"accounts","sql":"SELECT CAST(account_id AS TEXT) AS value, CAST(display_name AS TEXT) AS display_value FROM accounts WHERE strpos(lower(display_name), lower(:search)) > 0 ORDER BY display_name, account_id","parameters":{"search":{"type":"STRING","value":"An"}},"limit":21}`.
   Confirm the two text columns, ordering and that each value is exactly what the relay sends. Create the lookup
   template from the tested query.
5. **Save and validate the board.** Call `dashboards_create` with the parameter set, pinned sources,
   visualizations, layout and the `end_user_lookup` object in section 9. Call `dashboards_validate` with the
   returned `id`. Fix the listed failures until it answers `valid: true` and `reads_end_user: true`.
   The working dashboard draft can use draft pins, including picker and lookup templates. Keep dashboard pins
   for the set, source pipeline and visualization in `{name,version}` form. SQL picker and lookup templates
   use `{id,version}`. A source maps an ordinary picker into a pipeline argument with
   `"parameters":{"child_id":{"parameter":"child_id"}}`. The runtime supplies `end_user_id` independently.
   See `dashboards` for a table configuration and a one-card grid.
6. **Find two people.** Call `dashboards_end_users_search` with `{id,search:"An"}`. Keep two returned
   `end_users[].value` values. Search a more specific term when `truncated` is true. If the lookup has no
   distinguishing name substring of at least two characters, add an exact id match using the same `:search`
   bind where the identity has a searchable spelling. Use an authorized fixture with a known exact id for the
   test run when the lookup cannot distinguish a person.
7. **Test each view.** Call `dashboards_test_run` separately for each of those values with
   `{id,end_user_id:"42"}`, replacing the id value each time. Expect each parameter to be `ok` and each card
   to be `ok` or `empty`. Compare counts where the fixtures differ. Repeat with an id known to be absent and
   expect empty cards and no failed card. A test returns counts and states, so use step 2 to verify row ownership
   even when counts match.
8. **Prove identity is required.** Call `dashboards_test_run` with `{id}`. Expect the error
   `dashboard.end_user.missing`. The board needs a verified person before it runs.
9. **Hand it to the person releasing it.** Report the draft and the test outcomes. Release dependencies before
   the dashboard. The relay sends `DP-End-User-Id`; use `dashboards-relay` for its endpoint contract and
   `dashboards-embedding` for client configuration. An authorized member can open the dashboard page and choose
   View as to inspect the result.

### What goes wrong

| Symptom | Cause to check | Fix |
| --- | --- | --- |
| Every card is empty for a real person | The lookup's `value` differs from the value the query compares. | Return the exact text the relay sends and compare it to the intended column. |
| A board meant for everyone returns `dashboard.end_user.missing` | A pinned pipeline declares `end_user_id` or a picker binds it. | Remove the unintended identity dependency, then revalidate the board. |
| A picker lists everyone | The picker query omits `:end_user_id`. | Use a bound identity condition in the picker's query. |

The standing rule: A value chosen in a browser is a request, never proof. When rows depend on the person, the query checks the request against a value the host's backend sets and returns no rows otherwise.
