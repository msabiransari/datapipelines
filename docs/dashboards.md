# Dashboards

**Status:** v0.114 §5.7's inventory expands each depth's frontier in a step of its own, so its run time no longer depends on which tables have planner statistics and its report is unchanged (#1244), beside v0.113 — §6.1 lists all five position-warning chart types on `chart.rule.null-position` and separates engine render refusals (`chart.rule.negative-part` on pie, funnel, radar and treemap among them) from render warnings (§6.1, #1231), beside v0.112 carries a dashboard's end-user lookup through export, import and promotion (§3.3, #1234), beside v0.111 counts a bound key's refresh streams by the person each is for (§6.5, #1136), beside v0.110 — View as through an end-user lookup — beside v0.108 — the fifteen chart types have one choosing table and a test case's `mark_count` is counted by the type (§2.1.2, §2.1.3, #1079), beside v0.107 — a picker of the pinned set may bind the end user's id as `:end_user_id`, so a dashboard whose set reads it demands the relay's header, and an embedded caller's inline parameter errors carry only a code, a fixed sentence and an allowlisted reason (§2.2, §5.2, §5.5, §5.7, #1135), beside v0.106 — a dashboard whose pipelines declare `end_user_id` reads the end user's id from the relay's `DP-End-User-Id` header, refuses it from a signed-in session (every other key kind is refused by kind first), a malformed value and a missing one, and never lets a document bind or override it (§2.2, §5.2, §5.4, §5.5, §5.7, #1124), beside the relay's wire contract lives in the relay document (§6.5, #1120), a KPI card accepts an ISO currency code (§2.1.2, #1126), the dashboard runtime has a served error reference (§5.9, #1127), the client exposes host hooks (§6.1, #1123), and the reference proxy implements the relay rules (§6.5, #1119), beside v0.100 — promotion sends one dashboard per step with no arm ceiling, and the promoter lens is R2a (§3.3, §4.1, §5; #523) beside a chart refuses a draw whose occupied category-band marks run under one CSS pixel, naming the axis and counts, recoverable in a larger frame (§2.1.2, #1117) beside a gauge's bands and target are checked at save (§2.1.2, #1103) beside radar compares series over category spokes with one zero-based scale (#1077) beside sparkline draws one trend on a bare frame with a fitted last value and selected-point card (#1076) beside histogram distributions use nice bins and whole count ticks (#1071) beside combo layers share a category axis with one or two value axes (#1069) beside a count value axis on a linear scale marks whole numbers only (#1102) beside a line or area's number x writes its unit after the axis title and the tooltip's x value, never a tick (#1094) beside treemap draws nested rectangles sized by value (#1078) beside gauge draws one aggregate on a required range with optional tone bands and a target (#1075) beside waterfall draws running changes and a closing total (#1073) beside box draws quartiles and whiskers per category (#1072) beside heatmap draws one shaded cell per pair of categories (#1070) beside pie and donut draw parts of a whole (#1068) beside a scatter draws one point per row over two continuous axes, coloured by series or by value, with an optional bubble size (§2.1.2, §6.3, #1062) beside an embedding host loads the datapipelines-dashboard client, one script `/js/datapipelines.js` and one stylesheet `/css/datapipelines.css` that the application joins from the source files the product's pages load, and the font files allow any origin (§6, §6.4, #1064) beside a bar's shade may be two-sided, `scale: "diverging"` around `mid` with the same distance on both sides and the legend's two numbers (§2.1.2, #1053) beside a bar may be coloured by value (`color` as a `shade`: a seven-step sequential ramp and its legend), and the skeleton defines the `size`, `count` and `level` shapes for types that come later (§2.1.2, #1050) beside a chart that carries a legend switch is a group for assistive technology, its switches buttons that answer a press, and a chart without one stays an image (§6.3, #1010) beside every render warning code the chart engine has carries its own fixed sentence on the page (§6.1, #1008) beside a chart answers the pointer, a legend click and the keyboard through one shared interaction layer (the tooltip card that shows what fits, hover dimming, the crosshair, the legend switch, one tab stop and a focus ring, the cut-text card), and the picture carries its own accessible description (§6.3, §6.4, §6.6, #990) beside the line and area chart families, a continuous position axis, and `fields`, `unit`, `tooltip`, `scale.type: "log"` and `scale.zero` on the shapes (§2.1.2, §6.1, #989) beside §6.6 no longer describes the removed vendored bundles' source patches and no line above the Change Log names a chart library (§2.1, §2.1.2, §6.6, #988) beside the pages draw charts with the product's own chart engine, its files loaded from one list, `init` refuses a `charts` option and the chart tokens are the look contract's, set once in `app.css` (§6.1–§6.4, §6.6, §7, #987) beside the mechanical check judges a chart case from the chart engine's canonical render at 640 × 400, a chart save has two layers and never draws, its write answers no `warnings`, and the retired kind is refused as any unknown kind (§2.1, §2.1.2, §3.4, §6.1, #986) beside the Release dialogs render the shared release plan and a bare `release_pinned_*` is refused 428 (§3.1, §3.2, §7, #876) beside the dashboards and visualizations workspaces gain a Dependencies tab (§7, #876) beside the explicit action buttons are unavailable while the action gate is closed, `aria-disabled` and described by one sentence per refusal (visible for invalid parameters only), through the optional `renderActionAvailability` hook, and an in-flight refresh does not close the gate (§6.2, #548) beside a 2-row chart with both axis titles is held to a 40% plot-area floor, #386's half kept for untitled axes (§6.3, #870) beside `renderData` has one signature, the mounted handle's `(occurrenceRef, rows, bindings)`, and the composite's adapter-level function forwards exactly those three (§6.2, #852) beside the activity dock's toggle reads Expand while the dock is collapsed and Collapse while it is open (§7, #842) beside a refresh and a draft preview send a read-only request, so each source's DQL runs in the per-lease read-only mode where the database enforces it (§5.1, #463) beside the `chart` kind (the chart document v1, its served schema and three save layers) replaces the retired kind, a chart occurrence's configuration carries its encoded fields' `columns`, `init` takes `charts`, and the runtime's mount refusals are tabled (§2.1, §3.4, §5.2, §5.3, §6.1–§6.4, §7, #860) beside the activity dock starts collapsed on short windows until a first gesture, and both docks use one handle class (§7, #800/#801) beside a never-admissible refresh refusal is published with no Retry offer and a fixed sentence naming the configuration key to raise, while a busy refusal keeps its Retry offer (§5.5, #771) beside a board taller than its region scrolls inside it with the activity dock kept in main, and the dock's height is the shared splitter's, remembered across tab switches, Back and reload (§7, #783) beside a refresh needing more distinct executions than the instance can ever admit is refused at once with `details.reason = never_admissible`, and startup refuses or warns on the ceilings that would cause it (§5.5, #762) beside a refresh sent for an older selection may render its result but never clears a later commit's stale mark (§6.6, #550) beside the Board tab flexes its panes into a full-height column so the activity dock stays visible without scrolling main (§7, #612) beside a 1280 px window with the resource browser shown already puts the board region under the filters' 820 px drawer threshold, and a resize of the browser at a fixed viewport crosses it (§7, #573) beside small chart cards keep a drawable body and renderer rejections leave a bounded browser diagnostic (§6.6, #536); committed parameter changes mark their affected cards stale after parent re-evaluation or immediately for leaves, and retain the mark through success settling (§6.6, #542) beside a stale card's border is the warning accent, not #536's gray (§6.6, #544) beside the card's border carries every state and the status chip is never shown: one class vocabulary shared by the runtime and the sheet, an animated loading edge, green success for three seconds, a stale border, red error and abort in both phases (§6.2, §6.6, #536) beside explicit action-control buttons in the filters pane (§6.2/§7, #543) beside a draft-only workspace opens its admitted draft directly, labelled (§7, #537) beside the default heatmap’s pixelated rendering hint is a CSSOM write under the enforced policy (§6.6, #531) beside the colorbar fills are reset by removing the style attribute, so a colorbar draws under the enforced policy and the collector has no exception left (§6.4, §6.6, #525) beside the missing-marker fallback creates a CSP-compliant template marker (§6.6, #526) beside the host marker precedes bundle load and CSP refusals are collected by provenance (§6.6, #456) beside the parameters pane's error row wraps its sentence as prose and its code chip stays inside the panel (§6.2, §7, #507) beside the drawer's Close heads the form and a rejected typed value stays in its field beside its error while the last valid value travels (§6.2, §7, #496/#497) beside the parameters pane's error row speaks the design system's field error and every checkbox or radio option is one row (§6.2, §7, #498/#499) beside the KPI has no label of its own and its card heading titles it (§2.1.2, §6.3, #475, owner ruling) beside the filters drawer follows the board region at 820 px (§7, #492) beside the compact chart card: the chip on the heading line, the message over the body's lower edge (§6.2, §6.6, #501) beside the board presentation's filters panel, chart cards and activity dock (§6.1's `parametersContainer`, §6.2's card wrap and pane mount target, §6.6's border-speaks-the-state, §7's Board tab, #473) beside renderer-aware binding types and nullable transform output (§3.4, #458/#457) beside the board-width breakpoint on the composite host, with a 640 px default (#412) beside a target the refresh's own abort cancelled reports `abort` whichever side of the race wins (§6.6, #435) beside the declarative read-only rule (§5.1, #463), then draft dashboard dependencies (#459), then the Release dialogs post the draft hash they read (§7, #416) beside numeric bound-value assertion feasibility (§3.4, #377) beside the visualizations workspace's tab switches on the shared history helper, the parameter-set decision (§7, #426) beside the pipeline editor runs the shared tab core (§7, #420) beside the Versions tables' created/released relative with the UTC stamp on hover (§7, #422) beside Back/Forward across the dashboards workspace's tab switches (§7, #402) beside the visualizations workspace (§7, #399) beside the dashboards workspace (§5.2's `version`, §7's workspace, #400; #409 closes with it) beside the
board's small-slot margins and its breakpoint collapse (§6.2, §6.3, #386/#387), 328's release-record judgement (§4.3)
permissions (§4, lane L1b); the transfer routes and their limits' honest contract (§3.3, lanes L1c/L1c-b/L1c-c: the
import's atomicity, the RELEASE rules on a landing, the aggregate count ceiling, the wire's per-family arms); the server
runtime (§5, lane L2; #343's released pins and stream authority); the client runtime (§6, lanes L3a/L3a-b/L3a-c); the
first-party pages (§7, lane L3b, the draft preview #369); the tests' backend — sessions, capabilities, the mechanical
check and the release gate — is §3.4 (lane L4a, #352), and its workflow on the wire — the session routes, the preview
page, the screenshot upload and the two test tools — §3.4.1 (lane L4b, #353). The `dashboard` key kind (L5) is §4.1/§5.8/§6.5.
**Owner:** datapipelines.co core
**Depends on:** [Versioning](versioning.md) (§3.5 — the lifecycle table), [Pipeline Contract](pipeline-contract.md)
(§13.22, §13.23 — the codes), [Metadata DB](metadata-db.md) (§4.28–§4.35 — the tables), [Enumerations](enums.md)
(§31–§38), [Configuration](configuration.md) (§3.33, §3.34 — the bounds and the runtime's numbers), [REST API](rest-api.md) (§22, §23 — the routes),
[MCP Server](mcp-server.md) (§6.2.50–§6.2.62 — the tools), [Auth](auth.md) (§7.6 — the permissions)
**Design:** the [dashboard implementation spec](superpowers/specs/2026-09-28-dashboard-implementation-spec.md) and
the [design record](superpowers/specs/2026-09-25-dashboard-authoring-design-draft.md) (decisions D1–D63)
**Last updated:** 2026-12-11

A dashboard presents pipeline results. Draft development admits draft dependencies; published boards require released dependencies. It is built from two versioned artifacts: **visualizations** —
a chart, table or KPI bound to named inputs, reusable across dashboards — and **dashboards**, which pin exact pipeline versions as sources, map their results onto visualization inputs, and arrange visualizations, groups, actions and
parameter controls on a 12-column layout. Both are authored through MCP and follow the draft/release lifecycle
pipelines, templates and parameter sets already have.

---

## 1. The two artifacts

| | Visualization | Dashboard |
|---|---|---|
| What it owns | Its renderer and native configuration, named input contracts, an optional transform pin, the bindings from output columns into the configuration, presentation defaults, saved test cases (D33, D34) | Its pinned pipeline sources and parameter set, the occurrences of pinned visualizations and where their inputs come from, groups, actions, controls, parameter scopes and state, the layout (D30, D33, D40) |
| What it pins | One transform template version (optional) | Pipeline versions, one parameter-set version, visualization versions |
| Identity | A folder-path name (2–10 segments, the pipelines' and templates' grammar), a UUID the surfaces address it by, an ordered list of versions | The same |
| Tables | `visualizations`, `visualization_versions` ([Metadata DB §4.28/§4.29](metadata-db.md)) | `dashboards`, `dashboard_versions` ([§4.30/§4.31](metadata-db.md)) |
| Codes | `visualization.*` ([Pipeline Contract §13.22](pipeline-contract.md)) | `dashboard.*` ([§13.23](pipeline-contract.md)) |

A visualization has no fixed pipeline: it is **input-bound** (D33). A dashboard supplies its inputs, so the same
visualization release can appear in several dashboards — and more than once in one, under different occurrence
names. References between artifacts are `{ "name": "<folder path>", "version": <n> }`, resolved within the workspace
and the kind the containing field names; a name is never renamed and never reused (D36).

Both documents are read by a **strict reader**: an explicit key table at every level, so an unknown key, a wrong JSON
type or a missing key is refused `*.validation.body_invalid` naming the path, every problem reported at once. A JSON
`null` at a schema level is absent. A refusal names a key or a path, never a value from the document. The `name` is
outside the body: the stored body never carries it.

---

## 2. The documents

### 2.1 Visualization

```json
{
  "display_name": "Monthly revenue",
  "description": "",
  "renderer": { "kind": "chart", "version": "1" },
  "inputs": {
    "revenue": { "columns": [ { "name": "month", "type": "DATE", "nullable": false },
                              { "name": "amount", "type": "DECIMAL", "nullable": false } ] }
  },
  "config": {
    "title": { "text": "Revenue" },
    "mark": { "type": "bar" },
    "encoding": {
      "x": { "field": "month", "type": "temporal", "sort": "ascending", "format": "month", "title": "Month" },
      "y": { "field": "amount", "type": "quantitative", "aggregate": "sum", "format": "currency(USD)" }
    }
  },
  "tests": { "cases": [ { "name": "one month", "fixtures": { "revenue": [ { "month": "2026-01-01", "amount": 10.5 } ] },
                          "assertions": [ { "kind": "rendered" }, { "kind": "mark_count", "equals": 1 } ] } ] }
}
```

(The document as submitted also carries its `name`, e.g. `"finance/visualizations/monthly_revenue"`. A `DECIMAL` is a
JSON number on the wire, so the fixture writes `10.5`, not `"10.5"`. The save stores the chart's derived `bindings`,
`{"amount": "amount", "month": "month"}`, and the read returns them. With a `transform`, the encoded fields name columns
of the transform's OUTPUT contract instead of the input's.)

| Field | Rule |
|---|---|
| `display_name` | Required, 1–120 characters, not blank. `description` at most 2000. Both are content: they ride the release, and the index row shows the current version's |
| `renderer.kind` | `chart`, `table` or `kpi` ([Enumerations §31](enums.md)). `html` and `svg` are reserved and refused in round one (`visualization.validation.renderer_unsupported`); any other kind is refused the same way, as an unknown kind (`details.reason` `unknown_kind`; the message lists the allowed kinds) |
| `renderer.version` | The MAJOR version the host must provide (`"1"` for `chart`), matched at bootstrap — a positive integer of at most four digits |
| `inputs` | At least one named input (`[a-z][a-z0-9_]{0,63}`), each a non-empty list of columns in the transform contract's vocabulary: a `name` (1–128 characters, no control character, unique in the input), a `type` — any logical type ([Type System](type-system.md)) — and `nullable` (default `false`). A bad contract is `visualization.validation.input_contract_invalid` |
| `transform` | Optional. `template` pins a transform template version; `inputs` maps each of the contract's input names to one of the visualization's inputs. The pin must exist (a DRAFT is accepted here; the release requires it RELEASED — §3.2), be a transform, name exactly the contract's inputs, and each declared input's columns must EQUAL the mapped input's by name, type and nullability; every visualization input must be read. Without a transform the visualization has exactly one input and the renderer binds to it directly. Refusals are `visualization.validation.transform_binding_invalid`, naming the column |
| `config` | The renderer's configuration, stored as written and judged against the renderer's schema (§2.1.2) — `visualization.validation.config_schema_invalid`, naming the path. A `chart`'s is the library-neutral `mark` + `encoding` (+ `title`); a `table`'s and a `kpi`'s are their own native shapes (D4) |
| `bindings` | **`table`, `kpi`:** a map from a path inside `config` to a column of the transform's OUTPUT contract — or, without a transform, the input's columns. The path must follow §2.1.1's grammar and exist in the stored `config`; the column must exist (`visualization.validation.binding_unbound`). At render, the runtime replaces each bound path with that column's values as an array; nothing else in the configuration changes. **`chart`:** derived, never authored — each encoded field maps to itself; absent is accepted and the save stores the derived map; any other map is refused (`chart.bindings.mismatch`, §2.1.2) |
| `presentation` | **`table`, `kpi`:** optional, a `title` (≤ 120 characters) and `tokens` — theme-token names for the renderer's semantic slots (`series: categorical`), never CSS (D11, D25). **`chart`:** refused by the closed schema; a chart's title is `config.title.text` and its look is the host's tokens |
| `tests.cases[]` | The saved static-data tests (D34), versioned with the visualization — §2.1.3 |

#### 2.1.1 Binding paths

A key, then any run of `.key` and `[index]` steps: `data[0].x`, `layout.title.text`, `columns[2].values`. A key is
`[A-Za-z_][A-Za-z0-9_]*`, an index `0`–`9999` without leading zeros, 256 characters at most. There is no wildcard, no
filter and no root marker: a path names exactly one place, and that place must exist in the stored configuration —
the author puts a placeholder there (a `table` column's `"values": "$.amounts"`) — so the runtime's substitution can
never create structure. A `chart` has no binding paths: its encoded fields are its bindings, and the runtime delivers
each as `{field: [values]}` (§2.1.2).

#### 2.1.2 Renderer schemas

**Choosing a chart type (#1079).** One row per type of the chart document, in the order of [Enumerations §63](enums.md#63-charttype--the-chart-types-the-engine-draws-985); each type's own paragraph below holds its options, and the agent guide's `dashboards-charts` reference holds the same for an agent:

| Type | Choose it to answer | Not when |
|---|---|---|
| `bar` | how much per category; compare categories, groups or stacks | the x is ordered (a date): line or area |
| `line` | how values move along time or a number; a few series | one value per category: bar |
| `area` | the same, where the amount or its share of a total matters | many overlapping series: line |
| `scatter` | how two measures relate row by row; size and colour add a third and fourth | more rows than its cap (1,000): aggregate first |
| `pie` | the parts of one whole, up to eight drawn slices (ring by default, disc at `inner: 0`) | negative values, many parts, close values: bar |
| `combo` | bars and lines on one x, on one or two value axes | one measure: bar or line |
| `heatmap` | one measure over two categories, as colour | a third category, or exact values: bar |
| `histogram` | how one measure is spread, in bins | comparing categories: box or bar |
| `box` | the spread of one measure per category: median, quartiles, outliers | a few rows per category: bar |
| `waterfall` | how ordered steps add up from a start to a total | steps with no order: bar |
| `funnel` | what is left at each stage of a process | stages with no order: bar |
| `gauge` | one number against a target and bands | more than one number: bar |
| `sparkline` | the shape of one series in a tiny frame, with no axes | exact values to read: line |
| `radar` | one profile across 3 to 12 axes of one scale | few axes: bar |
| `treemap` | the share of a whole through a hierarchy of up to 3 levels | negative values, one level: bar or pie |

- **`chart`** — the chart document v1 (`renderer.version` `"1"`; #860, design record 2026-11-06 §4). Its contract is
  the JSON Schema the product serves, public and unauthenticated:
  `GET /schemas/chart/1/<family>.schema.json` — `bar`, `line`, `area`, `scatter`, `pie`, `combo`, `heatmap`, `histogram`, `box`, `waterfall`, `funnel`, `gauge`, `sparkline`, `radar` and `treemap` — each of which `allOf`s
  `/schemas/chart/1/skeleton.schema.json` ([Auth §8.3](auth.md)); the save judges a document by the file its
  `config.mark.type` names. The served
  bytes ARE the save path's schema; where this text and the schema disagree, the schema wins. `config` is one family's
  configuration; v1 has the bar, line, area, scatter, pie, combo, heatmap, histogram, box, waterfall, funnel, gauge, sparkline, radar and treemap families. The bar family:
  `{title?: {text, subtitle?}, mark: {type: "bar", labels?: "none" | "values"}, encoding: {x, y, color?, tooltip?}}`. One of
  `x`/`y` is the band — `type` `nominal`, `ordinal` or `temporal`, `sort` required (`ascending`, `descending`, by the
  category's total `y`/`-y`/`x`/`-x`, `null` for input order, or an explicit list) — and the other the value —
  `type: "quantitative"`, `aggregate` required (`sum`, `mean`, `min`, `max`, or `count`, which takes no field).
  A `count` value axis on a linear scale marks whole numbers only (0, 1, 2 …), also inside a `scale.domain` whose two ends are whole numbers; a `scale.domain` with an end that is not a whole number is drawn as written, a log scale keeps its own ticks, and a `normalize` share keeps its percent ticks.
  `y` quantitative draws vertical bars, `x` quantitative horizontal ones. `color` has two forms, chosen by its
  `type`. As a **series** (`nominal` or `ordinal`) it names the series column, and then the value's `stack` is
  required: `"zero"` stacked, `"normalize"` (shares; `percent` format) or `null` grouped.

  **Colour by value (#1050).** As a **shade** — `{field, aggregate, type: "quantitative", scale: "sequential",
  legend?}` — `color` colours each bar by a second measure: the bar's length is the value, its colour the shade's
  `aggregate` (`sum`, `mean`, `min`, `max` or `count`; `count` counts the field's non-null values) over the bar's
  rows, on a seven-step ramp from the smallest to the largest shade of the bars drawn (every bar the middle step when
  they are all equal). A bar whose shade is null is drawn in the faintest line colour. The bar has one series; `stack`
  and `fields` are refused beside a shade, as without a colour. The shade's field must be a numeric column
  (`chart.measure.not_numeric`, with `count` too). The legend is the scale — the smallest shade's text, the seven
  steps, the largest's — at the top by default, at the place `legend.orient` names (`left` and `right` a column, the
  largest on top), in one row at the bottom at the compact level, absent at the minimal level, under `legend: null`
  and where it does not fit; it is not a switch. The two numbers and the tooltip's line for the shade (its field name
  and value, after the value's line) are written exactly from a DECIMAL or BIGINTEGER column (`9,007,199,254,740,993`,
  never the float's `…992`).

  **Two-sided (#1053).** `scale: "diverging"` colours each bar by its distance from a middle: `mid`, any finite
  number, zero where left out (`mid` beside `sequential` is refused by the schema; a `mid` past a double's range by
  the save, `chart.shade.mid_invalid`). The same distance reaches the same step on both sides: the shade farthest
  from the middle, on either side, sets the reach `m` of both arms, and a bar is the middle step within `m`/6 of the
  middle, one step out to `m`/2, two to 5`m`/6 and three beyond — steps 1 to 3 one colour below the middle, 5 to 7
  the other above it, each darker away from it in the light scheme and lighter in the dark scheme
  (`--chart-div-1` … `--chart-div-7`). Every bar at the middle is the middle step. The legend's two numbers are the
  middle minus and plus `m`: the end where a drawn shade stands reads
  that shade's exact text, the other its mirror around the middle (exact from a DECIMAL or BIGINTEGER column when
  `mid` is written as a plain decimal), so values from 90 to 110 around `mid: 100` read 90 and 110 and values from
  0 to 50 around zero read −50 and 50. The legend's places, compact and minimal levels and `null` are the
  sequential scale's; an end that is not a finite number (shades near a double's range) draws no legend.
  An axis or legend `title` absent is the field name (the value axis: `Sum of amount`, `Count`), `null` is no title.
  Numbers take named formats only — `integer`, `decimal(n)` (n 0–6), `percent`, `compact`, `currency(XXX)` — and a
  temporal band's `format` is `date`, `month`, `year` or `datetime`, labelled in UTC. Every person-facing string is
  plain text: no control characters, at most 200 characters, `<` and `>` drawn as text. The objects are closed: no
  theme, colour, font, size, URL or library option — the host's tokens style the chart (§6.3).

  **Category-axis density (#1117).** At render a picture whose occupied category bands run out of room refuses the
  draw: when a mark's final category-band allocation — after grouping and gaps, before coordinate rounding — is under
  one CSS pixel, the engine refuses with `chart.rule.category-density`, naming the displayed axis, the number of
  categories and the number of groups sharing the slot ("Too many categories to draw along the x-axis (20,000
  categories, 8 groups). Widen the frame or aggregate in the query."). A grouped bar's allocation is its post-gap
  width, a stack's its group width, a line's or an area's its band step (a continuous position axis is excluded), a
  box's and a waterfall's their bar width, a combo's each visible bar layer's split width and a heatmap's each axis's
  cell independently. Exactly one pixel passes, and the same document draws in a larger frame; the row and mark caps
  are judged first. This is a rendering refusal, not a save rule: ordinary save validation is unchanged.

  **Line and area (#989).** A line draws one line per series; an area fills each series down to zero, or stacks it
  on the series below. `{title?, mark: {type: "line", curve?, points?, labels?} | {type: "area", curve?},
  encoding: {x, y, color?, tooltip?}}`. `y` is the value (as the bar's); `x` is either a band (`nominal` or
  `ordinal`, as the bar's) or a **position** — `{field, type: "quantitative" | "temporal", title?, format?, unit?,
  scale?, axis?}`, a continuous axis. A temporal `x` has ONE form, the position: a `temporal` band is refused on line
  and area by the schema. A temporal position takes `date`, `month`, `year` or `datetime` (UTC) and no `scale` or
  `unit`; a quantitative position takes a number format. Its `unit` follows the x axis title (`Distance (km)`;
  `title: null` writes neither title nor unit) and the tooltip's x value (`5 km`), never a tick.
  `curve` is `smooth` (the default: the curve never leaves
  the range of the two points it joins), `step` or `linear`; `points` is `end` (the default: a dot on each line's last
  point), `markers` or `none`; `labels` is `none` (the default) or `last` (the last point's value at the line's end).
  A null value is a gap. With 2 to 4 series and no `legend` written, the series' names are written at the lines'
  ends (`legend.orient` `direct`, admitted on line and area only); `top`, `bottom`, `left`, `right` place a legend,
  `null` writes none. On a line the value is never stacked; on an area `stack` is `"zero"`, `"normalize"` or
  `null` (overlapping; also when `stack` is absent), admitted only with `color` or `fields`, and the value axis
  always holds zero.

  **Scatter (#1062).** One point per row, never aggregated, over two continuous axes: `{title?, mark: {type:
  "scatter"}, encoding: {x, y, color?, size?, tooltip?}}`. `x` is a position (`quantitative` or `temporal`, as the
  line's); `y` is a position too, but `quantitative` only — the value side has no time form, so a `temporal` `y` is
  refused by the schema. `color` is a series (`nominal` or `ordinal`: one colour per series, at most 8, and with two
  or more a legend of dots that switches a series off) or a shade (`quantitative`, as the bar's, `sequential` or
  `diverging`: each point coloured by its own row's value, the scale's legend). `size` (the skeleton's shape below)
  makes the bubble chart: each point's diameter from `range` (default `[6, 40]`), its AREA following the value
  between the smallest and the largest size drawn (every point the middle area when they are all equal); larger
  points are drawn first, smaller ones over them. A row is not drawn when its x or its y is null (a temporal x that
  is not a date or a time), when its size is null, when a value is not a finite number, or on a log axis at or below
  zero — one warning per kind (`chart.rule.null-position`, `chart.rule.non-finite`, `chart.rule.log-nonpositive`,
  §6.1), however many rows; a row whose shade is null is drawn in the faintest line colour (under `count`, it counts
  0). A row outside an authored `scale.domain` is drawn at the axis's end, its card showing its true values. `log`
  is admitted on both axes; `zero` is false by default on both. Switching a series off refits the value axis (y) to
  the shown series; x's range stays computed over every series (its ticks may still move when the plot's width
  changes). A unit is written after the axis title (`Distance (km)`) and
  after the value on the card, never on a tick. At most 1,000 rows drawn (`chart.too_many_marks` above); aggregate in
  the query when there are more.

  **Pie and donut (#1068).** Parts of a whole, one slice per series value: `{title?, mark: {type: "pie",
  inner?, labels?, max_slices?}, encoding: {theta, color}}`. `theta` is one value (`type: "quantitative"`,
  `aggregate` required, `field` except under `count`, optional `format` and `unit`); `color` is a series
  (`field`, `type: "nominal" | "ordinal"`, `sort`, optional `legend`). No axes, scales, stack, `fields`, channel
  titles or authored tooltip. `inner` ranges from 0 to 0.8 (default 0.6, a ring; 0 a disc); `labels` is `none`,
  `percent` (default, whole percentages rounded half-even), or `value`; `max_slices` is 2 to 8 (default 8).
  Slices start at 12 o'clock and run clockwise in series order. When there are too many, the greatest
  `max_slices - 1` aggregates stay (ties keep the earlier slice), in series order, and the smallest parts sum
  into Other, drawn last with the next colour; the limit counts Other. Null categories are dropped with one
  `chart.rule.null-category`; null aggregates are gaps, non-finite aggregates or sums give one
  `chart.rule.non-finite` (an overflowing total leaves no data); a negative aggregate refuses the chart with
  `chart.rule.negative-part`. Zero slices keep their legend entry but draw no mark. Slices under 0.02° have
  no mark or lookup entry, but remain in the shown total used by every percentage and the hole's total.
  Labels appear only inside a slice where they fit, never at minimal; the hole shows the shown total and
  unit only where they fit, never at minimal. Two or more series have a switch legend; switching a slice off
  re-proportions the remaining slices without changing their colours. At most eight slices are drawn.
  The card heads with the chart title, then one row: the slice name and its value with unit and finer share.

  **Combo (#1069).** Use an amount beside a rate on one category band: `{mark: {type: "combo"},
  encoding: {x, layers, tooltip?}}`. Required `x` is a band; `layers` holds two to four closed objects
  `{mark: "bar" | "line" | "area" | "point", y, axis?: "left" | "right", title?}`. Each `y` is one
  numeric value with an aggregate, optional title, unit, format and scale; no `fields`, stacking or colour channel.
  At least one layer uses the left axis (the default). Each axis has at most one authored scale and one format,
  inherited by all its layers, including when the declaring layer is hidden. An axis with a bar or area is linear,
  includes zero, refuses `zero: false` and requires an authored domain to contain zero. Line/point-only axes may
  use log or a raised domain. The first explicit y title names its axis. Empty layers do not extend the axis;
  hiding the last populated layer retains its range. Bars draw behind areas, lines and points; layer order sets
  colours, legend keys and card rows. Every line point has a dot; an area has its end dot. A legend switch hides
  that layer. The crosshair card heads with the category, then each visible non-null layer and its unit; a pointer
  inside a bar selects the bar layer (unless within a dot's reach) and its row is kept when space is short.
  Limits: 10,000 input rows, 1,000 bars or points per layer; line and area layers are thinned by their own caps.

  **Heatmap (#1070).** A measure over two categories: `{title?, mark: {type: "heatmap", labels?: "none" | "values"},
  encoding: {x, y, color}}`. Both `x` and `y` are bands (`nominal`, `ordinal` or `temporal`), each with a required
  `sort`: `null` preserves first appearance among rows with non-null categories; `ascending`, `descending` or a list
  sets an order. The first y is at the top. `sort: "y"` and `"-y"`, `axis`, `encoding.title`, `tooltip` and a shade
  `unit` are refused. Put a chart title at `config.title`. Required `color` is a quantitative shade over one field,
  with `aggregate: "sum" | "mean" | "min" | "max" | "count"`, `scale: "sequential" | "diverging"`, optional `mid`
  on diverging (default 0), and `legend` at top (default), bottom, left, right or `null` for none. The legend has seven
  colour steps and the scale's two end values; nothing is switched off.

  Rows sharing the typed x and y pair form one cell, aggregated over non-null shade values. A missing pair or an
  all-null group is empty under every aggregate, including count; zero is a cell. Null x or y drops a row with one
  `chart.rule.null-category` warning; a non-finite aggregate drops a cell with one `chart.rule.non-finite` warning.
  All cells absent means no data. At most 1,000 cells and 20,000 input rows; aggregate in the query above those limits.
  `labels` defaults to `none`; `values` writes each cell's formatted value when it fits, using the higher-contrast
  on-fill ink, at full and compact levels. Minimal draws cells only.

  A cell's whole slot, gap included, opens its card: heading `y, x`, then one row naming the shade field and its
  aggregated value, with a ring in the cell's colour. Empty slots have no card (at domains too dense for their frame,
  rounded or floored boxes can overlap; the last containing box wins). Left/Right walk a row, Up/Down the nearest
  cell in the adjacent occupied row, Home/End the row's ends, skipping empty cells. Right at a row's end can reach a
  shortened text; Left from the first shortened text returns to the first row's last cell.

  **Histogram (#1071).** The distribution of one numeric column: `{title?, mark: {type: "histogram", bins?}, encoding: {x, y, color?}}`. Required `x` is a quantitative position (field, optional title, format, unit and axis grid). Required `y` is only `{aggregate: "count" | "share"}`, with no field. Optional `color` is a nominal or ordinal series with a sort. A temporal or nominal x is refused. Every explicit x.scale (linear, domain or log) is refused: the bins' edges alone set the horizontal range. A shade color, authored tooltip, value labels and unequal-width bins are refused.

  Null series and null x rows are dropped with one `chart.rule.null-category` and `chart.rule.null-position` warning respectively; non-finite x values give one `chart.rule.non-finite`. Numeric text is read as a number. No counted rows means no data. By default the target is Sturges' ceil(log2(rows)) + 1, bounded to 5–50. An integer `bins` from 5 to 50 overrides the target. Nice edges may give fewer bins; the last bin includes its upper edge. All series set the edges, including hidden ones. Count ticks are whole numbers; share divides by all shown rows. At most 20,000 rows, eight series and 50 bins; nothing is thinned. `mark_count` counts drawn series/bin segments.

  Bins have gaps and stack in series order, rounding only the outermost segment. The card heads with “from … to …”, with the unit after each edge, then each shown series' count or share, top first; the hovered row is kept when space is short. The full bin interval, gap included, is a pointer target. Left/Right walk nonempty bins in a series, Up/Down adjacent drawn series, Home/End the series' ends. Switches hide series and refit the count axis without moving the edges or changing colours. With no drawn switch (minimal size or a null legend), hidden ids are ignored.

  **Box (#1072).** The spread of one number in each category: `{title?, mark: {type: "box",
  outliers?: "none" | "points"}, encoding: {x?, y}}`. `x` is an optional band (nominal, ordinal or temporal),
  with required `sort` (ascending, descending, null or an explicit list). Without `x`, one box is named after
  the `y` field. `y` is one quantitative position (`field`, optional format, unit, title, axis and scale),
  without aggregation. No color, fields or authored tooltip. A null category drops its row with one
  `chart.rule.null-category`; a null value is a gap, a non-finite value is dropped with one
  `chart.rule.non-finite`, and a nonpositive value on a log scale with one `chart.rule.log-nonpositive`.
  Categories with no values left draw nothing; all absent means no data.

  Each box shows type-7 linearly interpolated quartiles and median. Whiskers end at the lowest and highest
  values inside the inclusive fences 1.5 times the quartile range beyond each quartile. Beyond them,
  `outliers: "points"` (default) draws at most 200 points per box, the farthest first; the card counts all of
  them. `none` draws no points and fits the value axis to the whiskers. Exact columns retain exact statistics.
  An authored domain holds coordinates to its edges without changing card values. At most 50 boxes and
  1,000 drawn outside points across them; above either, `chart.too_many_marks` refuses the chart.
  `mark_count` counts boxes. One series has no legend. The card heads with the category, then Highest inside,
  Upper quarter, Middle, Lower quarter, Lowest inside and Outside points when nonzero; Middle is kept in a small
  card. The pointer on an outside point leads with This point. Left/Right walk boxes, Home/End their ends;
  Up/Down stay. Left stays at the first box. Right after the last box reaches the first shortened-text
  target, showing its full label, when one exists; otherwise it stays at the last box.
  Outside points are pointer targets only.

  **Waterfall (#1073).** Each bar starts where the previous ended. Required `x` is a band (`sort: null`
  keeps first appearance; ascending, descending or an explicit list are also admitted, never by value).
  Required `y` is one quantitative value with `aggregate`; no `fields`, `stack`, `color` or `tooltip`.
  `mark.total` is `end` (default) or `none`; `mark.labels` is `values` (default) or `none`.
  Repeated categories form one aggregate step. Null categories are dropped with one `chart.rule.null-category`;
  all-null measures drop silently; zero steps keep their bars. A non-finite aggregate is dropped; a running level
  beyond float64 ends the sequence before that step, suppresses the total and raises one `chart.rule.non-finite`.
  The opening and total stand on zero in the total colour; rises and falls use the positive and negative theme
  colours, with thin connectors. Labels show each step's own short value with unit only when they fit the bar
  plus 6 px, the plot and earlier labels. The axis always holds zero; log and `zero: false` are refused.
  An authored domain clamps drawing, preserving card values. At most 50 bars, including the total, counted
  before an overflow cut. The three legend keys explain colours and never hide bars. A rise/fall card heads
  with the category, then Increase/Decrease and Running total; opening/total cards have one row.

  **Funnel (#1074).** `mark.type: "funnel"` draws up to twelve stages top to bottom as centred rounded bars
  in series 1, with no legend. Required channels: `stage: {field, type: "nominal" | "ordinal", sort}` and
  `value: {field?, type: "quantitative", aggregate, title?, format?, unit?}`. `count` needs no field.
  Stage sort is ascending, descending, null (input order), or an explicit list. Temporal stages, stage title/axis,
  value fields/stack/scale/axis, x/y/color/tooltip and unknown mark keys are refused by the schema.
  Rows sharing a stage aggregate; null stage names are omitted with one `chart.rule.null-category`, all-null
  aggregates silently omitted, non-finite aggregates omitted with one `chart.rule.non-finite`. A negative
  aggregate refuses the whole chart; zero remains a stage. Thirteen stages refuse with `chart.too_many_marks`.
  Every width is `max(min(6, full), full × (value / largest))`, where full is the span between names and shares;
  when all stages are zero they all take the least width. Names are cut to the smaller of 12 em and half the plot.
  `mark.labels` chooses `"percent_of_first"` (default), `"percent_of_previous"`, or `"value"` (no share).
  Shares round to a whole percent; a nonzero share rounded to zero reads `<1%`. A zero denominator has no
  share text or card row. A quotient beyond the number range has neither and warns `chart.rule.non-finite`;
  a positive quotient too small to be a number reads `<1%` on the picture and card. Wide shares remain in the card.
  Values sit inside bars with 12 px spare width, otherwise after them if room holds them, otherwise in the card.
  At minimal size only bars remain; short rows suppress text. The card heads with the uncut stage name, then
  its value (named by the value title), Of the first step, and Of the step before where defined; the value is kept
  when the card shrinks. There is one pointer target across each whole row, including its name and share.

  **Gauge (#1075).** One aggregate against a required range: `{title?, mark: {type: "gauge", target?,
  bands?: [{to, tone}]}, encoding: {value}}`. `value` is quantitative, with required `aggregate` (`sum`,
  `mean`, `min`, `max`, `count`) and `scale: {domain: [lo, hi]}`; `field` is required except for `count`.
  Optional `format` and `unit`; no `fields`, `stack`, channel title, axis, `color` or authored tooltip.
  The 240° arc is open at the bottom, in series 1, over a faint track. An out-of-range value is drawn at
  the end, with its true number in the centre and card. Null aggregates and empty data draw no arc.
  Non-finite aggregates or an overflowing domain span draw no data and warn once (`chart.rule.non-finite`).
  Up to four bands use `good`, `warn` or `bad`, reading Good, Watch or Bad. Their ring follows the document's
  order, from the greatest previous `to` to this `to`, clipped to the domain; empty intervals are skipped.
  Bands may stop short of the end. The first band whose `to` is at least the clamped value supplies the
  word below the number: a border belongs to the lower band. A target draws a line at its clamped value.
  The save refuses a band whose `to` is not above the scale's low end and at most its high end, a `to` not
  greater than every earlier `to` inside the domain, and a `target` outside the domain. Bands that stop short
  of the end are valid: a value past the last `to` has no zone and no word. The legend is keys only, including
  Target even without bands: no switches or keyboard stops.
  At small frames the ring and target drop if their fitted radius would be below 16 px; minimal has no text.
  The card heads with the chart title and rows Now, optional Target, then every band's word and `to` value,
  units once per value; a reduced card keeps Now. The pointer finds it over the arc's picture box and the
  full drawn end labels, bounded by the plot. One semantic mark, not a measured cap.

  **Radar (#1077).** Compare series on 3 to 12 category axes, clockwise from 12 o'clock, using one
  radial scale from zero: `{title?, mark: {type: "radar", fill?: boolean}, encoding: {theta, r, color?}}`.
  `theta` is a band (`field`, nominal/ordinal/temporal `type`, required `sort`: null, ascending,
  descending or explicit list; optional temporal `format`). `r` is one value (`aggregate`, `field`
  except with count, optional `format` and `unit`). `color` is an optional series with required `sort`
  and optional `legend` (top, bottom, left, right, or null). No channel title, axis, wide `fields`,
  stack, authored scale or tooltip. Use a bar for more axes or series, or negative values.
  Rows aggregate per (axis, series). Null axes or series are skipped with one `chart.rule.null-category`;
  null cells have no point, and non-finite aggregates are omitted with one `chart.rule.non-finite`.
  An all-null axis remains a spoke. Missing points join their neighbours. Three or more points have
  a polygon fill at 14% and an outline; two have a line; one has its dot. `fill: false` removes fills.
  The model refuses, in order: a negative aggregate (including hidden series), `chart.rule.negative-part`
  — “This chart cannot show negative values.”; over six series, `chart.too_many_series`
  — “Too many series to draw (N, the limit is 6). Group the smaller ones in the query.”; fewer than
  three or over twelve axes, `chart.rule.radar-axes` — “A radar needs 3 to 12 axes, and this one has N.”
  No axes or no non-null cells is no data. The semantic cap is 72 points (not measured), unreachable
  beyond those earlier refusals; the shared 20,000-row cap applies before aggregation.
  A switch legend appears for multiple series. Hidden series keep their colours and entries; the rings
  refit to visible values. At minimal, all series draw without a legend. The card heads with the axis
  and lists visible series with a value there, in data order; the hovered row is bold and kept when
  space is short. There are no value labels.

  **Treemap (#1078).** A whole broken into nested parts by size: `{title?, mark: {type: "treemap",
  labels?: "none" | "names" | "names_values"}, encoding: {path, size, color?}}`. `path` is one to three
  `{field}` levels, each a non-null column; numeric levels use their plain string as the name. `size` is
  one quantitative value with required `aggregate` (`sum`, `mean`, `min`, `max`, `count`), `field` except
  for count, optional `format` and `unit`. No axes, scales, stack, `fields`, channel titles or authored tooltip.
  Rows sharing a typed path form a leaf; with series colour, each distinct colour value splits that path.
  Null path or series values are left out with one `chart.rule.null-category`; all-null measures silently
  leave no leaf. Non-finite aggregates are left out with one `chart.rule.non-finite`. A negative aggregate
  refuses the whole chart (`chart.rule.negative-part`: "This chart cannot show negative values."). Zero
  leaves keep their series and colour but draw no cell; all zero or absent leaves mean no data.

  Nested squarified rectangles run largest first, ties by name, with no headings or inset between levels.
  Neighbouring cells have the theme gap. Every positive leaf keeps at least a one-pixel cell; in dense small
  frames these can overlap and consume the gap. ArrowRight reaches every leaf even when pointer space is shared.
  Without `color`, the first level's values supply series colours in first-appearance order. A series `color`
  (`field`, `type: "nominal" | "ordinal"`, `sort`, optional `legend`) colours leaves by that field; a shade
  (`field`, `type: "quantitative"`, `aggregate`, sequential or diverging `scale`, optional `mid`, `legend`)
  colours each leaf by its aggregate of that measure. A null shade has the faint grid colour. At most eight
  series and 500 positive leaves, inherited rather than measured here; 20,000 input rows as for other types.
  The series legend explains colours and never switches or takes keyboard focus; shade shows the scale legend.

  `labels` defaults to `names_values`: whole names and formatted values with unit, only when each fits its cell
  with the specified room; `names` omits values, `none` omits both. Minimal has no labels. A cell's card heads
  with the levels above it joined by ` / ` (no heading with one level), then the leaf's name and value, then
  Share of all and the true percentage across positive leaves. The layout floor never changes that share;
  a positive ratio that underflows reads `<1%`. A reduced card keeps the value row. Hover or focus rings the
  drawn cell and dims other series. Clear gaps have no target; overlapping cells give the last containing box.
  Left/Right walk all cells in layout order, Home/End their ends, Up/Down stay. Right after the last cell
  reaches shortened text if present, otherwise stays.

  **Sparkline (#1076).** One measure over ordered `x`, without axes, title or legend at any size:
  `{mark: {type: "sparkline", last?: "none" | "dot" | "value", fill?: boolean}, encoding: {x, y}}`.
  `x` is the line's band or position, without `title`, `axis` or `scale`; `y` is one value, without
  `fields`, `stack`, `title` or `axis`. There is no `color` or `tooltip` channel. Defaults are `last: value`
  and `fill: true`: a fade under the line, an end dot and the last value after it. `dot` omits the text;
  `none` omits both. A null y is a gap; a null x or non-finite value is not a point, with one warning per kind.
  Rows at the same x aggregate by y's aggregate. Marks count the non-null points.
  The first and last non-null points span the plot's edges; one point sits at the right edge, without a line.
  The value scale spans the data's lowest to highest; a flat series sits at the middle. An authored domain
  is used exactly, `zero: true` includes zero, and a log scale uses the line's scale (values at or below zero
  are not drawn). The last value is written only when the frame is one text line high and the line retains
  at least half the frame width after the value and its gap. The dot remains at every size, smaller when
  the frame cannot hold the theme's dot. The value starts clear of the dot's ring.
  A value's unit follows the value; a number x's unit follows x in the card heading, nowhere else.
  The crosshair follows the nearest x, or the point selected by the arrow keys. Its card shows that x,
  the selected value, Last, Highest and Lowest; a reduced card keeps the selected value. Inherited limits:
  10,000 rows, 2,000 points in full and then thinned (not measured for sparkline); thinning preserves gaps
  and each pixel column's first, lowest, highest and last point.

  **On every family's shapes, except where an item names its families (#989):**
  - `y.fields`, on bar, line and area only (the bar's value channel likewise): 2 to 8 `{field, title?, unit?}`, each
    field a series in the list's order; it replaces `field`, and `color` is then refused (the fields are the series).
    With `aggregate: "count"` neither is written. Scatter's and a box's `y` are positions: one `field`, no `fields`, no
    `aggregate`.
  - `unit`: at most 16 characters, written after a value (`3.7K kWh`); on the value, on a field entry, on a
    quantitative position (scatter's `x` and `y`, and a box's `y`, among them) on a pie's `theta`, on a radar's `r`, and on a tooltip detail.
    On a sparkline it follows only values and the card's number x. On a value axis or a number axis it also follows that axis's title, never a tick.
  - `encoding.tooltip` (bar, line, area, scatter and combo only): at most 6 details `{field, title?, format?, unit?}`, carried on each mark for the tooltip to
    show (not on a funnel or gauge; not on a treemap or radar: their cards are the type's own).
  - `scale: {domain?, type?: "linear" | "log", zero?}` (not on a pie, a histogram's x, a sparkline's x or a radar's r) on the value and on a quantitative position (not on a funnel's value or a treemap's `size`; a gauge requires only `{domain: [lo, hi]}`). `zero: true`
    makes the axis hold zero; a bar's, an area's and a waterfall's value always holds it (`zero: false` is refused by their
    schema), a line's does not by default, nor either axis of a scatter nor a box's value. `type: "log"` is admitted on an unstacked bar,
    on a line or a sparkline's value, on both axes of a scatter and on a box's value; a value at or below zero is then not drawn (`chart.rule.log-nonpositive`,
    §6.1). A shape inside a layer object is judged by that layer's mark (bar and area hold zero, line and point do
    not; log is refused on an area), any other by the chart's family.

  **The skeleton's shapes (#1050):** `shade` (above) and the other channel shapes: `size`
  `{field, range?}` (a mark's diameter by a numeric field, `range` two numbers from 4 to 64, increasing:
  `chart.size.range_invalid`), `count` `{aggregate: "count" | "share"}` (no field) and `level` `{field}` (a column
  that is not nullable: `chart.category.nullable`). Scatter uses `size` (#1062), treemap uses `level` (#1078); no family's schema uses `count` yet.

  The save judges a chart in two layers, in order; a document that fails one is not judged by the next. Each
  refusal is `visualization.validation.config_schema_invalid` with `details.renderer` `chart`, and its message never
  echoes document text — the failure's `path` says where.
  1. **The schema** — `details.reason` `schema`, with the failing `keyword` and its JSON `pointer`.
  2. **The save rules** over the document and the contract the chart reads (the pinned transform's output, else the
     one input's columns) — `details.reason` is the code in the table below.

  A save never draws the chart (the js-rendered record's O-12): the chart engine draws only in the test check (§3.4)
  and in the browser. The write response — REST and the MCP tools, create and update — carries no `warnings`: a
  document the two layers accept is drawn as written.

  | `details.reason` | Layer | When |
  |---|---|---|
  | `schema` | schema | the document fails the served schema (`keyword`, `pointer`) |
  | `chart.inputs.cardinality` | save rules (also the schema) | no transform and not exactly one input |
  | `chart.transform.output_unknown` | save rules | a transform whose output contract is not known |
  | `chart.field.unknown` / `chart.field.binary` / `chart.field.null_type` | save rules | an encoded field that is not a column / is BINARY / is NULL-typed |
  | `chart.measure.not_numeric` | save rules | a value field, a `quantitative` position, a `shade` (with every aggregate, `count` too) or a `size` on a non-numeric column |
  | `chart.category.type_mismatch` | save rules | a `temporal` band or position on a column that is not DATE or TIMESTAMP |
  | `chart.category.nullable` / `chart.color.nullable` | save rules | a nullable band or `level` / series column |
  | `chart.scale.domain_normalize` / `chart.scale.domain_invalid` | save rules | a `scale.domain` on a normalized stack / not increasing or not finite, or without zero where the axis holds zero (a bar's or an area's value, or `zero: true`) |
  | `chart.scale.log_unsupported` | save rules | `scale.type: "log"` on an area or waterfall, on a stacked or normalized value, or beside `scale.zero` (fix: a linear scale, or an unstacked bar, a line, a sparkline or a scatter) |
  | `chart.scale.domain_log` | save rules | a log scale whose `domain` is not greater than 0, increasing and finite |
  | `chart.shade.mid_invalid` | save rules | a `shade`'s `mid` that is not a finite number (`1e400` reads as infinity) |
  | `chart.size.range_invalid` | save rules | a `size`'s `range` that is not increasing |
  | `chart.bands.outside_domain` | save rules | a band's `to` not above the scale's low end and at most its high end (`1e400` reads as infinity; an end at the low end covers no span) |
  | `chart.bands.not_ascending` | save rules | a band's `to` not greater than every earlier band's `to` inside the domain (equal included) |
  | `chart.target.outside_domain` | save rules | a `target` below the scale's low end or above its high end (an end is allowed) |
  | `chart.format.normalize_percent` / `chart.format.currency_unknown` | save rules | a normalized stack whose format is not `percent` / an unknown currency code |
  | `chart.bindings.mismatch` | save rules | `bindings` present and not the derived map |

  The product's pages draw charts with its own chart engine (§6.4, #987).
- **`table`** — `columns`: a non-empty array (at most 64) of `{label, values, format?, align?}` — `label` a
  non-blank string of at most 120 characters, `values` the placeholder a binding fills, `format` one of `text`,
  `number`, `integer`, `percent`, `date`, `datetime`, `align` one of `left`, `center`, `right`; `page_size` an
  integer 1–1000.
- **`kpi`** — `value` (the placeholder a binding fills), optional `format` one of `number`, `integer`,
  `percent`, `currency`, or `currency(XXX)` (three capital letters, an ISO 4217 code — the chart's form; the
  bare `currency` is kept for older documents and means `currency(USD)`), optional `unit` (at most 16
  characters), optional `comparison` `{label, value}`.
  A KPI has no label of its own: its card heading titles it (the occurrence's `presentation.title`, else the
  pinned visualization's `display_name`); `comparison.label` still names the comparison line (#475, owner ruling).
  A stored KPI body carrying `label` keeps rendering with that key ignored, but is refused at its next write or
  release with `visualization.validation.config_schema_invalid` at `details.failures[].path` = `config.label`
  (the renderer-schema path is `label`).

#### 2.1.3 Test cases

Each case has a unique non-blank `name`, `fixtures` with rows for EVERY input — each row an object of the input's
columns, every value a scalar, no null in a non-nullable column — and at least one assertion from a closed
vocabulary ([Enumerations §32](enums.md)): `rendered`, `mark_count` (`equals` — the marks a chart draws, counted
by its type: for a bar the distinct category × series cells with a non-null value; every type's count is the
visualization tools' `tests` description, mirrored in [MCP server §6.2.52](mcp-server.md#6252-visualizations_create)), `no_console_errors`, `text_visible` (`text`), `no_data`,
`value_visible` (`text`). An unrunnable case is
`visualization.validation.test_case_invalid`. Fixture VALUES are judged by the transform engine's type gate when
the case runs; a `DECIMAL` is a JSON number on the wire (type-system §3), so write `10.5`, not `"10.5"`.

### 2.2 Dashboard

```json
{
  "display_name": "Revenue overview",
  "description": "",
  "parameter_set": { "name": "finance/parameters/reporting_period", "version": 1 },
  "sources": [
    { "name": "revenue_source", "pipeline": { "name": "finance/pipelines/monthly_revenue", "version": 7 },
      "parameters": { "year": { "parameter": "year" }, "currency": { "value": "USD" } } }
  ],
  "visualizations": [
    { "name": "revenue_chart", "type": "visualization",
      "visualization": { "name": "finance/visualizations/monthly_revenue", "version": 3 },
      "inputs": { "revenue": { "source": "revenue_source" } }, "timeout_seconds": 120 }
  ],
  "groups": [ { "name": "overview_group", "type": "group", "members": [ "year", "revenue_chart", "refresh_button" ] } ],
  "actions": [ { "name": "refresh_overview", "type": "refresh", "scope": "targets", "targets": [ "revenue_chart" ], "initial": true } ],
  "action_controls": [ { "name": "refresh_button", "type": "action_control", "action": "refresh_overview", "label": "Apply" } ],
  "parameter_scopes": { "year": [ "overview_group" ] },
  "parameter_state": { "dashboard": { "visible": "inherit", "enabled": "inherit" },
                       "parameters": { "currency": { "visible": "force_false" } } },
  "outgoing_overrides": { "revenue_source": { "currency": { "value": "USD" } } },
  "layout": { "parameter_set": { "position": "left" }, "parameter_placements": { "year": { "group": "overview_group" } },
              "grid": [ { "name": "revenue_chart", "x": 0, "y": 0, "w": 6, "h": 4 } ], "columns": 12 },
  "timeouts": { "refresh_seconds": 300 }
}
```

(The document as submitted also carries its `name`, e.g. `"finance/dashboards/revenue_overview"`.)

| Field | Rule |
|---|---|
| names | The occurrences', groups', actions' and action controls' names and the pinned set's parameter names share ONE namespace (D15): an object name is `[a-z][a-z0-9_]{0,63}`, and no two share a name across kinds (`dashboard.validation.duplicate_name`). Sources are unique among themselves. Every object carries a `type` that matches its list ([Enumerations §34](enums.md)) |
| `parameter_set` | Optional: at most one pinned set version (D40); a DRAFT is accepted here, the release requires it RELEASED. A pinned version whose picker reads the end user's id on an H2 datasource, or cannot be read there, is refused (`dashboard.validation.body_invalid`, `details.reason` `end_user_unsupported`, naming the parameter and the datasource; #1135) |
| `end_user_lookup` | A closed object `{"template":{"id":"people/search.sql","version":2},"datasource":"accounts"}`. Required when a source or picker reads the end user. Omit it when all pins resolve as nonreaders. The exact SQL template and its imports use a datasource visible to the dashboard's workspace. |
| `sources[]` | A pinned live pipeline version (DRAFT or RELEASED during authoring; RELEASED at release/import, `dashboard.validation.source_not_released`) that must pass the read-only rule, child pipelines included (`dashboard.validation.source_not_read_only`, D38). `parameters` binds each pipeline parameter EITHER to a set parameter (`{"parameter": …}`) OR to a literal (`{"value": …}` — a scalar or a list of scalars); every REQUIRED pipeline parameter is bound, here or by an outgoing override (`dashboard.validation.parameter_unbound`). The reserved name `end_user_id` is never bound here: the runtime supplies it (§5.5, #1124), so a binding is refused (`dashboard.validation.body_invalid`, `details.reason` `end_user_bound`) and a required `end_user_id` is never reported unbound |
| `visualizations[]` | An occurrence of a pinned visualization version (a DRAFT is accepted here); `inputs` maps EVERY input of that visualization to a source (`dashboard.validation.input_unbound`), whose caller output columns must supply each input column by name and type (`dashboard.validation.input_contract_mismatch`, naming the column). `timeout_seconds` is 1–900 |
| `groups[]` | Containers for composition and action scope, never a name or evaluation scope (D47). A member is an occurrence, a group, an action control or a set parameter; nothing belongs to two groups and no group contains itself |
| `actions[]` | A refresh action: `scope` `all` (no targets) or `targets` with a non-empty list of occurrence names (D55, D57); `initial` marks the actions bootstrap invokes (R22). `dashboard.validation.empty_targets`, `dashboard.validation.target_not_visualization` |
| `action_controls[]` | A control bound to an `action`. Without `parameter` it is a button — an explicit action; with `parameter` it binds the committed change of that parameter's control — an automatic action (D42), refused on a PARENT parameter, one with dependents in the pinned set (`dashboard.validation.parent_action_binding`, R2) |
| `parameter_scopes` | Parameter → the groups its change makes stale (D41). A declared scope must include every group that consumes the parameter — directly, or through a parameter that depends on it (`dashboard.validation.scope_omits_consumer`); an absent parameter is unscoped |
| `parameter_state` | Hide/show and enable/disable overrides, dashboard-wide and per parameter: `inherit`, `force_true`, `force_false` ([Enumerations §36](enums.md), D20). A forced-hidden parameter's value is still submitted (D23) |
| `outgoing_overrides` | Per source, per pipeline parameter, the literal the pipeline receives whatever the control showed (D23). An override of `end_user_id` is refused (`dashboard.validation.body_invalid`, `details.reason` `end_user_overridden`, #1124) |
| `layout` | The whole set's region (`left`, `right`, `top`, `bottom`), per-parameter placements into a group or a region, and the `grid` in 12-column units: every occurrence has exactly one grid item; an action control is placed exactly once — a grid item or a group membership; a group at most once; each item fits the 12 columns. Below `breakpoint_px` (640 when absent), measured on the board's own host width, every item spans the full width in grid order; a 0-wide host holds the stored grid until it is laid out (`dashboard.validation.layout_invalid`) |
| `timeouts.refresh_seconds` | 1–900 — the executor tier's cap (the spec's §9.6) |

A reference that names nothing — a member, a target, a control's action, a placement, a scope's group, an
override's source or pipeline parameter — is `dashboard.validation.unknown_object`; a pinned visualization,
pipeline or set version this workspace does not hold is `dashboard.validation.dependency_not_found`. The rules run
whole at save, again at release, and against the pinned dependencies' current state whenever the runtime serves
the dashboard. An import, and the restore of a DISCARDED version, judge a document by today's rules: a document saved before
#1124 that binds or overrides `end_user_id` is refused with the same two reasons (the restore names the dashboard and
the version) and nothing lands.
`dashboards_validate` and the REST validate route answer `reads_end_user: true` when a source's pinned release
declares `end_user_id`, or (#1135) a picker of the pinned set binds `:end_user_id` in its query
([REST §23.2](rest-api.md)). When the set's queries cannot be read — a pin or an import that does not resolve, a
template that names the key in an expression — and no release declares the name, the answer is unknown and the member
is omitted.

The lookup query binds `:search` as its only parameter, includes `ORDER BY`, and returns exactly two text
columns named `value` and `display_value` in either order. Use `value` for the exact id the host sends and
`display_value` for the name the author can choose. A bound read-only trial checks the column metadata even
if it finds zero rows. Full validation applies on save, validate, release and restore. A released historical
reader without a lookup can still run with an admitted id. A released dashboard's ordinary execution can
continue if its lookup fails and its other dependencies remain healthy.

**H2 does not receive the end user's id (#1135).** A picker whose query reads the end user's id is unsupported on
every H2 datasource. H2 writes its own driver trace, outside the application's logging, and that trace can quote a
bound value; whether it traces depends on how the database was opened, so no H2 form (memory, file, bare path or
network) receives the id, and no URL setting or operator switch enables it. The rule is read per template-backed
source, over that source's exact pinned closure and its own datasource: one PostgreSQL reader does not make an ordinary
H2 sibling unsupported, and a constants or unsourced control needs no check. A source on H2 whose query cannot be read
is refused too, with its own reason, because it cannot be shown not to read the id.

- Creating or updating the set (REST and MCP) refuses such a picker before any trial query:
  `parameter.validation.end_user_unsupported` at `parameters[i].source.datasource`, `details.reason` `reads_end_user` or
  `undecided`, with the sentence "This picker reads the end user's id. H2 does not support that. Use a supported
  datasource for this picker." The same refusal stops the set's release, the restore of a discarded version, the REST
  import (before any bundled template is written) and a promotion's receive; nothing is written.
- The dashboard's validate reports a pinned set version that holds such a picker (above), and its `reads_end_user`
  fact keeps its own meaning: a reader is still a reader.
- A version stored before this build still serves its other pickers. The affected picker fails its own field with
  `pipeline.node.query_execution_failed` and no options, without running its statement, and the dashboard's refresh
  is refused (`dashboard.validation.body_invalid`, `selections_invalid`). The database layer refuses any H2
  statement that carries the id as a last line of defence ([Observability §3.4](observability.md)).

Move the picker to a supported datasource in a new set version and re-pin the dashboard. §5.7's inventory lists the
stored versions this affects.

### 2.3 Bounds

The readers check each collection's bound BEFORE they read its members (`*.validation.body_invalid` with
`details.reason` `too_many`, or `too_large`, and `details.config_key`): visualizations per dashboard, test cases per
visualization, fixture rows per case, `config` bytes, bindings and inputs per visualization, and columns per
input —
[Configuration §3.33](configuration.md). A renderer configuration nests at most 32 levels and a literal at most 2,
checked by a bounded walk. The end user's id is bounded at the runtime, not in the document: 1 to 256 visible ASCII
characters, sent once (§5.5).

---

## 3. The lifecycle

Both families follow [Versioning §3.5](versioning.md#35-the-lifecycle-table) exactly: an authoring create lands
version 1 as a DRAFT with no current version; the first change after a release opens the next version as a DRAFT
(copy-on-write; an identical write changes nothing); every write, release, discard and purge carries the
`body_hash` the caller based it on and is refused `*.version.conflict` when it is stale; a release flips the DRAFT
and moves the pointer; a RELEASED version is discarded, never purged, and can be restored; the pointer can be
switched to any live version this deployment's posture admits. The hash is computed by the database over the
stored JSON, so key order and whitespace never change it. A promotion receiver refuses every authoring write
(`*.authoring.disabled`) and still imports and switches. **The lifecycle verbs audit** (#332): the five human
verbs and the release each write their `dashboard.*` (and cascaded `visualization.*`) event — enums.md §15's
rows — beside the transfer pair's, the pipelines mould's audit with nothing riding the row but ids, names,
versions and counts.

### 3.1 Releasing a visualization

In this order, in ONE transaction for the last three steps: the DRAFT declares at least one test case
(`visualization.release.tests_missing`); the §2.1 rules pass against the pin as it is now; the transform pin is
RELEASED — or a DRAFT released with the visualization when the caller's release plan selects it ([Versioning §5.3](versioning.md#53-release-lock);
since #876 a bare `release_pinned_templates` is refused 428 `visualization.release.plan_required`), otherwise `visualization.release.dependency_not_released` naming the pin; the
release evidence passes — the agent's GREEN run for this exact content and the server's mechanical check (D56;
`visualization.release.tests_stale`, `visualization.release.tests_red`, `visualization.release.mechanical_failed`).
The gate is installed (#352, §3.4): in the release's one transaction it re-reads the exact DRAFT under a row
lock (a candidate whose draft moved underneath it is `tests_stale`), judges THE LATEST run of the version — none
`tests_missing` (reason `no_runs`; an OPEN session — a start never submitted, or a session opened after a GREEN run — `run_open`: a start without a verdict is not evidence), EXPIRED — written, or a RUNNING row past its deadline that no read swept — or for another hash `tests_stale`, RED or INCOMPLETE `tests_red` — and re-runs the
mechanical check against the current pins (`mechanical_failed`, whatever an earlier GREEN recorded). A refusal
leaves no partial release: the version stays DRAFT and no template is cascaded.

A version that a live (DRAFT or RELEASED) dashboard version pins is never discarded or purged, and a visualization
with any pinned version is never purged whole — `visualization.version.pinned`, `details.pinned_by` naming the
dashboards. This guard lives in the visualization module and counts LIVE dashboard versions only, which is complete:
an entity purge is legal only while the visualization's only version is a DRAFT, and a DISCARDED dashboard version can
never have pinned such a visualization (a RELEASED dashboard pins only a RELEASED visualization, and a RELEASED version
never returns to DRAFT). #320 (Versioning §3.5.3) guards the OTHER direction — the things a dashboard or a visualization
pins: a pipeline release a dashboard source pins is refused `pipeline.version.pinned` (`referencing_dashboards`), a
parameter set a dashboard pins `parameter.in_use`, a transform template a visualization pins `template.in_use`
(`referencing_visualizations`). **Restoring a DISCARDED dashboard version re-judges its dependencies against today's state**
(a DISCARDED version protects nothing, so its pins may have been discarded meanwhile) and is refused
`dashboard.validation.dependency_not_found` naming the dead pin; only the dependency failures block a restore.

### 3.2 Releasing a dashboard

The §2.2 rules pass against the dependencies' current state; the pinned set version is RELEASED; every pinned
visualization version is RELEASED — or, when the caller's release plan selects it (D61; since #876 a bare
`release_pinned_visualizations` is refused 428 `dashboard.release.plan_required`), a DRAFT pin is released through the
visualization's own release (§3.1, its gate included) in the dashboard's transaction, the
dashboard's flip last, so a stale hash rolls every cascaded release back. Anything not released is
`dashboard.release.dependency_not_released`, `details.dependencies_not_released` listing each. Each DRAFT the plan
selects, anywhere in the closure, is released through its own family's release, gate included.

### 3.3 Export and import

An export is the CURRENT release's envelope: `{"visualization": …, "templates": […], "manifest": {…}}` — the transform
pin's templates travel with it, read without the template lens — and `{"dashboard": …, "visualizations": [each pinned visualization's envelope],
"manifest": {…}}`, whose manifest names the pinned pipelines and set by reference: a dashboard assumes they were
promoted first (D61's order: templates, parameter sets, pipelines, visualizations, dashboards). The manifest carries
`evidence: null` until the test sessions land (L4) — the exported release's evidence summary rides it from then on,
and an importing deployment records `imported_with_evidence` on its audit row verbatim. An import lands the
templates, then the visualizations, then the dashboard, each at its exported version with its exported id; the
envelope's shape is judged before anything lands, the lifecycle fields beside a body are ignored by name and any
other unknown key refuses; the same version with the same hash is a no-op; a pin the target lacks is
`visualization.import.missing_template` or `dashboard.import.missing_dependency`; an id another artifact on the
server holds is `*.import.id_taken` — never re-issued (C29).

**What the artifact pins travels unlensed** (the owner's ruling of 2026-10-02, #344; [Auth §11A.1](auth.md#11a1-the-404-rule)'s lens
clause): the promoter lens decides whether a visualization or dashboard exports at all — a hidden one is the absent
`404` — never what its envelope carries. A dashboard's pinned visualizations ride whatever the visualization lens says,
and each one's templates whatever the template lens says; the same holds for a promotion batch.

**The import is ONE transaction for a dashboard** (the L1c-b round, F1): templates → bundled visualizations → the
dashboard inside one transaction, so a refused dashboard leaves NOTHING landed — the visualization import keeps the
parameter-set mould's accepted shape (templates then the artifact, each idempotent). The dashboard import's audit
carries one `visualization.imported` row per LANDED bundled visualization, each naming its id, its version and its
own envelope manifest's evidence flag — nothing landed is unaudited. **A landing is judged by the RELEASE rules**
(O2): an import lands RELEASED, so a pin that exists here but is not RELEASED — a draft, or a discarded version —
refuses with the family's release code (`visualization.release.dependency_not_released` /
`dashboard.release.dependency_not_released`); a pin this deployment lacks stays the import lens' precise code.
The two codes keep their spelling under the release-dependencies record's §14 code switch (#517); their `details` move
to the shared blockers shape (`{root, blockers, blockers_truncated}`, rest-api §5.10) when each family's release
participant lands (#520, #521) — until then a landing refusal keeps its current details (`pins_not_released` for a
visualization, `dependencies_not_released` for a dashboard).
**The envelope's arrays are count-bounded** (O7): at most `datapipelines.visualization.max-visualizations-per-dashboard`
entries in a dashboard's bundle or a template closure, refused `body_invalid` with `reason: too_many` before any
member is parsed. **On the import surfaces the ceiling is AGGREGATE (the L1c-c round):** the same value also caps
each whole envelope array — an ADDITIONAL ceiling on top of the per-document bound the key's name describes, not a
consequence of it; an envelope over it refuses WHOLE, one refusal naming the configured key and the count, nothing
landed. **Promotion has no arm ceiling (#523, O19):** a promotion step carries ONE dashboard (or one visualization),
and the per-dashboard document ceiling is judged on that document by its reader, as on save.

**The verb is a workspace-admin's, by the owner's ruling (2026-09-29, the `api_key.bind` cells):** the import lands
RELEASED with no evidence re-run — the D56 promise traveled WITH the exported release, and an authoring deployment
never re-runs it — so an author never holds `visualization.import` / `dashboard.import`. The promotion receiver
lands promoted artifacts through the WIRE, never through the import verb, ONE STEP per object ([Versioning
§10.4](versioning.md#104-promotion-as-steps), #523): a step's entries are the versions' payloads (never the
envelopes), bound through the same strict readers (the bounds hold on receive as on save) and saved in that step's
own transaction. **A dashboard's pins travel as steps of their own** — each pinned visualization, and each template
and parameter set it pins, is sent before the dashboard, so the dashboard's step finds them stored; the steps
already saved stay when a later one is refused. A lookup's template and libraries are such steps, and its datasource
must be on the target already ([Versioning §10.5](versioning.md#105-datasource-pre-validation)). An export is
lensed BEFORE it is built — a visualization or dashboard the promoter lens hides is the same 404 an absent id gets.

**A dashboard with an end-user lookup carries its templates (#1234).** Its export adds three members, and an export
without a lookup has none of them: `templates`, the lookup's template and every library it imports, each at the exact
released version it pins; `manifest.template_pins`, the same list as `{id, version}`; and `manifest.datasource`, the
NAME of the lookup's datasource. The datasource is local to each server: its address, its credentials and its rows
never travel. The server that imports the dashboard needs, in the importing workspace, the pinned pipelines and set,
and a datasource of that name, granted to it, whose tables the lookup's SQL can read. One real export, its
`visualizations` and the libraries' other members shortened:

```json
{
  "dashboard": { "id": "a27be0d8-79a8-495a-8d9f-b6a84d622c64", "name": "dltx/boards/people", "version": 1,
                 "end_user_lookup": { "template": { "id": "dltx/lookup/people.sql", "version": 1 }, "datasource": "dltx-customers" } },
  "visualizations": [],
  "templates": [
    { "schema_version": 1, "id": "dltx/lookup/people.sql", "engine": "freemarker", "type": "sql", "dialect": "POSTGRES",
      "display_name": "people.sql", "description": "", "is_library": false, "version": 1,
      "body": "SELECT CAST(account_id AS TEXT) AS value, display_name AS display_value FROM accounts WHERE <@by_name.match/> OR <@by_id.match/> ORDER BY display_name, account_id",
      "body_hash": "9c131a5ee14788cd863768e80f622d3f5d24046457e9b5efb9e4b23dcb1fce17",
      "imports": [ { "id": "dltx/lookup/by_name.sql", "version": 1, "alias": "by_name" },
                   { "id": "dltx/lookup/by_id.sql", "version": 1, "alias": "by_id" } ] },
    { "id": "dltx/lookup/by_name.sql", "version": 1 },
    { "id": "dltx/lookup/by_id.sql", "version": 1 },
    { "id": "dltx/lookup/search.sql", "version": 1 }
  ],
  "manifest": {
    "dashboard_id": "a27be0d8-79a8-495a-8d9f-b6a84d622c64", "dashboard_version": 1,
    "dashboard_body_hash": "aaf903cf33ae7d100c7bea0ee0b3ca943ab16f9d29003d64d914120a4544c178",
    "exported_at": "2026-12-10T14:00:30.394189412Z", "evidence": null,
    "visualization_pins": [ { "name": "dltx/charts/first", "version": 1 }, { "name": "dltx/charts/second", "version": 1 } ],
    "pipeline_pins": [ { "name": "dltx/pipelines/reads", "version": 1 } ],
    "parameter_set_pin": null,
    "template_pins": [ { "id": "dltx/lookup/people.sql", "version": 1 }, { "id": "dltx/lookup/by_name.sql", "version": 1 },
                       { "id": "dltx/lookup/by_id.sql", "version": 1 }, { "id": "dltx/lookup/search.sql", "version": 1 } ],
    "datasource": "dltx-customers"
  }
}
```

Both libraries import `search.sql`, which is one entry: a template is listed once however many import it.

**What its import reads.** Two places may hold a template: the envelope's own `templates` and each visualization's.
Either may supply what the other's document needs, and a template already released in the workspace needs no copy. The
manifest is a list for a reader and decides nothing: leaving it out, adding to it or reordering it changes no answer.
Every entry of the envelope's own `templates` is an exact `{id, version}` that the lookup or a bundled visualization's
script reaches; the first that is not is refused `400 dashboard.validation.body_invalid` at `templates[i]`. A
visualization's own list stays open: an extra entry there is imported as before. A dashboard WITHOUT a lookup ignores
a top-level `templates` altogether.

**The order it is judged in.** The envelope's shape, the bounds and each entry's pin; then what the lookup needs and
does not have (`400 dashboard.import.missing_dependency`, or `409 dashboard.release.dependency_not_released` for a
version here that is not RELEASED, at `end_user_lookup.template`), a damaged or conflicting copy of it
(`409 template.version.conflict`); then the first unrelated entry; then the templates, the visualizations and the
dashboard by the rules above; then the lookup's query, run once for at most two rows against this server's
datasource. Until that query has answered nothing is written, and a refusal before it never opens the datasource.

**The order it is written in.** One transaction, under the workspace's writer guard: the templates, a library before
what imports it and otherwise in the order supplied (the envelope's own first), then the visualizations, then the
dashboard. The datasource, its grant and every template the query read are checked again inside it: a change since the
query is `400 dashboard.validation.body_invalid` (`end_user_lookup_changed`), a grant that went is
`400 dashboard.import.missing_dependency`, and either one takes the whole bundle back. A template supplied in two
versions serves the one that landed first; one that already serves a version here keeps it. Importing the same envelope
again changes nothing.

### 3.4 The test sessions and the evidence (#352, the spec's §11)

A visualization's release needs evidence: an agent's run of the saved test cases against the exact draft content
plus the server's own mechanical check. The backend is this section (#352); the workflow on the wire — the routes,
the preview page, the upload and the two tools — is §3.4.1 (#353).

- **A session** (`tests.cases`' run) pins workspace, artifact, version, body hash, the case inventory and the
  actor; it opens over the artifact's WORKING version and lives for `datapipelines.visualization.session-ttl-minutes`
  (60, [Configuration §3.33](configuration.md)). At start the server mints a **preview capability** — 32 random
  bytes, base64url, stored hash-only — which is the future preview page's only credential (§11.2 of the spec); it
  is revoked by the submit and by expiry.
- **A submission** answers every case by name with `green` or `red` and bounded per-case notes (≤ 2,000
  characters); the environment field set is CLOSED (`theme`, `viewport`, `browser`, `locale`, `renderer_version`,
  each ≤ 120 characters) and is the agent's REPORT, never a server measurement. Unknown or duplicate case names
  refuse; an omitted case lands the run `INCOMPLETE`; any `red` verdict — or a mechanical failure — lands `RED`;
  GREEN requires every case green AND the mechanical check passing at submit.
- **The mechanical check** (§11.3, D56 (b)) is server-run, no browser, sub-second: the renderer's schema (for a
  `chart` the served v1 JSON Schema, the save's first layer re-run over the stored body — §2.1.2), every binding's
  resolution and renderer-specific type rules (a chart's bindings are field to field, so only the contract check
  runs; its field types are the save rules'), every case's fixtures through the REAL bounded evaluator (a DRAFT
  transform pin is valid here and in an explicitly selected draft dashboard; published runtime requires RELEASED pins), every projected bound
  column present in every row, with explicit null accepted only when its output contract column is nullable,
  and static assertion feasibility. **For a `chart`** it draws the case through the chart engine — the engine the
  browser runs, in the server's JavaScript sandbox — over the case's post-transform rows, at the fixed frame
  640 × 400 with the server's width table and nothing hidden (the js-rendered charts record §4.12), and judges from
  that canonical render: `rendered` holds when its `state` is `rendered` with at least one mark (or `no-data` over
  zero rows); `mark_count` against its drawn marks (a `refused` or `too-small` render fails it); `no_data` against
  the `no-data` state (zero rows, or every measure null); `text_visible` (and `value_visible`) when a text the chart
  SHOWS contains the string — a cut label shows only its cut text. Each is disprovable, and an engine that gives no
  result (a limit or a failure) fails the case once, `test_case_invalid`. On a host where the JavaScript runtime is
  unavailable (the runtime's own answer) a chart case is not drawn: its `rendered`, `mark_count`, `no_data` and
  `text_visible` assertions are listed as `unjudged` on the report, never failures, and every other layer of the
  check runs as on any host. **For `table` and `kpi`:** `no_data` against zero produced
  rows, `text_visible`/`value_visible` strings present in the configuration or the bound values; bound strings
  and INTEGER/DECIMAL values participate by their existing scalar text (for example, `42` and `10.5`), using
  substring matching without numeric normalization. Locale, currency, percent and rounded display text still need
  the agent's visual check in the preview. The rendered state a chart case records is its canonical render's
  `state` (`rendered`, `no-data`, `refused`, `too-small`; `not_rendered` when nothing was drawn — the engine gave no
  result, or the case failed before it); a `table` or `kpi` case, and a chart case on a host without the JavaScript
  runtime, records `not_available`. Nothing here claims a browser saw anything. The report is stored on the run
  and RE-RUN at release. Table `columns[n].values` accepts every canonical scalar type, including STRING, BOOLEAN,
  dates and BIG wire strings. KPI `value` and `comparison.value` retain their scalar compatibility, including BIG
  wire strings; formatting feasibility still requires visual evidence. A chart's null value is a gap, never a
  zero. An absent bound key is `binding_unbound` even when nullable; a present nonnullable null is
  `test_case_invalid`. Null supplies no assertion text (including the literal `"null"`). Evaluator refusals
  retain their own code and case path, and the report keeps its existing failure bound.
- **At a successful submission the server mints a SECOND, separate capability** for the screenshot upload —
  random, hash-only, bound to the exact run and purpose, expiring no later than the session's original deadline,
  its raw form shown exactly once. Submit revokes the preview and does NOT touch this one; atomic image storage
  consumes it; a failed upload consumes nothing; two competing valid uploads have exactly one winner; a completed
  run is never re-submitted, so no replacement capability exists.
- **The screenshot** is one image per run: the DETECTED media type (a declared Content-Type, a filename or a
  header is not type validation — the bytes are parsed), independently read positive dimensions, the computed
  SHA-256, the depicted case (when given, it must be a case of that run), the actor and the stamps; ≤ 4 MiB and
  PNG/WebP only. The server does not decode, and parses only the bytes it already holds.
- **Retention** (D35): for a DRAFT version, the newest completed run keeps its screenshot and an older run's is
  deleted; for a RELEASED version, the run whose GREEN result qualified the release — and its screenshot — is
  kept for the version's life. Expiry touches RUNNING sessions only: a completed GREEN record is never
  retrospectively erased, and a run whose version's hash moved on reads `EXPIRED` and can never qualify a release.
  **An author who re-tests a draft many times keeps only the LAST screenshot**: each newer upload for the same
  draft version deletes the older runs' images (the runs themselves, their verdicts and reports, stay).

#### 3.4.1 The workflow on the wire (#353)

An agent proves a visualization in five steps; the routes are [REST API §22.2](rest-api.md#222-routes), the tools
[MCP Server §6.2.61–62](mcp-server.md), the permissions [Auth §7.6](auth.md) (`visualization.update` for the
session and the verdicts, `visualization.read` for the evidence and the on-demand check):

1. **Start** — `POST /api/v1/visualizations/{id}/tests/sessions` or `visualizations_test_start`: a session on the
   WORKING version; the answer's `preview_url` carries the preview capability, shown once.
2. **Preview** — the agent's browser opens `GET /visualizations/{id}/preview?session=<capability>` (ui-screens §4.22):
   no login, no cookie read or set; the page mounts the SAME vendored runtime (§6) in its **fixture mode**, one
   instance per case, with the case's saved fixtures evaluated exactly as the mechanical check evaluates them —
   no pipeline, no datasource, no request to `/api/v1`. `?theme=light|dark` picks the theme.
3. **Submit** — `POST …/tests/sessions/{sessionId}/results` or `visualizations_test_submit`, by the SAME principal:
   the verdicts, notes and environment; the server's mechanical check decides GREEN with them; the preview dies.
4. **Upload** — on GREEN only, `POST …/tests/sessions/{sessionId}/screenshot` with the raw PNG/WebP (≤ 4 MiB, the
   route's OWN cap — the platform's 2 MiB stays on every other route) and the single-use capability in
   `DP-Upload-Token`: no session and no key — an `mcp` key reaches no REST route, which is why this capability
   exists (the owner's ruling (b)) — and no CSRF pair, because no cookie is read there.
5. **Release** — a person, in the UI or over REST, through §3.1's gate: the latest run GREEN for the exact content,
   the mechanical check passing again now. No tool releases.

**Confinement.** Each capability opens ONE route for ONE run: the preview its page for that visualization's version,
until the submit or the deadline; the upload its screenshot route, once. Neither opens any other route — on a
lifecycle route, a runtime route or `/mcp` the request is simply anonymous. Because a capability-bearing request has
no principal, the run's STARTER is re-judged at the moment of use: a member demoted below `visualization.update`, a
member removed, a revoked or expired key, a deactivated person, identity or workspace all void the capability. Every
failure on these two routes — absent, malformed, wrong, consumed, expired-and-swept, another visualization's, a starter
who lost the right — is one indistinguishable answer (the page's one 404; the upload's `session_not_found`). The one
exception (#373): a presented token that MATCHES an unconsumed upload capability past its deadline is `410`
`session_expired` (`details.reason: capability_expired`), judged before any byte of the body — the holder of the right
token learns only what it already knows; a wrong or consumed token keeps the one 404. The
capabilities ride a URL and a header, never a cookie, are never logged by the application, and the page's
`<meta name="referrer" content="no-referrer">` keeps them out of its subresources' `Referer`; the deadline (60 minutes) and the revocation at submit bound
what a leaked preview URL can show — the saved fixtures of one version, nothing live.

**Evidence reads.** `GET …/tests/runs` (the newest 100), `GET …/tests/runs/{runId}` and
`GET …/tests/runs/{runId}/screenshot` answer the redacted runs — capabilities as presence and stamps only — and the
stored image; `POST …/versions/{version}/check` runs the mechanical check on demand over a stored version and records
nothing. All four pass the caller's lens: a promoter reads evidence only of versions the lens admits (RELEASED ones).
The agent's `notes` and `environment` are JSON fields, never rendered as markup.

---

## 4. The surfaces

Both families are authored over REST ([REST API §22, §23](rest-api.md)) and MCP ([MCP Server §6.2.50–§6.2.60](mcp-server.md)),
addressed by id (P24); a multi-segment name never travels in a path; a person reads both and drives their lifecycle verbs from the first-party pages (§7). Every body a surface
takes is read by §1's strict reader with §2.3's bounds, so REST and MCP refuse the same documents with the same codes.

### 4.1 Permissions

Fourteen rows of the permission catalog ([Auth §7.6](auth.md#76-operation-matrix--the-permission-catalog-authoritative)), the
parameter sets' shape:

| Permission | viewer | author | promoter | workspace admin | super admin | What it governs |
|---|---|---|---|---|---|---|
| `visualization.read`, `dashboard.read` | ✓ | ✓ | lens | ✓ | ✓ | The reads: the flat listing, the `?prefix=` browse, the working version, the versions |
| `visualization.create`, `dashboard.create` | ✗ | ✓ | ✗ | ✓ | ✓ | Create (version 1 DRAFT) |
| `visualization.update`, `dashboard.update` | ✗ | ✓ | ✗ | ✓ | ✓ | The draft write — and, for dashboards, VALIDATE (§4.2) |
| `visualization.version.manage`, `dashboard.version.manage` | ✗ | ✓ | ✗ | ✓ | ✓ | Purge a draft, discard / restore / purge a version |
| `visualization.delete`, `dashboard.delete` | ✗ | ✓ | ✗ | ✓ | ✓ | The entity purge (only a draft-only artifact) |
| `visualization.release`, `dashboard.release` | ✗ | ✓ | ✗ | ✓ | ✓ | Release (§3.1, §3.2) |
| `visualization.switch_version`, `dashboard.switch_version` | ✗ | ✓ | ✗ | ✓ | ✓ | Switch the served version |

The two transport key roles (`api_caller`, `promotion_receiver`) hold none of them. **The promoter's lens (R2a,
#523):** the dashboards whose current version is released and that have a released version newer than the newest
one the promotion target stores, and the visualizations of the same rule — each family by its own row, whatever the
pipelines a dashboard sources or the dashboards that pin a visualization; anything else answers as an absent id. The two import rows landed with the transfer routes (L1c — the workspace-admin verb, the ruling above), the execute
row with the runtime (L2), and the key-binding row and the `dashboard_viewer` key column with the key kind (L5, #367):
a `dashboard` key's ONE role is `dashboard_viewer`, holding exactly `dashboard.read` and `dashboard.execute` —
`bound` in both cells, because the BINDINGS ARE THE LENS. The key's bindings are folders of the dashboard NAME space
(`dashboard_key_bindings`, the `endpoint_key_bindings` twin): a folder prefix binds every dashboard beneath it, a
deeper binding REPLACES an inherited one (R-EP2 verbatim), and an unbound key serves NOTHING — the family's ordinary
404. The kind reaches the runtime and refreshes routes only; every other family refuses it centrally
([Auth §7.7](auth.md#77-key-kinds-and-published-endpoint-bindings)).

### 4.2 Validate is an author verb

`POST /api/v1/dashboards/{id}/validate` and `dashboards_validate` run §2.2's rules on the WORKING version against the
dependencies as they are now, write nothing, and answer the verdict (`valid` and every failure) with a `200`. The
validator reads the pinned pipelines', set's and visualizations' statuses without a lens, so a refusal can name the
state of a pin the caller could not otherwise see; the verb therefore sits on `dashboard.update`, not
`dashboard.read` (owner ruling 2026-09-29): a viewer and a promoter never reach it.

### 4.3 What a source must declare

A dashboard source's release is judged at save by its status, its read-only verdict (the published-endpoint rule,
through child pipelines) and its parameters. Its OUTPUT columns are the release's own answer, in #328's precedence
(pipeline-contract §3.3.1):

- A **transform** caller node's pinned contract names the columns — the declared answer, and it outranks everything
  else.
- Any other (SQL) caller node's columns are **the release's record**: what the release copied from the version's
  latest successful run after the draft's last edit (`caller_output_json`; D1). A release with no qualifying run
  records nothing, and answers `caller_output = not_observed` — **the one remaining skip**: the save-time
  `dashboard.validation.input_contract_mismatch` check is left to the runtime (L2), which judges the real columns.
- A release with **no caller node** answers an empty output (every mapped input is refused).

The record outlives the datasource: it is read from the release, never from the live schema, so an `ALTER TABLE`
after the release does not change what save-time validation judges (the runtime still fails on the real columns —
that contrast is the point of the record).

### 4.4 The tools

| Tool | Permission | What |
|---|---|---|
| `visualizations_list`, `visualizations_get` | `visualization.read` | Browse a level (each row with `used_by`: the dashboards that pin it); read the working version |
| `visualizations_create`, `visualizations_update` | create / update | Write the document (the arguments ARE its keys); the new-root confirmation on create; `expected_hash` on update |
| `visualizations_purge_draft` | `visualization.version.manage` | Purge a draft at its hash — never one a live dashboard pins |
| `visualizations_test_start`, `visualizations_test_submit` | `visualization.update` | §3.4.1's start and submit — the preview URL on start, the single-use upload on a GREEN submit (the upload itself is the REST route) |
| `dashboards_list`, `dashboards_get` | `dashboard.read` | Browse; read the working version with each pin's status, each source's release and read-only verdict (lensed), and `last_refresh` (the latest member-owned refresh — id, version, status and stamps — or null. A key-owned test returns its own refresh ID) |
| `dashboards_create`, `dashboards_update`, `dashboards_purge_draft` | create / update / version.manage | As the visualization tools |
| `dashboards_validate` | `dashboard.update` | §4.2 |
| `dashboards_end_users_search` | `dashboard.view_as` | Search the working version's lookup. |
| `dashboards_test_run` | `dashboard.view_as` | Test the working version and read picker and card outcomes. |

No tool releases anything. One tool runs a dashboard, as a test. `dashboards_test_run` runs the working version and answers what happened, without data. The served manual's `dashboards` guide is the authoring loop in the order
an agent needs it, including the test loop of §3.4.1.

---

## 5. The runtime

A person opens a RELEASED dashboard and it comes alive: the server runs the dashboard's pinned source pipelines, hands
the results to its visualizations, and streams them. This section is the SERVER half (lane L2); the browser half —
the client runtime, the renderer adapters and the first-party page — is L3's. Six routes, all under
`/api/v1/dashboards/{id}`, all `dashboard.execute` ([Auth §7.6](auth.md)).

### 5.1 The delegated act (D50)

`dashboard.execute` is the ONE authorization event. A viewer who holds it refreshes a dashboard whose source pipelines,
parameter set and transform templates they could not run or evaluate themselves: the sources run WITHOUT consulting the
caller's `pipeline.execute`, the set is evaluated without `parameter_set.evaluate`, the transform without
`template.evaluate`. Two things keep that safe:

- **Sources are read-only.** Every source pins a live pipeline that passes the read-only rule (D38),
  transitively through its child pipelines. It is checked at save, at release, at every configuration read AND at
  every refresh and against every exact loaded child body immediately before execution; a pin that stops holding is `dashboard.runtime.dependency_missing` (409), never a run.
  The rule is declarative: it admits a pipeline by its nodes' declared types, output targets and sources. At run
  time a refresh and a draft preview alike also send a read-only request (#463): every `DQL` node of the source and
  of its child pipelines runs its datasource statements in the per-lease read-only mode, where the database itself
  refuses a write on the dialects marked `DATABASE` (Postgres, MySQL, SQLite), so write-shaped authored SQL — a
  data-modifying CTE, a writing function — fails there with `pipeline.node.query_execution_failed`. On the dialects
  marked `DECLARATIVE_ONLY` (H2, DuckDB, Oracle, MSSQL, LAKE) nothing at the connection refuses it, and the rule plus
  a SELECT-only database user remain the guard; this matters most for a draft preview, whose source bodies are
  unreviewed. The measured per-dialect table is [DAG Executor §8.2](dag-executor.md#82-error-code-mapping)'s.
- **Lifecycle follows the dashboard.** A released dashboard requires RELEASED dependencies. An explicitly selected
  draft dashboard admits live DRAFT or RELEASED visualizations, parameter sets, source and nested pipelines, and
  node, selector, transform and imported templates. Missing or DISCARDED references refuse in both modes. A missing or changed pin is
  `dashboard.runtime.dependency_missing` (409); a transform that changes status after configuration resolution fails
  that target in the already-open stream before evaluation.
- **Isolation.** Every read is workspace-scoped; the dashboard is read through the caller's lens (a promoter refreshes
  only a dashboard her lens shows — current version released and newer than the newest one the promotion target
  stores, R2a — otherwise the family's 404); a refresh belongs to the
  person who started it.

Each source execution is `executed_by` the refreshing person with `triggered_via = DASHBOARD` ([Enums §18](enums.md)); it
is visible like any of their runs, but it is cancelled ONLY through its refresh's abort — the executions route refuses
it for everyone — and it writes NO stored result (§5.5).

### 5.2 The routes

| Route | Answers |
|---|---|
| `GET /{id}/runtime/config` | The runtime configuration and its `configuration_id`; each `chart` occurrence carries `columns`, its encoded fields' types ([REST §23.3](rest-api.md#233-the-runtime-and-the-refresh-routes)). |
| `POST /{id}/runtime/parameters` | The pinned set evaluated against the submitted selections. |
| `POST /{id}/runtime/visualizations` | One refresh, as a server-sent stream. |
| `POST /{id}/runtime/refreshes/{refresh_id}/abort` | 202; aborts a RUNNING refresh the caller owns. |
| `GET /{id}/refreshes`, `GET /{id}/refreshes/{refresh_id}` | The caller's own refreshes; every refresh with `execution.read_all`. |

The dashboard served is its CURRENT RELEASED version — and since #369 the four runtime routes above take an optional
`version` query parameter naming a DRAFT or RELEASED version (a bounded positive integer, the execute route's 400
otherwise); absent means exactly today's read. The named version must resolve for the caller — absent, DISCARDED, or
hidden under a narrowing lens is the family 404 naming the version they named — and a `dashboard` key never names one:
the version routes are the session-authenticated workspace's ([§7](#7-the-first-party-pages-l3b)), and a version
parameter would be a second credential for the same principal (refused `dashboard.key.kind_refused` before anything is
looked up). An explicitly selected DRAFT dashboard admits live DRAFT or RELEASED dependencies throughout its graph
(#459, owner requirement superseding #369 R1). Released dashboards retain the RELEASED-only policy. Missing,
DISCARDED or unsafe dependencies refuse `dashboard.runtime.dependency_missing`. A dashboard with no release is absent
from the default released runtime read; its explicitly selected draft remains available to an authorized session.

The parameters and refresh routes read one more request header, `DP-End-User-Id` — the end user's id, sent by a
host's relay holding a bound `dashboard` key or by an interactive session with `dashboard.view_as`. The configuration and abort routes ignore it.

Through a `dashboard` key, a parameters answer's inline errors (each parameter's `state.errors`) are projected before
they are written (#1135, relay design record §4.6): each keeps its `code`, a fixed sentence for its `message` chosen by
the code, and `details.reason` only when the word is on a closed list (`no_options`, `no_default`, `no_row`, `min`,
`max`, `min_length`, `max_length`, `pattern`, `precision`, `scale`, `columns`, `timeout`). A driver's text, a
datasource's name and a bound value never cross. A signed-in page receives the engine's error as it is; the set's own
members read the cause on the set's own evaluate and its history. The served table is `dashboards-errors`'s inline-errors
section.

### 5.3 The configuration

`configuration_id` is `sha256(dashboard id | version | body_hash | every pinned dependency's kind, name, version and
body_hash)` — the pinned visualizations, the parameter set and each source pipeline. For a draft this also walks
nested pipeline bodies, node/selector/transform templates and their transitive imports; a same-version draft edit
changes the identity. Every later call sends it; a mismatch
is `dashboard.runtime.configuration_stale` (409) and the client reloads. The answer carries the layout, each
occurrence's renderer, configuration and `bindings` (a configuration path to a column, filled later from
`visualization_data`), a `chart` occurrence's `columns` (`{field: LogicalType}` for every encoded field, read from the
contract the save rules read: the pinned transform's output table, else the one input's columns; `{}` when that cannot
be known — the runtime then orders categories as the reference did), the groups, actions, controls, scopes and parameter-state overrides, the resolved refresh
deadline, and the budgets the client is held to.

The client enforces `timeouts.render_seconds` independently of the source refresh: a renderer
rejection is `render.failed`, and a missed acknowledgment is `render.timeout` (§6.6). The served
`timeouts` also carries `heartbeat_seconds` — the server's `datapipelines.sse.heartbeat-interval-seconds`
([Configuration §3.6](configuration.md)) — which the client's stall watchdog uses (§6.6): an open stream
that delivers no byte for three heartbeats is cut and reported.

For an interactive session holding `dashboard.view_as`, config appends `requires_end_user_id`
after `budgets`. The Boolean describes the resolved version's parameters and refresh admission
rule. A reading source, a reading picker or an undecidable picker makes it true.

### 5.4 Parameters

`POST /runtime/parameters` answers the parameter engine's evaluate response UNCHANGED plus `overrides_applied` (only the
parameters whose hide/show or enable/disable the dashboard's `parameter_state` changed, with both effective values),
`parents` (parameters that have dependents) and `parameter_revision`, assigned by the server per client instance and
increasing — a hint the client compares, held in memory, that starts again after a restart. This is the D50 delegated
act: `dashboard.execute` authorizes evaluation of the dashboard's pinned set without separately requiring
`parameter_set.evaluate`. The unchanged response retains the evaluator's existing bounded selector diagnostics,
including its safe echo for a failed or unreachable selector; the refresh stream's code-only rule applies to stream
frames, not this response. No additional diagnostic redaction is applied here. A dashboard with no set answers an empty
evaluation. The `DP-End-User-Id` header is judged here exactly as on a refresh (§5.5): a caller other than a
`dashboard` key that sends it is refused, a malformed value is refused, and a dashboard that reads the end user with
no header is `dashboard.end_user.missing` — so a board opened where no end user exists says why before any refresh.
The value is never a parameter of the set and never appears in this response.

### 5.5 A refresh

The order matters. A request is judged whole first (a malformed body is `dashboard.validation.body_invalid` naming the
FIELD, never its value); then the stream cap, the served dashboard and `configuration_id`; then the selections are
evaluated — an invalid selection is a 400 before anything is held; then the plan; then **admission**; and only then the
`RUNNING` row. A refused refresh writes nothing.

- **The end user's id (#1124).** A dashboard *reads the end user* when a source's pinned pipeline release declares the
  reserved parameter `end_user_id` (STRING, required, single — any other shape is refused at the pipeline's save,
  `pipeline.validation.end_user_parameter_shape`). Its value comes only from the request header `DP-End-User-Id`, which
  only a host's relay sends, from its own sign-in record ([relay §3.10](dashboard-relay.md)). Right after the served
  dashboard resolves (so a dashboard the caller cannot see is still the family 404) and before `configuration_id` is
  checked, the header is judged in this order. Only a `dashboard` key and a signed-in session reach this point: an
  `mcp`, `endpoint` or `server` key was already refused by its kind (`403 endpoint.key_kind_refused`). A session
  that sends the header is `403 dashboard.end_user.refused` (`details.reason` `caller_may_not_send`), before its
  value is read; a header sent more than once, empty, over 256 characters, or holding a character outside
  visible ASCII (`!` to `~`) is `400 dashboard.end_user.refused` (`repeated`, `empty`, `too_long`, `bad_character`);
  a dashboard that reads the end user with no header is `400 dashboard.end_user.missing`, whose message is the
  sentence the board shows ("This dashboard shows each person their own data. It shows data when it is opened in the
  application that embeds it."). Nothing runs with an empty value, and a dashboard that does not read the end user
  ignores a well-formed header from a `dashboard` key. The plan gives the id, unchanged, to every source whose release
  declares the name, AFTER its bindings and outgoing overrides; a source whose release does not declare it never
  receives the name. No refusal or stream frame carries the value.
- **A picker that depends on the person (#1135).** A dashboard also reads the end user when a picker of its pinned set
  binds `:end_user_id` in its query — read over every template-backed picker's pinned template and its declared imports,
  every branch of every conditional included, never by rendering one path. Both evaluations of the set — the parameters
  route and a refresh's — bind the decided id as `:end_user_id`, and only as a bind: it is never in the template's render
  context, so a template cannot interpolate it or branch on it (both refused at the set's save). A selection named
  `end_user_id` is `400 parameter.evaluate.unknown_parameter` before any picker runs. A set whose queries cannot be read
  (`undecided`: a pin or an import that does not resolve, a template that names the key in an expression, or a stored
  version that still carries a parameter of the reserved name) demands the header as a reader does, then is
  `409 parameter.evaluate.end_user_required` (`details.reason` `undecided`) before any picker or source starts. A set
  that reads the end user is evaluated through a dashboard only: the set's own evaluate, its observed evaluation and MCP
  `parameter_sets_evaluate` refuse it `409` (`reads_end_user`).
  On an H2 datasource such a picker is unsupported (§2.2): a stored one fails its own field
  (`pipeline.node.query_execution_failed`, no options, its statement never run) while its siblings keep their options,
  and a refresh is refused (`dashboard.validation.body_invalid`, `selections_invalid`) before any source starts.
- **Sharing.** Two sources whose pinned release AND resolved parameters — after the outgoing overrides — are identical are
  ONE execution, fed to every consumer. Sharing is within one refresh; nothing is ever aliased across refreshes.
- **Admission (D53).** A refresh reserves one instance slot per distinct execution, all or none, plus one of the
  workspace's refresh places and its share of the instance's dashboard-execution cap — waiting at most
  `max-wait-seconds`. It takes no per-user slot, so a refresh never starves the viewer's own runs. A full instance is
  `429 dashboard.refresh.saturated` with `Retry-After`. The counters are JVM-local ([Configuration §3.34](configuration.md)).
  A dashboard needing more distinct executions than one refresh may run is refused at SAVE
  (`dashboard.validation.too_many_invocations`), and startup refuses a `max-executions-per-refresh` above the executor's
  `max-concurrent-executions-per-instance` (#762), so no valid document is permanently saturated on an instance that
  booted; a promotion import is validated by the same rule on the receiver. A document saved or imported before a bound
  was lowered still can be: such a refresh is refused at once, without waiting, and the 429's `details.reason` is
  `never_admissible` (with the count, the ceiling and the key to raise) rather than `busy` (the instance was full for
  the whole wait). The board publishes the never-admissible refusal with `retryable: false` and `recover: null`, its
  message a fixed sentence naming the key to raise; a `busy` refusal keeps `retryable: true` with `recover: "retry"`
  (#771). A boot WARN names saved dashboards whose static all-source invocation upper bound exceeds the ceiling; equal evaluated bindings or a targeted refresh can still fit. The runtime count is of DISTINCT executions (the sharing rule above), never raw sources.
- **Caps (D54).** A source's rows are held in a bounded collector counted with the result store's own byte accounting;
  at the first row over `max-bytes-per-source` that source fails `dashboard.refresh.result_too_large` and its dependents
  error; over `max-bytes-per-refresh` the refresh ends PARTIAL. A dashboard run writes NO result store entry and no
  `result_row_count`; `GET /api/v1/executions/{id}/result` answers `not_found` for it.
- **Dependencies.** A target waits for ALL its inputs; a failed source fails every target reading it, and a transform
  never runs on a stand-in for a missing input. The first refresh judges the input contract against the source's real
  columns (a SQL result node's columns are unknown until it runs, #328): a mismatch fails the target naming the column.
- **Deadlines (§9.6).** The refresh's own (`timeouts.refresh_seconds`, default 600, cap 900), each occurrence's
  `timeout_seconds` and each source's own executor limits — the earliest that applies wins.

The stream is the execution stream's framing (`event:`, monotonic `id:`, `data:`, a `: heartbeat` every 15 s, the
disconnect grace of rest-api §6.8): `refresh_started`, `source_started` / `source_completed` / `source_failed`,
`visualization_status`, `visualization_data`, and `refresh_completed` ALWAYS last. A source is LINKED to the refresh
before it is announced, so a pane can open its execution the moment `source_started` arrives. `source_failed` names a
code, never a driver's message; the execution's own events (visible to its owner) carry the detail. A subscriber is
re-judged before every write (a revoked session, a removed member or a lost `dashboard.execute` cuts the STREAM at that
write). Events and heartbeats resolve the workspace captured when the stream opened without session-navigation
fallback, and require the resolved immutable workspace id to match; membership in another workspace does not preserve
access to this stream. The refresh itself runs to its end. The three source frames include `execution_id` only when the subscriber's
current principal also holds `execution.read`; a role change takes effect under the auth cache's membership window.
The internal event and durable refresh-execution link retain the id either way.

### 5.6 Abort

`POST …/refreshes/{refresh_id}/abort` with `{ instance_id }` answers 202 without waiting. It requires `dashboard.execute`
plus OWN (the refresh's principal AND client instance) or `execution.cancel_all`; anything else — no such refresh,
another dashboard's, another person's, one already finished — is `dashboard.refresh.not_found`. It sets a refresh-level
flag the OWNING instance polls (`dp:refresh-abort:{refresh_id}`), pulls the local trigger when this IS the owner, and
cancels each execution the refresh has started through the executor's own path. The refresh ends `ABORTED`, every
not-yet-started source is skipped and `refresh_completed` is last. A client that disconnects and stays away past the grace
aborts its refresh the same way.

**An abort before the row (#356).** The refresh id is the CLIENT's mint, so an abort can outrun `insertRunning` — the
row exists only after the selections are evaluated and admission granted. The start therefore registers a transient,
TTL'd marker (the abort flag's twin in the same Redis keyspace) as soon as the dashboard is resolved, and removes it on
EVERY exit; the bound is the caller's own stream cap, and a principal at the bound is refused the saturated 429 rather
than let a newer start steal an older start's authorization. An abort with no row consults the marker: a match (same
workspace and dashboard, the caller's own principal AND instance, or `execution.cancel_all`) records the abort intent
under the id exactly like any abort and answers the same 202 — and the engine's check at job start ends the refresh
`ABORTED` with `refresh_completed` last before any source runs, the row closed and audited like every other ending.
No marker, a marker for another dashboard, or a marker for someone else is the same `dashboard.refresh.not_found` as
every other no — an unknown id, another person's running id, another instance's id and a finished id all answer the
identical body. A late abort changes nothing on a refresh that delivered (#370): the engine's ending consults the
work's outcome, not the flag's timing — a flag raised after every target delivered `ok`/no-data leaves the refresh
DONE (its delivered frames stand; a chip already settled to success stays there), while an abort that actually
interrupted the work — targets unrecorded or failed — ends it ABORTED as before.

### 5.7 The record

`dashboard_refreshes` and `dashboard_refresh_executions` ([Metadata DB §4.34–§4.35](metadata-db.md)) hold every refresh that
was admitted. The row is closed however the refresh ends — the client gone, the deadline passed, the process stopping —
because the terminal work runs non-cancellably at the one point that owns it; a refresh an instance crash left
`RUNNING` is closed `TIMED_OUT` by the sweeper ([§8.4](metadata-db.md)). Finished refreshes are retained like execution
events. One `dashboard.refresh` audit row per refresh is written awaited at its end ([Enums §15](enums.md)).

The events pane links a refresh's executions only for a person who may read executions: a promoter refreshes a
dashboard she can read but holds no `execution.read`, so her refresh names no execution.

**The end user's id (#1124).** The refresh record gains nothing: no column, no audit detail and no metric carries the
end user's id. The id travels to each execution as its pipeline's `end_user_id` parameter and is stored with that
execution's parameters like any parameter value. That includes the parameter list of the execution's own
`execution_started` event, which is kept with the execution's event history and replayed to whoever reads that
execution's events (`docs/rest-api.md` §6.4.1). A member who may read that execution can read both, and nobody else can.
Datapipelines' own logs, traces, events and authorized records may contain the id — a query's trace can show it as the
bound value of its parameter. Nothing the platform adds to the dashboard's own stream or sends to a browser carries
it; only a result column the pipeline itself selects does, and that is the author's (below). Two end users' refreshes
of one dashboard share nothing: an execution is shared only within one refresh (§5.5). Send an id, never a name or an
email address.

**A set's pickers and the end user's id (#1135).** An evaluation's record (the set's history) stores ids, names,
codes, counts and reason words, never a value or a bind, so the end user's id is not in it. Two evaluations share
nothing: each binds its own id into its own selectors.

**Operator inventory and rollback (#1135).** From this build, the name `end_user_id` is reserved in a parameter set,
and a set whose pickers bind it is evaluated only through a dashboard. Before the first dashboard depends on the end
user, the operator runs the inventory below on an authorized snapshot of the metadata database (a restored backup or a
read replica the operator is cleared to read). It is read-only: one `READ ONLY` transaction under a statement timeout,
ended by `ROLLBACK`, with no temporary table and no function. It reads every stored set version, current or not,
released, draft or discarded, and walks each picker's exact pin (`source.template`, resolved by name in the set's own
workspace at the pinned version) through every import of every template version it reaches.

It is conservative: it clears a path only on positive proof that nothing on it can read the end user's id. A picker's
pin, and every import below it, is cleared only when that template version exists in the set's own workspace, is an
eligible SQL template (a SQL library below the picker's own template), lists its imports as a well-formed list with
one alias per name, and has a body that is plain text which cannot form the bind: no template syntax, no mention of
`end_user_id`, and nothing but ordinary characters and complete `'...'` literals (no double-quoted or back-quoted
text, no comment, no backslash, no dollar or square-bracket form and no Oracle `q'...'` literal, which a dialect reads
as something else; the product reads every version of a picker's closure in the picker's own dialect, so these forms
are refused whatever dialect a library names). A body with
template syntax can assemble `:end_user_id` from pieces no text search finds, and a body with an open quote or a
comment can hide where a literal ends, so neither is ever cleared. A control is read only in the shapes the product
stores: no source, constants, or one exact template pin on a named datasource. Anything it cannot inspect or prove
(another shape, a missing, ineligible or malformed pin or import, a cycle, including an import that leads back to the
picker's own template) is a finding, reported at the edge where the walk stopped. The walk checks the product's own
limits before it expands a level: at most ten levels below the picker's template, and at most 10 000 template versions
reached from one picker. Past either, it stops and reports.

Run it with `psql`, failing fast, and save its output and its exit status:

```
psql -X -A -F '|' -v ON_ERROR_STOP=1 -f picker-inventory.sql "<snapshot connection>" > inventory.out; echo $? > inventory.status
```

Read the result with the verdict below, never by eye. It takes the exit status and the saved output and prints one
word:

- **`CLEAR`** (exit 0): `psql` exited with status 0, the output ends with the report's row count and `ROLLBACK`, the
  report's last row has the kind `inventory_complete`, and that row counts zero findings, as many as the rows before
  it. Nothing stands in the way.
- **`REVIEW`** (exit 1): the run completed and reported findings. Each finding needs the owner's disposition (below)
  before activation. A completed run with findings never clears activation by itself.
- **`FAILED`** (exit 2): anything else. A non-zero exit, a timeout (`canceling statement due to statement timeout`),
  an empty or partial output, a completion row that is not the last row, or one whose count disagrees with the rows
  above it is a failed run. It clears nothing; fix the cause and run the inventory again.

```sh
# #1135 inventory verdict: sh inventory-verdict.sh "$(cat inventory.status)" inventory.out
[ "$1" = 0 ] && [ -s "$2" ] || { echo FAILED; exit 2; }
awk -F'|' '
  $0 == "workspace|set_name|version|status|is_current|field|pin_path|kind" { next }
  /^\([0-9]+ rows?\)$/ { footer = substr($0, 2) + 0 }
  /\|/ { rows++; if ($NF == "inventory_complete") { at = rows; summary = $6 } }
  { final = $0 }
  END {
    claimed = -1
    if (match(summary, /[0-9]+ findings$/)) claimed = substr(summary, RSTART) + 0
    if (at == 0 || at != rows || footer != rows || final != "ROLLBACK" || claimed != rows - 1) { print "FAILED"; exit 2 }
    if (claimed == 0) { print "CLEAR"; exit 0 }
    print "REVIEW"; exit 1
  }' "$2"
```

The inventory itself:
```sql
-- #1135 picker inventory: read-only, bounded and conservative; run on an authorized metadata snapshot with
--   psql -X -A -F '|' -v ON_ERROR_STOP=1 -f picker-inventory.sql "<snapshot connection>"
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '60s';
-- The text tests below read a backslash as an ordinary character; pin that reading for this transaction.
SET LOCAL standard_conforming_strings = on;
-- The walk joins each level's versions to their imports; the planner's fixed guess for an array's size would choose
-- nested loops that grow with the square of a wide import graph. Hash joins keep a wide graph linear.
SET LOCAL enable_nestloop = off;
WITH RECURSIVE versions AS (
  SELECT s.workspace_id, s.name AS set_name, v.version, v.status,
         COALESCE(v.version = s.current_version, FALSE) AS is_current, v.body_json
    FROM parameter_set_versions v
    JOIN parameter_sets s ON s.id = v.parameter_set_id
), controls AS (
  SELECT x.workspace_id, x.set_name, x.version, x.status, x.is_current, c.ordinality - 1 AS idx, c.value AS control
    FROM versions x
   CROSS JOIN LATERAL jsonb_array_elements(
           CASE WHEN jsonb_typeof(x.body_json->'parameters') = 'array' THEN x.body_json->'parameters' ELSE '[]' END
         ) WITH ORDINALITY AS c(value, ordinality)
), shaped AS (
  -- A control is read only in the shapes the product stores: no source, constants, or one exact template pin on a
  -- named datasource. Anything else (a datasource without a pin, a pin without a datasource, both or neither of
  -- constants and a pin, an unknown key, a version that is not a whole number) is a finding, never skipped.
  SELECT c.*,
         CASE
           WHEN jsonb_typeof(c.control) IS DISTINCT FROM 'object'
             OR jsonb_typeof(c.control->'name') IS DISTINCT FROM 'string' THEN 'malformed_control'
           WHEN COALESCE(jsonb_typeof(c.control->'source'), 'null') = 'null' THEN 'unsourced'
           WHEN jsonb_typeof(c.control->'source') <> 'object' THEN 'malformed_source'
           WHEN EXISTS (SELECT 1 FROM jsonb_object_keys(c.control->'source') AS k(key)
                         WHERE k.key NOT IN ('constants', 'template', 'datasource')) THEN 'malformed_source'
           WHEN jsonb_typeof(c.control->'source'->'constants') = 'array'
            AND COALESCE(jsonb_typeof(c.control->'source'->'template'), 'null') = 'null'
            AND COALESCE(jsonb_typeof(c.control->'source'->'datasource'), 'null') = 'null' THEN 'constants'
           WHEN COALESCE(jsonb_typeof(c.control->'source'->'constants'), 'null') = 'null'
            AND jsonb_typeof(c.control->'source'->'template') = 'object'
            AND jsonb_typeof(c.control->'source'->'template'->'id') = 'string'
            AND c.control->'source'->'template'->>'id' <> ''
            AND jsonb_typeof(c.control->'source'->'template'->'version') = 'number'
            AND c.control->'source'->'template'->>'version' ~ '^[1-9][0-9]{0,8}$'
            AND jsonb_typeof(c.control->'source'->'datasource') = 'string'
            AND c.control->'source'->>'datasource' <> '' THEN 'template'
           ELSE 'malformed_source'
         END AS shape
    FROM controls c
), pickers AS (
  SELECT s.workspace_id, s.set_name, s.version, s.status, s.is_current, s.idx,
         concat(s.control->'source'->'template'->>'id', '@', s.control->'source'->'template'->>'version') AS root,
         s.control->'source'->>'datasource' AS datasource
    FROM shaped s
   WHERE s.shape = 'template'
), stored AS (
  -- Every stored template version, keyed as a pin names it inside its own workspace: name@version.
  SELECT t.workspace_id, concat(t.name, '@', tv.version) AS node, tv.body, tv.is_library, tv.type, tv.dialect,
         tv.imports_json
    FROM templates t
    JOIN template_versions tv ON tv.template_id = t.id
), entries AS (
  SELECT st.workspace_id, st.node AS parent, i.ordinality - 1 AS position, i.value AS entry,
         COALESCE(jsonb_typeof(i.value) = 'object'
           AND jsonb_typeof(i.value->'id') = 'string' AND i.value->>'id' <> ''
           AND jsonb_typeof(i.value->'version') = 'number' AND i.value->>'version' ~ '^[1-9][0-9]{0,8}$'
           AND jsonb_typeof(i.value->'alias') = 'string' AND i.value->>'alias' ~ '^[a-zA-Z_][a-zA-Z0-9_]*$',
           FALSE) AS well_formed
    FROM stored st
   CROSS JOIN LATERAL jsonb_array_elements(
           CASE WHEN jsonb_typeof(st.imports_json) = 'array' THEN st.imports_json ELSE '[]' END
         ) WITH ORDINALITY AS i(value, ordinality)
), edges AS (
  -- An import is followed only when it is well formed and its alias is the only one of that name in its list.
  SELECT e.workspace_id, e.parent, e.position, concat(e.entry->>'id', '@', e.entry->>'version') AS child,
         e.well_formed AND count(*) OVER (PARTITION BY e.workspace_id, e.parent, e.entry->>'alias') = 1 AS valid
    FROM entries e
), roots AS (
  SELECT DISTINCT workspace_id, root FROM pickers
), walk AS (
  -- One row per root and depth: the distinct template versions reached at that depth (each library once per depth,
  -- as the product expands it) and the running count of versions reached below the root. A depth past ten, or a
  -- count past 10 000, stops that root's walk BEFORE the next level is expanded; the report names where it stopped.
  SELECT r.workspace_id, r.root, 0 AS depth, ARRAY[r.root] AS frontier, 0 AS reached
    FROM roots r
  UNION ALL
  SELECT w.workspace_id, w.root, w.depth + 1, n.frontier, w.reached + cardinality(n.frontier)
    FROM walk w
   CROSS JOIN LATERAL (
           SELECT ARRAY(
                    SELECT DISTINCT e.child
                      FROM unnest(w.frontier) AS f(node)
                      JOIN stored st ON st.workspace_id = w.workspace_id AND st.node = f.node
                      JOIN edges e ON e.workspace_id = w.workspace_id AND e.parent = f.node AND e.valid
                     WHERE st.type = 'sql' AND (w.depth = 0 OR st.is_library)
                     ORDER BY 1
                  ) AS frontier
         ) n
   WHERE w.depth <= 10 AND w.reached <= 10000 AND cardinality(n.frontier) > 0
), expanded AS MATERIALIZED (
  -- One row per root, depth and version of that depth's frontier. Kept as its own materialized step: unnesting an
  -- array needs one nested loop whatever is set above, and inside a larger join the planner is free to put that
  -- loop around the edges, which grows with the square of a wide graph. Here it has nothing else to go around.
  SELECT w.workspace_id, w.root, w.depth, f.node
    FROM walk w
   CROSS JOIN LATERAL unnest(w.frontier) AS f(node)
   WHERE w.depth <= 10 AND w.reached <= 10000
), steps AS (
  SELECT x.workspace_id, x.root, x.depth + 1 AS depth, x.node AS parent, e.child
    FROM expanded x
    JOIN stored st ON st.workspace_id = x.workspace_id AND st.node = x.node
    JOIN edges e ON e.workspace_id = x.workspace_id AND e.parent = x.node AND e.valid
   WHERE st.type = 'sql' AND (x.depth = 0 OR st.is_library)
), reentry AS (
  -- An import back to the picker's own template, directly or through libraries: the product's path starts at that
  -- template, so this is a cycle, and an import of a template that is not a library is ineligible besides. The walk
  -- does not expand a non-library past depth 0 and `reached` keeps only the first depth, so neither sees this edge.
  SELECT DISTINCT ON (s.workspace_id, s.root) s.workspace_id, s.root, s.depth
    FROM steps s
   WHERE s.child = s.root
   ORDER BY s.workspace_id, s.root, s.depth
), reached AS (
  -- Each version a root reaches within the limits, once, at the first depth it is reached.
  SELECT DISTINCT ON (w.workspace_id, w.root, f.node) w.workspace_id, w.root, w.depth, f.node
    FROM walk w
   CROSS JOIN LATERAL unnest(w.frontier) AS f(node)
   WHERE w.depth <= 10
   ORDER BY w.workspace_id, w.root, f.node, w.depth
), classified AS (
  -- A version is cleared only as plain text that cannot form the bind: no template syntax, no mention of the name,
  -- and only characters and complete '...' literals outside every quote, comment and escape form any dialect reads.
  -- An Oracle q'...' literal (q or Q after the start or a character that is not a letter, digit or underscore) ends
  -- at its own delimiter, not at the next quote; the product reads every version of a closure in the picker's
  -- dialect, so it is never cleared, whatever dialect the version itself names.
  SELECT r.workspace_id, r.root, r.depth, r.node, k.kind, '' AS suffix
    FROM reached r
    LEFT JOIN stored st ON st.workspace_id = r.workspace_id AND st.node = r.node
   CROSS JOIN LATERAL (SELECT st.node IS NOT NULL
                          AND (st.type IS DISTINCT FROM 'sql' OR st.dialect IS NULL OR (r.depth > 0 AND NOT st.is_library))
                          AS ineligible,
                          st.body ~ '<#|</#|<@|</@|\$\{|#\{|\[#|\[/#|\[@|\[/@|\[=' AS templated) AS x
   CROSS JOIN LATERAL (VALUES
           ('unresolved_pin', st.node IS NULL),
           ('ineligible_dependency', x.ineligible),
           ('malformed_dependency', st.node IS NOT NULL AND jsonb_typeof(st.imports_json) IS DISTINCT FROM 'array'),
           ('names_end_user', NOT x.ineligible AND strpos(st.body, 'end_user_id') > 0),
           ('dynamic_template', NOT x.ineligible AND strpos(st.body, 'end_user_id') = 0 AND x.templated),
           ('unproven_text', NOT x.ineligible AND strpos(st.body, 'end_user_id') = 0 AND NOT x.templated
              AND (st.body !~ '^([^''"`\\$#\[\]/-]|''[^''\\]*''|-(?!-)|/(?!\*))*$'
                   OR st.body ~ '(^|[^A-Za-z0-9_])[qQ]'''))
         ) AS k(kind, applies)
   WHERE k.applies
  UNION ALL
  SELECT r.workspace_id, r.root, r.depth, r.node, 'malformed_dependency', concat(' > imports[', e.position, ']')
    FROM reached r
    JOIN edges e ON e.workspace_id = r.workspace_id AND e.parent = r.node AND NOT e.valid
), limits AS (
  SELECT DISTINCT ON (w.workspace_id, w.root) w.workspace_id, w.root, w.depth,
         concat(' (stopped at depth ', w.depth, ' after ', w.reached, ' template versions)') AS suffix
    FROM walk w
   WHERE w.depth <= 10 AND w.reached > 10000
   ORDER BY w.workspace_id, w.root, w.depth
), deep AS (
  SELECT w.workspace_id, w.root, w.depth, (SELECT min(f.node) FROM unnest(w.frontier) AS f(node)) AS node
    FROM walk w
   WHERE w.depth = 11
), targets AS (
  SELECT workspace_id, root, depth, node, kind, suffix FROM classified
  UNION ALL
  SELECT workspace_id, root, depth, node, 'deep', '' FROM deep
  UNION ALL
  SELECT workspace_id, root, depth, root, 'cycle', '' FROM reentry
  UNION ALL
  SELECT r.workspace_id, r.root, r.depth, r.root, 'ineligible_dependency', ''
    FROM reentry r
    JOIN stored st ON st.workspace_id = r.workspace_id AND st.node = r.root
   WHERE NOT st.is_library
), chain AS (
  -- The path to each finding: from the version up to the root, through the least-named parent at each depth.
  SELECT t.workspace_id, t.root, t.kind, t.suffix, t.node AS head, t.depth, ARRAY[t.node] AS path
    FROM targets t
  UNION ALL
  SELECT c.workspace_id, c.root, c.kind, c.suffix, p.parent, c.depth - 1, p.parent || c.path
    FROM chain c
   CROSS JOIN LATERAL (
           SELECT min(s.parent) AS parent
             FROM steps s
            WHERE s.workspace_id = c.workspace_id AND s.root = c.root AND s.depth = c.depth AND s.child = c.head
         ) p
   WHERE c.depth > 0 AND p.parent IS NOT NULL
), located AS (
  SELECT c.workspace_id, c.root, c.kind, c.path, c.suffix,
         (SELECT min(j) FROM generate_subscripts(c.path, 1) AS j WHERE c.path[j] = ANY (c.path[1:j - 1])) AS repeat
    FROM chain c
   WHERE c.depth = 0
), root_findings AS (
  -- UNION, not UNION ALL: a library picker template that imports itself is reported once as a cycle, whether the
  -- re-entry or the depth limit found it first.
  SELECT workspace_id, root, kind, array_to_string(path, ' > ') || suffix AS pin_path
    FROM located
   WHERE kind <> 'deep'
  UNION
  SELECT workspace_id, root, CASE WHEN repeat IS NULL THEN 'cutoff' ELSE 'cycle' END,
         array_to_string(CASE WHEN repeat IS NULL THEN path ELSE path[1:repeat] END, ' > ')
    FROM located
   WHERE kind = 'deep'
  UNION ALL
  SELECT workspace_id, root, 'cutoff', root || suffix FROM limits
), picker_findings AS (
  SELECT p.workspace_id, p.set_name, p.version, p.status, p.is_current, p.idx, p.datasource, f.pin_path, f.kind
    FROM pickers p
    JOIN root_findings f ON f.workspace_id = p.workspace_id AND f.root = p.root
), findings AS (
  SELECT workspace_id, set_name, version, status, is_current, 'parameters' AS field, '' AS pin_path,
         'malformed_set' AS kind
    FROM versions
   WHERE jsonb_typeof(body_json->'parameters') IS DISTINCT FROM 'array'
  UNION ALL
  SELECT workspace_id, set_name, version, status, is_current, concat('parameters[', idx, ']'), '', shape
    FROM shaped
   WHERE shape IN ('malformed_control', 'malformed_source')
  UNION ALL
  SELECT workspace_id, set_name, version, status, is_current, concat('parameters[', idx, '].name'), '', 'reserved_control'
    FROM shaped
   WHERE shape <> 'malformed_control' AND control->>'name' = 'end_user_id'
  UNION ALL
  SELECT workspace_id, set_name, version, status, is_current, concat('parameters[', idx, '].source.template'), pin_path,
         kind
    FROM picker_findings
  UNION ALL
  SELECT DISTINCT p.workspace_id, p.set_name, p.version, p.status, p.is_current,
         concat('parameters[', p.idx, '].source.datasource'), p.datasource, 'h2_datasource'
    FROM picker_findings p
    JOIN datasources d ON d.name = p.datasource
   WHERE d.dialect = 'H2' OR d.jdbc_url ~* '^\s*jdbc:h2:'
)
SELECT workspace, set_name, version, status, is_current, field, pin_path, kind
  FROM (
    SELECT COALESCE(ws.name, f.workspace_id::text) AS workspace, f.set_name, f.version, f.status, f.is_current, f.field, f.pin_path, f.kind, 0 AS part
      FROM findings f
      LEFT JOIN workspaces ws ON ws.id = f.workspace_id
    UNION ALL
    SELECT '', '', NULL, '', NULL,
           concat((SELECT count(*) FROM versions), ' set versions, ', (SELECT count(*) FROM controls), ' controls, ',
                  (SELECT count(*) FROM pickers), ' template pins, ',
                  (SELECT count(*) FROM reached), ' template versions reached, ',
                  (SELECT count(*) FROM findings), ' findings'),
           '', 'inventory_complete', 1
  ) report
 ORDER BY part, workspace COLLATE "C", set_name COLLATE "C", version, field COLLATE "C", pin_path COLLATE "C", kind;
ROLLBACK;
```

Each row before the last is one finding: the workspace, the set's name, the version (with its status and whether it
is the set's current version), the field (`parameters[i].name`, `parameters[i]` for a control it could not read,
`parameters[i].source.template` for the picker whose pin it walked, `parameters[i].source.datasource` for that
picker's datasource, or `parameters` for the version itself) and, for a pin, the path from the picker's template to
the version that holds the finding (`acme/lib/picker.sql@3 > acme/lib/where.sql@1`; `> imports[k]` names an import
entry it could not follow). Every row names one exact set version. The kinds:

- **`reserved_control`**: the version has a control named `end_user_id`. It is not lost and its rows are not changed,
  but it cannot be released or restored (`parameter.validation.name_reserved`, nothing written), a selection of that
  name is refused, and a dashboard that pins it is the `undecided` 409. Before activation, rename the control in a new
  version and re-pin every dashboard that uses it; a noncurrent version with no pinning dashboard needs nothing.
- **`names_end_user`**: a template version on the pin path mentions `end_user_id`. The text match is deliberately
  wider than the product's rule (a comment or a string literal counts), so treat it as a candidate: open that template
  version. A query that binds `:end_user_id` makes the set one that reads the end user (§5.5). Confirm with its owner
  that its pickers should show each person their own options before a dashboard pins it. One that names it in an
  expression or an interpolation is refused from this build and is rewritten to bind it. On an H2 datasource, see
  `h2_datasource`.
- **`dynamic_template`**: a template version on the pin path holds template syntax and does not name `end_user_id`
  as text. It may still bind it (`<#assign a = ":end_"><#assign b = "user_id">${a}${b}`), so the inventory does not
  clear it. A dashboard's validate does not clear it either: it reads the set version the dashboard pins today, and a
  `reads_end_user` of `false` there says nothing about another version of the same set. Open the exact template
  versions the row's path names and decide with their owner, or leave the set version unpinned by any dashboard.
- **`unproven_text`**: a template version on the pin path is plain text that does not name `end_user_id`, but is not
  complete ordinary text: an unclosed quote, double-quoted or back-quoted text, a comment, a backslash, a dollar
  or square-bracket form, or an Oracle `q'...'` literal (`q` or `Q` then a quote, after the start or a character that is
  not a letter, digit or underscore), whose end is its own delimiter, not the next quote. Such text can end or hide a
  literal in a way no text search follows. Open the version and confirm by reading it.
- **`unresolved_pin`**: the pin (or an import on its path) names a template or version that does not exist in the
  set's workspace (a pin to another workspace's template included). The inventory cannot clear what it cannot read,
  and the product cannot either: such a set is `undecided` and refused before any selector runs. Repair the pin in a
  new version, or leave the version unpinned by any dashboard, before activation.
- **`ineligible_dependency`**: the pin names a template version that is not a SQL template, or an import names one
  that is not a SQL library (an import back to the picker's own template, when that template is not a library,
  included; it is also a `cycle`). The product refuses to read such a closure; repair the pin in a new version.
- **`malformed_dependency`** / **`malformed_set`**: an import without a template name, a whole-number version or an
  alias, an alias that is not a name, an alias used twice in one list, an `imports` value that is not a list, or a set
  version whose `parameters` is not a list. Nothing past it was read; repair it in a new version.
- **`malformed_control`** / **`malformed_source`**: a control that is not an object with a name, or a source that is
  not one of the shapes the product stores: a datasource without a pin, a pin without a datasource, constants
  together with a pin, an unknown key, or a version that is not a whole number written as a number. Nothing of that
  control was read; repair it in a new version.
- **`cycle`**: an import that leads back to a template version already on its path, the picker's own template
  included (`acme/picker.sql@1 > acme/lib/a.sql@1 > acme/picker.sql@1`); the path ends at the first repeated
  version. The walk stops there; the product refuses a cyclic closure as `undecided`. Break the cycle in a
  new library version and re-pin.
- **`cutoff`**: an import chain deeper than ten levels below the picker's template (the path runs to the version at
  depth eleven), or a picker whose walk reached more than 10 000 template versions (the row says at which depth it
  stopped and how many it had reached). These are the product's own limits, past which it answers `undecided`.
  Nothing beyond was read.
- **`h2_datasource`**: an extra row for a picker that has any finding above and whose datasource is H2, by its dialect
  or by a `jdbc:h2:` URL. From this build a picker that reads the end user's id is unsupported on H2 (§2.2): the
  product refuses to save, release, restore or import it (`parameter.validation.end_user_unsupported`), the runtime
  fails that picker's field without running its statement, and no operator setting or disposition enables it. For a
  dashboard that still pins such a set version, move the picker to a supported datasource in a new version and re-pin
  the dashboard, or take the dashboard out of service. A noncurrent version that no dashboard pins needs nothing.

The inventory clears a deployment only when its verdict is `CLEAR`, or when every finding of a `REVIEW` has the
owner's disposition. A disposition covers the exact set version its row names: a working version that validates clean
does not dispose of the historical version it replaced. Rolling the build back needs
no data step (there is no schema change); a set saved on this build whose picker binds `:end_user_id` then has no
value for that bind on the older build, and the older runtime refuses the picker's statement
(`pipeline.node.sql_parameter_missing`) rather than binding nothing. The rollback has one prerequisite, from
[the relay document §3.10](dashboard-relay.md#310-the-end-users-id): take every dashboard that reads the end user out
of service (unbind its folder from the key, or discard its release) before rolling the server back.

**A failed run that received the id (#1124).** An execution that received the end user's id, and every execution it
starts, reports a failure in the bounded form: the member reading it sees the error's code, and no database or engine
text, which could quote the id. The author reproduces such a failure by running the pipeline's own test run with a
value of their own. A source that did not receive the id keeps its full diagnostics. What the pipeline computes from
the id is the author's: a result column that projects it, or a node output that copies it, is recorded as the pipeline
wrote it, readable by the members who may read that execution's parameters.

**What it does not hide (#1124).** The end user's id protects end users from each other through a relay; it does not
hide a workspace's data from its own members. A workspace member whose role may execute a pipeline (the viewer's role
already may) can run a released pipeline that declares `end_user_id` directly, with any value of it, and read the
rows that value selects. An endpoint over such a pipeline takes `end_user_id` as an ordinary parameter from its
caller; there is no header on that surface.

### 5.8 What is not here

The visualization tests' remaining human surfaces (L4). The `dashboard` key kind IS here now (L5, #367): an external
application's backend holds a `dashboard` key and proxies the runtime routes — the relay's wire contract is
[the relay document](dashboard-relay.md), §6.5 the two credential modes as the client sees them, and
[Auth §7.7](auth.md#77-key-kinds-and-published-endpoint-bindings) the kind's specification. No MCP tool refreshes a
dashboard. The first-party pages are §7 (L3b, since #400 the workspace); the dashboard draft preview IS here now (#369, §5.2's
`version` parameter — since #400 a 303 redirect onto the workspace's named-version view).

### 5.9 The error reference (#1127)

Every 400+ answer of the four runtime routes, every failure frame a refresh stream can carry, every code the
datapipelines-dashboard client and the reference relay can produce on their own — with the status, the `details` members, both texts and what
each side does with each — is collected in one served reference, the `dashboards-errors` document of the agent skill
(`docs_get` name `dashboards-errors`), so a client application implementing the backend proxy decides handling from the
answer itself. The codes §5.2–§5.6 name in passing are each in that reference's tables; nothing here moves. Both
directions are guarded. An E2E walk (`DashboardErrorReferenceE2eTest`) compares observed HTTP refusals and failure
frames with the reference's tables and enforces a coverage floor for HTTP rows. A scan
(`DashboardErrorReferenceCoverageTest`) checks producible codes against the reference's tables and cannot-reach list.

## 6. The client runtime (L3a)

The browser half is one vendored script, `static/js/datapipelines-dashboard.js` — plain ES2019, one IIFE,
no dependencies, no build step — publishing `window.DatapipelinesDashboard`, versioned in the vendor
manifest with its sha256 like every vendored asset (`FirstPartyRuntimeAuditTest` pins the bytes; a hand
edit must move the manifest in the same commit). It owns the protocol below and NOTHING else: it never
renders a chart (the renderers do), never evaluates a parameter (the server does), and never lets a
stale frame touch the DOM.

An embedding host does not load this file by itself: it loads the datapipelines-dashboard client (§6.4), which carries it.

### 6.1 The API

```js
const instance = DatapipelinesDashboard.init({
  server: { baseUrl, credentials: "session" | { proxyBaseUrl } },
  dashboard: { id, version: "released" | 2 },  // the preview's named version (§5.2, #369)
  container: HTMLElement,
  adapter: DatapipelinesDashboard.adapters(container, { parametersContainer }),  // or the host's own §6.2 object
  options: { renderTimeoutMs, onNotification },
  host: { credentials, requestHeaders, fetch, onSessionEnded, reload, locale, timeZone,
          formatNumber, formatDate, onNotification, log, openLink },  // the hooks, §6.1 "The host hooks"
});
instance.ready   // Promise — resolves after the bootstrap barrier, rejects with the failing step
instance.refresh({ scope, targets })   // the authorized programmatic action, gated like a button
instance.abort(refreshId)
instance.reset()      // restores the last APPLIED parameter state; never executes
instance.resize(); instance.dispose();
instance.recover("retry" | "reload"); instance.on("edit" | "commit" | "action", listener);
```

A session dashboard that uses View as initializes with a factory:

```js
const board = DatapipelinesDashboard.init({
  server: { baseUrl: "", credentials: "session" },
  dashboard: { id: dashboardId, version: dashboardVersion },
  container: chartHost,
  parametersContainer: filtersHost,
  adapterFactory({ container, parametersContainer }) {
    return DatapipelinesDashboard.adapters(container, { parametersContainer });
  },
  endUserId: selectedId,
});
await board.setEndUserId(anotherId);
await board.setEndUserId(null);
```

Give one of `adapter` and `adapterFactory`. The legacy `adapter` form continues to run ordinary
sessions. A custom adapter factory returns the same twelve-method adapter and paints all
person-specific output inside the two supplied child elements. The chart host contains both when
the outer `parametersContainer` is omitted. A switch, Stop, session suspension or disposal
detaches both children before calling teardown, preserving the host's controls. The factory
receives elements only. The public instance and its original `ready` promise span the changes.

An omitted or undefined `endUserId` starts without identity. Passing a valid id to the setter
starts the new person's evaluation and refresh. Pick resolves after refresh start and a superseded
call settles without publishing. Repeating the same id is a no-op. Stop synchronously drops
the previous person's state and settles without waiting on a restart. Only a current successful
config with `requires_end_user_id === false` permits a headerless restart. Stop with a pending config
waits for active-version metadata before any restart. Repeated Stop is a no-op. While the session
is suspended a pick throws `session.ended` and local Stop still clears. Identity requires a session
dashboard and factory. Invalid calls throw `init.invalid` before sends or state changes.

**The host hooks.** `host` is an optional object; every member is optional. The client reads each member
once at `init` and refuses a wrong type, an unknown member, or an invalid `locale`/`timeZone` with
`init.invalid` naming the member. A hook that throws, rejects, or returns the wrong type never breaks a
card: the default is used for that call and one `host.hook_failed` warning names the hook (once per hook
per instance) — except `requestHeaders` and `fetch`, whose failure fails that request with
`host.hook_failed` (sending it without the host's sign-in would be a different request), and a header name
or value the client refuses with `host.header_refused`.

| Member | What the client does with it | Default |
|---|---|---|
| `credentials` | The `credentials` of every request in proxy (relay) mode: `"same-origin"`, `"include"` or `"omit"`. Refused in session mode. | `"same-origin"` |
| `requestHeaders(request)` | Called before every request with `{ kind, method, url }` (`kind` is `config`, `parameters`, `refresh` or `abort`); returns extra headers, or a promise of them. A name starting with `dp-` (any case), `Accept` or `Content-Type`, or a non-string value, refuses that request with `host.header_refused` and nothing is sent. | no extra header |
| `fetch(url, init)` | Sends the request instead of the browser's `fetch`; must answer a body the client can read as a stream on the stream route. `credentials`, the merged headers, `signal` and `keepalive` are in the `init`. | the browser's `fetch` |
| `onSessionEnded(info)` | Called once per instance when any route answers 401, with `{ status, code, kind }`; the client then marks every card stale and sends nothing until `recover("retry")`. | a `host.session_ended` notification |
| `reload()` | Called where the client reloads today (`recover("reload")`). | `location.reload()` |
| `locale` | A language tag for every number and date the table, the KPI card and the parameter controls write. | the browser's language |
| `timeZone` | A time zone name for values that are instants; a calendar date is never shifted. | the browser's time zone |
| `formatNumber(value, spec)` | Returns the text for one number; `spec` is `{ style, currency }`, `style` `number`/`integer`/`percent`/`currency`. | the client's formatter with `locale` |
| `formatDate(value, spec)` | Returns the text for one date; `spec` is `{ style }`, `style` `date`/`datetime`. | the client's formatter with `locale` and `timeZone` |
| `onNotification(notification)` | Receives every notification. `options.onNotification` is the same hook; both given is `init.invalid`. | none |
| `log(entry)` | Receives `{ level, code, message }` where the client writes a diagnostic line. | the browser console |
| `openLink(url, info)` | Called for every link the client would follow, with `{ newTab }`. The client draws no link today; the hook exists so the first one cannot bypass the host. | `window.open`/`location.assign` |

The client's files use `fetch`, `location`, `navigator`, `document.cookie`, `toLocale*`, `Intl`,
`window.open`, storage and the clipboard only inside one seam; `document.cookie` is read in session mode
only. Elements, animation frames and resize observers come from the container's own document and window,
so the client works inside a frame it was not loaded in. The clock, timers, random ids and the container's
DOM are the browser's, not hooks. `options.onStreamEvent` and `options.parameterLockSeconds` are read by
the code and are not hooks — the first witnesses every frame, the second is the parameter lock window.

`version` is `"released"` for the current release, or a positive integer naming the version a named-version
view is looking at (§5.2; the server refuses a version the caller may not see, and a `dashboard` key never names one). Anything else is refused with `init.version_unsupported`. Re-initialising
a container that already mounts an instance throws `DashboardAlreadyMounted`; after `dispose()` the
container is unmarked and a fresh `init` is legitimate.

**No `charts` option (#987).** Charts are drawn by the datapipelines-dashboard client — the product's own chart
engine, whose files the page loads before the runtime (§6.4) — so a page declares no chart library. `init` given a
`charts` key, whatever its value, throws `init.invalid` with the sentence "charts is no longer an option: charts are
drawn by the datapipelines client library"; the message never echoes the host's value.

While drawing, a chart publishes render warnings — `{ scope: "render", severity: "warning", code, name, refreshId }`,
each code once per occurrence per refresh, superseded by the next refresh's frame: `chart.rule.null-category` (rows
with a null category or series were left out), `chart.rule.non-finite` (a value too large to draw was left out; a gauge also uses it for an overflowing domain span),
`chart.rule.null-position` (rows of a line, an area or a sparkline whose position is null, is a time that cannot be read or is not
a finite number, of a scatter whose `x`, `y` or `size` is null or whose time `x` cannot be read, or of a histogram whose `x` is null were left out), `chart.rule.log-nonpositive` (on a log axis of any chart type a value at or below
zero was not drawn), `chart.frame-too-small`, `chart.text.width-missing`, and `chart.token-refused` — once per
refused token, naming it — when the page's value of a `--chart-*` token is not one that token may hold and its
default was drawn (§6.3). No rows is not a warning: the chart draws its no-data picture and the card shows its empty
state. A warning carries its code and a fixed sentence, never document text or a bound value: each code the engine
warns with has its own sentence, and a code the page's adapter does not know (an engine newer than the adapter)
shows the general sentence "the chart was drawn with a warning". An engine render refusal — `chart.rule.negative-part`
(a pie, funnel, radar or treemap with a negative aggregate: "This chart cannot show negative values."),
`chart.rule.radar-axes`, `chart.rule.category-density`, `chart.too_many_rows`, `chart.too_many_series` or
`chart.too_many_marks` — is not a render warning: it rejects the draw (`state` `"refused"`) and reports `render.failed`
with the refusal's fixed sentence shown on the card (§6.3, §6.6).

Bootstrap is the four-step barrier, each step awaited: validate the adapter → fetch the configuration → mount the layout → fetch and render the parameter state (an explicit
no-op without a set) → mount the occurrences → invoke the `initial` actions. Any failure rejects
`ready`, publishes a notification naming the step, and disposes the instance — nothing half-mounted
ever executes.

### 6.2 The adapter contract

The adapter is the host's DOM. Twelve functions, all required — `init` refuses an adapter missing any
of them, and a no-op is not conformant (the conformance suite drives real behaviour):

| Function | The host does | The runtime guarantees |
|---|---|---|
| `mountLayout(layout) → Promise` | build the grid from the system layout; the first-party adapter's rows are each one `--dashboard-row-unit` (app.css, default `var(--space-20)` = 5rem), so a slot of `h` rows is `h` units plus the gaps between them tall and a figure's height is its slot's less the card's compact chrome (#501: one heading line, the card's border and padding), subject to the chart's minimum drawable body (§6.6); the empty default slot takes no row (`dashboards.css`); below `layout.breakpoint_px` (640 when absent; clamped to the server's 1–10 000, a non-number is the default), measured on the composite host's content width, the adapter places every item across all 12 columns, stacked in grid order (by `y`, then `x`) with its own row span — the row unit unchanged. A 0-wide host holds the stored grid until layout; the host's `ResizeObserver` re-places on reveal and at a narrow/wide crossing, resizing mounted renderers on crossings, and disconnects on `dispose`; without `ResizeObserver` the stored grid holds. The gap is the `--space-4` token | awaited before anything mounts |
| `mountVisualization(occurrence, renderer) → Promise<handle>` | create the placeholder and its renderer | the handle's `renderData` is the ONLY data path; since #473 the composite wraps every occurrence in a CARD — a bordered article whose heading names the pinned version's `display_name` (the body's, falling back to `config.label`, then the occurrence name), whose `data-dp-viz` attribute the pin rides, and whose border carries the state (§6.6); the status chip is visually hidden (§6.6, #536) and the message overlays the body's lower edge, so neither reserves a row of the card (#501) |
| `renderParameters(state[, { restore }]) → Promise` | render the FULL server state, hidden and disabled included | awaited INSIDE the parameter gate — the lock releases only after the render resolves; `reset()` passes `{ restore: true }` (#497 — the applied state again, not a new answer; an adapter may ignore it); the composite mounts the pane into `parametersContainer` when the factory's second argument names one (#473 — the first-party page's filters panel BESIDE the chart container, so no adapter's mount scope claims it), APPENDED after the host's own head controls there (#496 — the board drawer's Close stays first), else into the layout container as before (its first child, before the grid); a failing parameter's row is the design system's field-error voice — the sentence first, the catalogued code after it as a muted mono chip (`data-dp-code` carries the codes; composed with createElement/textNode, never a server string as markup) and the row's design-system control wearing the vendored error border while in error (#498) — and a checkbox or radio group is a two-column grid whose every option's box and label share one centred row, the caption and the note/error rows full-width (#499) |
| `readSelections() → {name: value}` | return every current committed value, in the wire's type | merged over the server state at each evaluation; hidden and disabled values included (D23) |
| `onEdit/onCommit/onAction(callback)` | register the interaction callbacks | every callback carries `{instanceId, name, type, refreshId}` |
| `renderData(occurrenceRef, rows, bindings) → Promise<'rendered'\|'no-data'>` | render native data | the runtime calls the MOUNTED HANDLE's `renderData` (the one `mountVisualization` returned) with exactly these three arguments: `occurrenceRef` = `{name, type: "visualization", occurrence}`, `rows` the data frame's row count, `bindings` its columnar `{path: [values]}` (`{}` when absent) (#852); deadline-bounded; a late acknowledgment is discarded; the adapter-level function has the same three arguments |
| `renderStatus(occurrence, {state, stale, reason})` | show the state accessibly, colour never alone | a throwing hook is isolated and reported |
| `notify(notification)` | show the structured notification | deduplicated per outcome; never a raw server message |
| `resize()`, `dispose()` | the lifecycle | disposal invalidates every pending callback |
| `renderActionControls(controls)` **optional** | render explicit action buttons; emit their action through `onAction` | called after layout, before parameter state, with resolved `{ name, label, action, scope, targets }`; absent hooks keep the twelve required functions |
| `renderActionAvailability(availability)` **optional** | show whether an action control may be pressed | called right after `renderActionControls` and on every change of the action gate, with `{ available, reason }` — `reason` is `null`, `actions.locked`, `actions.not_ready` or `parameters.invalid`, the code the gate would refuse a press with at that moment; called only when the reason changed; a throwing hook is isolated and reported once as `actions.availability_failed`; absent hooks keep the twelve required functions (#548) |

The optional `renderActionControls(controls)` hook (#543) receives explicit `action_controls`
WITHOUT `parameter`, after `mountLayout` and before the parameter-state step. Each entry is
`{ name, label, action, scope, targets }`, resolved against `actions`; an unknown action is dropped
with an `actions.unknown` warning. Hosts without this hook keep the twelve-function contract.
The composite renders a `div.dp-dashboard-actions` as the pane's last child, holding one
`button.ds-button.ds-button-primary.dp-dashboard-action-control[type=button]` per entry,
with `data-dp-action-control` naming the control and `data-dp-action` naming its action. Its text
is the authored label (falling back to the control name), assigned as text only. A press emits
`onAction({ action, name, type: "action_control" })`, routed through the existing refresh gate
with the action's scope and targets. The pane mounts even without a parameter set, and every
parameter re-render restores the buttons after the rows.

The buttons follow the action gate (#548) through the optional `renderActionAvailability`
hook: the runtime computes the gate's refusal in ONE place, so what a button shows and what a
press is told cannot diverge. While the gate is closed every button carries
`aria-disabled="true"` (the attribute, never the `disabled` property, so a person who has just
Tabbed onto Apply keeps focus) and `aria-describedby` names a `p.dp-dashboard-actions-note` in
the actions row holding one fixed sentence: "Applying is paused while the parameters are
checked." (`actions.locked`), "The dashboard is still loading." (`actions.not_ready`), or "Fix
the parameter errors to apply." (`parameters.invalid`). Only the last, the state the person can
fix, is visible, muted under the buttons; the transient two are described for assistive
technology and visually hidden (the status chip's clip pattern, never `display: none`). An
available button carries neither attribute and the note is empty. A press while unavailable —
the design system already stops a mouse; a keyboard Enter/Space still dispatches `click` — calls
nothing and stops the click there, so the board's filters-panel listener neither unfolds the
activity dock nor counts a gesture. The runtime gate stays authoritative: a programmatic
`refresh` or `reset`, and any race between a press and a gate change, still refuse with
`actions.locked`, `actions.not_ready` or `parameters.invalid`. An in-flight refresh does NOT close
the gate: Apply stays available while one runs, and a second refresh claims its occurrences
newest-wins (the server, not the gate, refuses an overloaded workspace with
`dashboard.refresh.saturated`, §5.5).

The first-party composite (`DatapipelinesDashboard.adapters(container)`) implements all twelve over a
CSS grid, text-only parameter controls and the three shipped renderers, which register themselves at
load: `chart` major `1` (`datapipelines-dashboard-chart.js`, the neutral chart document), `table` major `1` and
`kpi` major `1` (the table and kpi versions are the seeded fixtures' wire value). The composite's own
`renderData(occurrenceRef, rows, bindings)` forwards the same three arguments to the occurrence's mounted handle; the
runtime itself calls the handle directly (#852). The chart kind draws with the chart engine the page loaded (§6.3,
§6.4); there is nothing else to register for it. A host registers its own kind
(`DatapipelinesDashboard.registerRenderer({kind, version, create})`) before `init`; the renderer `kind`
and `version` on each occurrence's `renderer` are matched against the registrations at bootstrap, before any execution.

**Mount refusals.** Each fails the WHOLE board before anything executes: `init.invalid` throws from `init` itself; the
others reject `ready` at the renderer judgement, after the configuration is fetched and before the layout mounts — no
card is drawn and no refresh is sent. The two bootstrap refusals are also published as a `bootstrap` notification
carrying the code (§6.1); `init.invalid` is the thrown error alone. None echoes document text.

| Code | When | `details` |
|---|---|---|
| `init.invalid` | `init` was called without its required options (`server`, `dashboard`, a container element), with malformed credentials or fixtures, or with a `charts` key (§6.1) | none |
| `renderer.unsupported` | an occurrence names no renderer, or a `kind` no loaded script registered | `{kind, name}` (`{name}` without a renderer) |
| `renderer.version_mismatch` | the occurrence's renderer major is not the one its kind registered | `{kind, name}` |

**The parameter state the adapter receives is the writer's** (`EvaluateResponseJson` — rest-api
§21.3): every parameter is a FLAT object — the stored definition's fields (`name`, `label`, `type`,
`kind`, `cardinality`, `presentation.control`) beside `dependents` and a `state` object holding
`value` (in its WIRE type: a JSON number for INTEGER, a string for BIGDECIMAL, an array for a MULTI,
`null` unresolved), `options` (`{value, display_value, is_default}` with typed values), `hidden`,
`disabled` and `errors`. The response's `overrides_applied` (the dashboard's `parameter_state`
overrides) wins over the engine's `hidden`/`disabled`, and `valid: false` (any parameter in error)
refuses actions until a commit's re-evaluation restores it; a commit made on the invalid state fires its bound
action (D42) once that re-evaluation comes back valid (#497). The composite renders each control from
the definition — a `<select>` for a SINGLE dropdown/list, a radio group for `radio`, a checkbox group
for a MULTI, a free input for an `INPUT` (a BOOLEAN `INPUT` renders the house tri-state select —
`— not given —` / `true` / `false`, the schedules form's control — so the unresolved `null` is
displayed and read as null, never silently as false; the `toggle`/`checkbox` hints are not honoured
yet, P23 lets a renderer ignore a hint) — and reads selections back in the WIRE type (option
identity is the typed value, never a DOM string; radio groups are named per adapter instance, so two
boards in one document never share a native radio group); repeated renders REPLACE the rows, and
`dispose` removes every element the composite mounted (a host sibling stands). An `INPUT` whose
committed text the server rejected keeps that text in its field beside the server's error for it, while
every read — the next evaluation's and refresh's selections — carries the last valid value; the held text
goes when the field changes, when the server's resolved value moves, or on `reset()`'s restore render
(#497 option (a), owner ruling 2026-10-09, refined 2026-10-10; it amends parameter-engine P27's "the
renderer shows the resolved value" for this case only).

### 6.3 The renderers

- **Chart** (`datapipelines-dashboard-chart.js`, #860; since #987 the adapter over the js-rendered chart engine,
  design record 2026-11-14 §5.2). ONE adapter for the chart document, registered as kind `chart`, major `1`. It mounts
  one `svg.dp-chart` into the card's body and keeps the runtime's columnar delivery `{field: [values]}` while mounted;
  each draw hands those columns, the column types (`columns`, §5.3), the body's measured frame and the resolved theme
  to the engine's `render`, the same function the server's mechanical check runs in its sandbox over the same files
  (§2.1.2). The engine answers one of four states: `rendered` and `no-data` are drawn (the card shows its success or
  its empty state), `too-small` draws nothing, and `refused` rejects the render with the refusal's fixed sentence,
  which the card shows as text while the code reported stays `render.failed` (§6.6). The picture reaches the page only
  through the engine's DOM writer — `createElementNS`, `setAttribute` and `textContent`, never a markup string, a
  `style` attribute, an `href` or an event attribute — so a data cell such as `<img onerror>` is drawn as text. Rows
  with a null category or series are left out with the `chart.rule.null-category` warning (§6.1).
  The picture describes itself (#990, record D6): the `svg` carries `role="img"`, its first child a `title` (the
  chart's `display_name`) and its second a `desc` — the chart's type, its series and its mark count ("Bar chart;
  series: North, South; 6 marks."), followed by the occurrence's `description` when one is set — written with
  `createElementNS` and `textContent`; the server's standalone picture carries the same two elements. A chart that
  carries a legend switch is a `group` on the page instead (#1010, owner ruling 2026-11-16), named and described by
  the same `title` and `desc`, so a screen reader reaches its switches as buttons with their pressed state: the
  interaction layer sets the role after every draw and gives `aria-hidden="true"` to everything else in the picture
  (axes, grid, marks, texts, and its own card, crosshair and focus ring), and a switch answers a press — a click
  aimed at the entry or its text, as assistive technology sends it — as well as a pointer click on it. A chart
  without a switch and the server's standalone picture stay `role="img"`. The card body itself carries no role or
  label. The card heading names the chart (its `display_name`; a chart has no `presentation`),
  so a `config.title` whose text repeats it exactly (trimmed) and carries no subtitle is not drawn (#473) — a card
  never prints the same words twice; a title that says more, or carries a subtitle, is drawn whole. **The theme
  reaches the chart at EACH draw:** the adapter reads every `--chart-*` token the engine holds a default of, and
  `--font-sans`, off the chart's own cascade and judges each value by the look contract's grammar — an empty value
  (nobody declared the token) takes the default with nothing reported, a value valid for the token's kind and range is
  taken, and any other value takes the default with one `chart.token-refused` warning naming the token. A colour
  reaches the engine as whole-number channels. `app.css` sets the tokens once for every theme (§6.4); a chart document
  carries no theme of its own, so nothing in it competes with them. The chart redraws from its kept columns, without a
  request, when its body resizes, when the theme changes (an attribute of the document element, or the colour-scheme
  media query) and once when the page's fonts are ready.

  **What a chart does on the pointer, a click and the keyboard (#990, record §5.3).** ONE interaction layer
  (`datapipelines-chart-interactions.js`, the global `DatapipelinesChartInteractions`) serves every chart type; the
  adapter attaches it to its `svg` after each draw and hands it the engine's output, the theme, the measuring function
  and the frame of that draw, so a redraw, a resize or a theme change never leaves the layer reading an old picture.
  The adapter refuses to draw without it (`the chart interaction layer is not loaded`), so a page loads the layer
  directly before the adapter (§6.4). Everything the layer draws — the card, the crosshair, the focus ring — is
  engine primitives appended through the engine's DOM writer, with the colours of the look's tokens; it writes no
  markup string, no `style` attribute and no event attribute.
  - **Hover.** The pointer over a mark highlights that mark's series and dims every other series to `--chart-dim`;
    a card beside the pointer shows the mark's heading (its category or x value), its value row with the series key
    (on a bar coloured by value, the key shows that bar's own colour), and its detail fields. On a grouped or stacked bar the card lists every series at that category (a stack top
    segment first) with the hovered row in bold. A bar stacked at zero heads its card with the category and the
    stack's total (`Q1 · 90`): the sum of its visible segments, written in the chart's own format and unit as a row's value is; when
    that heading is wider than the card's content width, the card heads with the category alone. A normalized stack
    heads its card with the category alone. On line and area the layer draws a crosshair at the nearest x — one
    vertical guide and one dot per visible series — and the card lists every series'
    value there; a series with no value at that x is left out. A null keeps its gap: the crosshair never invents a
    point. On a scatter the point nearest the pointer within 24 px gets a ring in its colour and a card: the series
    as its heading when coloured by series, then the x and the y rows (the y row with the point's key), then the size
    and the shade rows where the chart has them, then its detail fields; of two points at one place the pointer shows
    the first, and the keys reach each in the rows' order. On a pie the held slice moves outward by 5 px,
    with its own card; the hole and the outside hold no slice.
  - **The card shows what fits (look contract L8).** The card is drawn inside the picture, beside the pointer
    (right and above, flipped to the other side when it would cross the frame, else clamped to it). When the whole
    card does not fit, it keeps the hovered series first, then as many rows as fit, and ends with "+n more"; when
    only two lines fit, the heading and the hovered row; when one line fits, that row alone; when one line does not
    fit, no card — the highlight stays. A text cut short by the engine (a title, an axis label, a legend entry ending
    in "…") opens a card with the whole text, wrapped to the frame, where it fits; otherwise the card shows the
    text's beginning ending in "…", or no card when even that does not fit. The primitive keeps the full text.
  - **The legend switch.** A legend entry is a button (`role="button"`, `aria-pressed`): a click, or Enter or Space
    on the keyboard target, switches its series off — the series leaves the picture and the scales, and its entry is
    drawn as off — and a second press brings it back. The adapter keeps the list of switched-off series while the
    chart is mounted, so a refresh or a resize keeps it; a remount starts with every series on.
  - **The keyboard.** The `svg` is ONE tab stop: Tab enters it and the next Tab leaves it. The first arrow key places
    a focus ring on a mark; Left and Right then move along the series' marks (categories or x values), Up and Down to
    the nearest mark of the neighbouring series, Home and End to the series' first and last mark, and the focused
    mark's card opens as on hover. Right past a series' last mark reaches the legend entries (Enter or Space switches
    the focused one), then the texts the engine cut short (each opens its whole-text card). Escape clears the ring
    and the card; leaving the chart clears both. After a redraw the ring stays on the same mark, entry or text when
    it is still drawn. On a scatter each point is a row of its own, in the data's order (#1062): Up and Down walk the
    points (two at one place are each reached), Left, Home and End stay on the point, and Right goes on as past a
    series' last mark. On a pie Left and Right walk the slices, Home and End reach the first and last,
    and Up and Down stay on the slice. On a funnel each stage is a row of its own: Up and Down walk the stages, Left, Home and End stay, and Right goes on as past a series' last mark.

  - **Motion.** The dimming fades over `--chart-ease`; under `prefers-reduced-motion` it does not fade.
- **Table.** `columns[]` (`label`, `values` — the path the binding fills, `format`, `align`),
  `page_size` capping the rows. Every cell is `textContent`.
- **KPI.** `value` (the bound path), `format` (`number|integer|percent|currency`, or `currency(XXX)` —
  an ISO 4217 code; the bare `currency` means `currency(USD)`), `unit`,
  and an optional `comparison` bound through the same map. A KPI has no label of its own: the card heading
  titles it (the occurrence's `presentation.title`, else the pinned visualization's `display_name`).
  `comparison.label` names the comparison line. A zero renders — a zero is a value, not `no-data`.

On a waterfall a bar's card heads with its category, then Increase or Decrease with its value and
Running total; the opening and total have one row. Left/Right walk the bars, Home/End go to the first/last,
and Up/Down stay on the bar. Right from the last bar selects the first shortened text when present
and otherwise stays on that bar; Left from the first shortened text returns to the last bar.
Every bar has keyboard row 0; the legend is a key only.

### 6.4 The chart engine on the page

The page draws every `chart` occurrence with the product's own chart engine (#987, js-rendered record §5.1): the
classic scripts of the `js-rendered` module, published as the `JsRendered` namespace. ONE source: the page loads the
same files the server's sandbox loads, from the engine module's resources, in the order its load-order list gives,
under `/js/js-rendered/` — the product's own scripts, served like every other page script and under the same page
policy (`JsRenderedAssetConfig`; only the listed names answer). A page that draws a chart loads, in this order, the
engine's files, the runtime, the chart interaction layer (#990), the chart adapter, the table and KPI renderers and the page's glue; the server hands
the templates the engine's list (`chartEngineScripts`), so no page writes its own run of tags. `runtime/config` and
the preview configuration name no chart library and no script set (rest-api §23.3).

An embedding host loads the **datapipelines-dashboard client** from the product's origin instead (#1064, js-rendered record §4.11):
`/js/datapipelines.js`, every engine file in the engine's load order and then the five runtime files of the vendor
manifest's runtime block (the runtime, the interaction layer, the chart, table and KPI adapters), and
`/css/datapipelines.css`, the six sheets the product's pages load (`tokens.css`, `themes/light.css`, `base.css`,
`primitives.css`, `app.css`, `dashboards.css`), each source followed by one newline and nothing else, the stylesheet's
join then scoped under the class `dp-scope` (#1065, `ScopedStylesheet`: the rules nested in one `.dp-scope` block, the
two `@font-face` and `@keyframes` kinds hoisted before it, `rem` lengths written in px). The application builds them
from the same classpath sources once per process (`ClientLibraryConfig`; no file is committed or written by the
build), answers those names only, and serves them under every script's rule (`no-cache`, the SHA-256 content
validator, no `Last-Modified`); a new engine file reaches the script with no edit. The stylesheet carries the light
theme and applies only inside the two elements handed to `adapters` (`container`, `parametersContainer`), which the
runtime marks with `dp-scope`: the host's own elements, fonts and custom properties are untouched. Another theme is
`/css/datapipelines-theme-<name>.css` (the eight vendor themes but `light`), loaded after it, with `data-theme="<name>"`
on each of those elements; a theme sheet does nothing without the attribute, and the charts redraw when it changes
(every theme sheet sets every custom property `light.css` sets). The fonts its `app.css` part names resolve under the
same origin's `/vendor/fonts/`, whose successful answers carry `Access-Control-Allow-Origin: *` (auth §8.1), so a page of another origin uses them.
The per-file URLs keep answering; the product's own pages keep loading them. The example is
`examples/dashboard-embed/`.

The chart tokens are the look contract's (its §5.1): `app.css` sets every `--chart-*` token once, for all nine
themes, and no theme file sets one. The seven that follow the theme — canvas, ink, secondary ink, muted, axis, tooltip
surface and tooltip ink — are each a `var()` of the design-system token the contract names; every other token carries
the contract's light value where the theme's colour scheme is light and its dark value where it is dark
(`light-dark()`). `--chart-pad` is the stylesheet's alone: the card that holds a chart is padded with
`var(--chart-pad, 16px)`, and a host value CSS cannot read as a length gives no padding. `--chart-tip-shadow` is a
`filter` value set by colour scheme: the stylesheet applies it to the tooltip card (`.dp-tooltip`) with the light
value as its fallback (#990), and styles the layer's other classes — `dp-active`, `dp-dimmed` (the dimming to
`--chart-dim`, faded over `--chart-ease`, not faded under `prefers-reduced-motion`) and the legend entry's pointer.

The signed-in shell (#460) prepares the engine's files once per document, the first time a destination needs them,
and reuses them. Artifact/catalog/version links preserve the rail through main-content navigation. Destination
validation and asset preparation precede outgoing disposal. Cached history contains inert markup and mounts once;
pipeline observation detaches without cancelling execution, while dashboard disposal retains refresh cancellation.
The loader adds no page-policy allowance.

### 6.5 Credentials: session and proxy

- **`"session"`** — the signed-in app: every request carries the session cookie (`credentials:
  "same-origin"`) and every POST carries the `DP-CSRF-Token` double-submit header read from the
  `dp_csrf` cookie, exactly like the app's own scripts.
- **`{ proxyBaseUrl }`** — an external application's backend holds a `dashboard` key (L5, #367) and proxies
  the SAME FOUR runtime paths under its base. The runtime sends the same request bodies and Accept
  headers to `{proxyBaseUrl}/api/v1/dashboards/{id}/runtime/…` with `credentials: "same-origin"` and NO CSRF
  header — the key never reaches the browser. `same-origin` sends the relay's OWN origin's cookies (a page
  on another origin sends none, exactly as `"omit"`); a host may choose `"include"` or `"omit"` through
  `host.credentials`. A relay whose sign-in rides a cookie therefore needs the host's usual protection
  against forged cross-site requests on its POST routes, and a host that sends its anti-forgery header
  does so through `host.requestHeaders`. The relay authorizes its own application user; Datapipelines sees the key.
- **Fixture mode — `server: { fixtures: { config, results } }`** (#353, the visualization test preview, §3.4.1) —
  no server at all: the configuration read answers `fixtures.config`, a refresh's stream answers each target's
  `results[name]` (`{bindings, rows}`, `{rows: 0}` for the empty state, `{error: {code, message}}` for an evaluator
  refusal) as the frames a live refresh would send, stamped with the client's own refresh id so the freshness gate
  judges them unchanged, and an abort answers at once. The runtime issues NO `fetch` in this mode, and `init` refuses
  `fixtures` beside a `baseUrl` or `credentials`; the lifecycle, the adapters, the renderers and the layout are the
  same code a board runs.
- **The reference proxy is `examples/dashboard-proxy/proxy.mjs`** (dependency-free Node >= 18; `DP_BASE_URL`,
  `DASHBOARD_KEY`, `RELAY_SIGN_IN` and `RELAY_ALLOWED_DASHBOARDS` from env; `node proxy.mjs` — the README beside it
  names every setting, its default and the relay's own answers). Its tests, and the checking tool any relay runs,
  are listed in [the relay document's section 13](dashboard-relay.md#13-the-two-worked-examples-and-the-tool).
- **A key's streams are counted by the person; its requests are not.** A refresh a bound key opens with an admitted
  `DP-End-User-Id` is counted against that person on that key first — `datapipelines.sse.max-streams-per-end-user` (6)
  open streams — and then against the key — `datapipelines.sse.max-streams-per-dashboard-key` (500) — **in place of**
  `datapipelines.sse.max-streams-per-user` (50), so one person at their limit refuses nobody else. A refresh the key
  opens without the header is counted by `max-streams-per-user` alone, and the two never fill each other. A "View as"
  member's refresh is counted against its person first and then, beside the member's every other stream, by
  `max-streams-per-user`. A refusal is `429 rate_limit.exceeded` without `Retry-After`; `error.details.scope` names the
  limit (`end_user`, `key` or `user`) and no part of it names the person. The counts are per instance
  ([Configuration §3.6](configuration.md#36-sse), [REST API §12.1](rest-api.md#121-limits)). The request rate limit
  counts the key, so every person behind one relay shares it. A key's refresh records carry `principal_key_id` (never a
  person) and its executions `executed_by_key_kind = 'dashboard'`.

**The relay's contract is [the relay document](dashboard-relay.md).** What the host's backend does to carry the four
runtime routes and the client's files, in any language — the rules with their reasons and how each is checked, the
algorithm, the hops in front, the sizing and a real run of the checking tool — is that document's, and this section
keeps only what the browser does. A relay built from it is checked with the checking tool it names.

### 6.6 The states, notifications and the CSP

Each occurrence carries the record's states client-side (`ready`, `in-progress`, `error`, `abort`,
`no-data`, a brief `success` that settles to `ready`); `stale` rides BESIDE the state. **The card is
how a state reads (#473, #536):** every chart is a bordered card, and the border is EVERY state's
voice. Its class words are the wire's state words — `--busy` for `in-progress`, `--success`,
`--error`, `--abort`, `--no-data`, the `--stale` modifier and `--has-issue` once an issue settles —
one vocabulary the runtime writes and `dashboards.css` styles (`DashboardCardStateVocabularyTest`
reads both files). `in-progress` pulses the edge between the resting border and `--accent-info`
(under `prefers-reduced-motion` it does not pulse and rests on `--accent-info`); `success` is green
(`--accent-success`) for the runtime's `SUCCESS_SETTLE_MS` (3 s), then the card settles to `ready`;
`error` and `abort` are red in both phases — `--accent-danger` while loud, `--border-danger` once the
accent settles after `ERROR_ACCENT_MS` (3 s), the message persisting INSIDE the card; `stale` is the
warning accent (`--accent-warning`, owner ruling 2026-10-16, #544), which no other state uses, and a
settled issue border wins over it; `no-data` is a dashed quiet frame; `ready`
is the resting `--border-default`. The width never changes. No state ever shows a badge: the status
chip keeps its element, `role=status`, text and `data-dp-state` for assistive technology and the
reader that asks, visually hidden in every state (clipped to one pixel, never `display:none`, which
would silence it). The chrome stays compact (#501): the heading line holds its height in every state
and the message overlays the body's lower edge, so a state change never resizes the chart and a 2-row
chart keeps #386's plot area. Colour never alone: the message sentence and the attribute carry the
same fact. Freshness is
per instance, per occurrence: committed leaf changes mark their `parameter_scopes` groups (including nested members) immediately, parent changes mark after the re-evaluated state applies together with every changed dependent's scope, an unscoped parameter marks all, and the mark survives success settling until a refresh replaces that target's data; `no-data` and ownerless ready cards are included, while error and abort retain their issue state. The newest refresh owns the target, an event touches an occurrence only
through its owner, and a finished run cannot overwrite a newer view — an old run's late completion
detaches silently. A refresh carries the selection generation it was sent under, and a commit records,
on every occurrence it affects (whatever that occurrence's state), the generation that marked it: the
frames of a refresh sent before the mark may still render their data or outcome, but never clear it —
the card shows the older selection's result as `success`, then `ready`, still stale (`in-progress` and
`no-data` likewise), until a refresh started after the commit replaces it (#550). A stream that ends without `refresh_completed` is a transport failure: content is
RETAINED, the pending occurrences go stale, and one notification with `recover: "retry"` offers the
new refresh; nothing replays itself. An abort click renders the `abort` state at once, with the reason
naming it `abort.requested` — a REQUEST, not an outcome. The server's answer is the honesty boundary
(#356): a `202` sets `abortAcked` (explicit cancellation was recorded) and the terminal frame closes
the refresh; a `404` — the finished-refresh idempotence, or an abort that was never the caller's to
make — sets nothing, the chips re-render `abort not confirmed`, and the terminal frame (or the
stream's end) decides what really happened: a target whose real outcome was `ok` has its delivered
state restored, because a server-aborted target never reports `ok`. The stream stays open through the
abort either way — the server's own terminal frame, never the click, ends the refresh client-side.

A target the refresh's own abort cancelled ends with the `abort` outcome, whichever ends first: the execution's
cancel or the engine's read of the abort flag (#435). The route raises the flag before it cancels, so on the owning
instance the target is recorded as `abort` and its `visualization_status` frame reports `abort`. When the flag only
becomes readable after the target was recorded (another instance's request, read through the remote poll), the earlier
status frame can report `error`; once the refresh observes the request and ends `ABORTED`, its terminal frame and
durable target summary report `abort`, and the chip settles there. An execution aborted with no request on the
refresh (the executor's own abort) stays an `error` at the `abort` stage and the refresh `FAILED`. A delivered `ok`,
an ordinary error and a timeout keep their recorded outcomes.

A small chart card keeps a renderer body of at least `var(--space-16)` (64 px), including
when its heading wraps. The chart adapter mounts the engine's `svg.dp-chart` into the body
before it measures (#987), so the minimum applies to its first draw too. The card grows to its
minimum content height inside the fixed grid slot, whose existing overflow scrolls the whole
bordered card; grid row spans do not change. Tables and KPIs keep their sizing. Border states,
the hidden chip and reduced-motion behavior remain the same (#536).

Notifications are structured — `{instanceId, scope, severity, code, message, retryable, recover}` —
deduplicated per outcome, delivered to the adapter and `options.onNotification`, and recovered ONLY
through `instance.recover(intent)`. A `dashboard.runtime.configuration_stale` (409) publishes the
outcome with `recover: "reload"` and disposes the instance.

The client's own codes are the reason words above plus: `transport.disconnected` (a stream that ends
without its terminal frame), `transport.stalled` (a stream that delivered no byte for three heartbeats;
retryable, `recover: "retry"`), `transport.bad_answer` (an error answer that is not an envelope),
`host.hook_failed` (a `requestHeaders` or `fetch` hook that threw, rejected or returned an invalid
value), `host.header_refused` (a header name or value the client will not send), and
`host.session_ended` (a 401; not retryable). A notification carries `retryAfterSeconds` when a 429 or
503 answered with `Retry-After` (whole seconds, or an HTTP date turned into seconds from now, never
negative, capped at 3600 — the client does not retry by itself), `sessionEnded: true` on the
session-ended notification, and `userMessage` — the error's `user_message`, preserved as its own
member (null when absent). In proxy (relay) mode a notification's `message` is the error's
`user_message` when it is a non-empty string, else the runtime's fixed sentence — never the technical
text. In session mode each path keeps the text it showed before relay mode existed: a failed bootstrap,
and a parameters-only instance's failed evaluation, show the server's message; a failed refresh stream
and a board's failed parameter evaluation show the runtime's fixed sentence. Every HTTP failure also writes one
`host.log` diagnostic carrying the technical `message` and the `userMessage` side by side, whatever the
displayed text was.

A 401 on config, parameters, refresh or abort suspends the instance: it invalidates every outstanding
response, cancels locally, marks every card stale, and sends nothing further until `recover("retry")`
reloads the configuration; `onSessionEnded` (or the `host.session_ended` notification) fires once. The
abort the client posts on `dispose()` — and the one it posts for every running refresh when the page is
left for good (`pagehide` with `persisted` false) — is sent with `keepalive` so the browser completes it
after the page is gone; the pagehide listener never disposes the instance. The chart engine's own number
and date text does not follow `locale`, `timeZone` or the format hooks in this version.

A renderer rejection (`render.failed`) also writes one browser `console.error` with the fixed
`[Datapipelines dashboard] renderer failure` prefix, occurrence name, code, message (at most 300
characters) and first four stack lines (at most 300 characters each). Renderer errors can quote
values, so the diagnostic is bounded text, never the error object, figure or bindings. The card
and notification retain their fixed public sentence; late or disposed renders cannot publish a
diagnostic. A render deadline keeps its distinct `render.timeout` state reason. A chart engine's
refusal (#987) is the chart's answer, not a fault: the card shows the refusal's fixed sentence as
text — only a sentence the runtime itself built from the engine's refusal, never words that arrived
from anywhere else — the code reported stays `render.failed`, and no console line is written.

The parameter lock (§5.6 of the record) covers the WHOLE attempt — the server call AND the host's
asynchronous application of the accepted state: the gate releases, the committed state installs and
the timer clears only after `renderParameters` resolves, with the attempt re-validated first (liveness,
its finished flag, lock ownership). The absolute deadline stays live through the render: an expiry
mid-render publishes the timeout, frees the gate for a NEWER attempt, and the late render changes
nothing and releases nothing it does not own. The deadline is enforced by the ABSOLUTE clock at both
admission points — a response is refused before the adapter is invoked with it, and a resolved render
again before anything commits — so an overdue arrival changes nothing even when the timer's callback
has not fired yet; the boundary is inclusive (an arrival exactly at the deadline is admitted,
strictly after it is `parameters.superseded`). A rejected render (or one that throws synchronously)
follows the same bounded path: the attempt terminates exactly once and a recoverable
`parameters.render_failed` outcome is published. Reset's install yields the same way — a baseline
re-rendered while a newer evaluation was accepted does not clobber the newer revision.

The page policy needs nothing for the charts (#987): the chart engine writes no style element, no `style`
attribute and no markup string — every element it draws is created with `createElementNS`, its attributes set with
`setAttribute` and its text with `textContent` — so no host pre-places a marker, no library stylesheet is loaded and no
policy directive is widened. The interaction layer (#990) keeps the same rule: its card, crosshair and focus ring are
engine primitives through the same writer, its dimming is a class the stylesheet styles, and its listeners are added
with `addEventListener`, never an event attribute. A chart drawn — and hovered, switched and walked with the keyboard —
under the strict policy produces no violation. The CSP collector exempts
nothing (#987): every refusal, from the harness or from an application URL, including vendor and page-loader scripts,
fails the browser test and retains its source location.

## 7. The first-party pages (L3b)

The app's own surfaces over the runtime: the flat catalog (`GET /dashboards`), the tabbed,
version-explicit workspace (`GET /dashboards/{id}?version=&tab=`), the sidebar's Dashboards
branch and the events pane. Every handler is a session-authenticated GET declaring
`dashboard.read` — D50 makes every reader an executor, and the pages must not declare
`dashboard.execute` to "simplify" — except the events pane's fragment, which floors at
`dashboard.execute` with the refreshes route it mirrors, the Keys tab's fragment, which
floors at `dashboard.key.bind` (the lowest row whose cells match the tab's visibility), and
the lifecycle dialogs, which floor at their verbs' own permissions
([Auth §7.6](auth.md#76-operation-matrix--the-permission-catalog-authoritative)'s Surfaces cells carry the routes).

**The catalog and the sidebar branch (D58, #400).** `/dashboards` is the flat CATALOG — the
pipelines catalog's shape, one row per dashboard the caller may read (or the matches of
`?q=`), each row linking the workspace. The L3b tree page is retired: the folder tree is the
SIDEBAR's navigating-tree branch (the link to the catalog, a separate toggle, the lazy panel)
— using the reusable REST search-and-tree component since #460 (ui-screens §3.4).
Initialization loads closed top-level nodes only; expansion exhausts bounded pages of immediate
children. Name search returns every matching path with ancestors, initially expanded; clear closes
all folders back to the normal top level. Both browse and search filter through the service's lens
before metadata projection. The flat catalog retains its existing server-rendered search contract.
A row — catalog or tree leaf —
opens the workspace through prepared main-content navigation (#460, §6.4). A draft-only dashboard's row says so (`draft v1 pending
release`): the list page's promise, kept as a ROW state.

**View as.** Authors, workspace administrators and super admins can search for an end user on
a board whose source or picker reads that person's id. The workspace pins the resolved version
across search, config, parameters and refresh. The first pick starts the runtime and displays
the returned label above the results. Stop clears the view. Search terms, selections and the
current label live in memory and are cleared before saving a navigation snapshot.

**The workspace.** One URL names one dashboard, one viewed version and one tab. The
resolution is the family's: the working-version read through the lens first (absent,
foreign or lens-hidden is the family's 404); `?version=N` through
`findServedVersion` (#369's rule — a DRAFT only to the everything-lens, DISCARDED to
nobody, anything else the family's 404 NAMING the version); the default is the current
RELEASED version, else the admitted draft, labelled (`v1 · draft`), else the choose-a-version
state (#537, the sibling families' rule 3). The draft is re-read through `findServedVersion`
with the caller's lens; a narrowing lens never serves it. A draft selected by default carries
its number on `data-dp-dashboard-version`, so the Board pane boots that draft directly without
a redirect or second click; a released default keeps the runtime's `"released"` channel.
A version that resolves but cannot run (a pin that does not hold, a source no longer read-only)
is the Board pane's REFUSAL state — the code and sentence the runtime's read refused with,
the NAME still in the `h1`, never a blank pane, and no chart script loads. **No served release,
none named and no admitted draft is NOT an error (#409): the choose-a-version state** — the
heading shows the dashboard's name and offers the admitted history, with the sentence saying
there is no release yet. This remains for a caller whose lens hides the draft, or a dashboard
whose versions are all discarded; #537 supersedes #409's choice only for an admitted draft.
The six tabs:

- **Board** — the Board tab is a full-height column: `.dp-ws-root` flexes and its panes shrink into it,
  so `<main>` does not scroll and the activity dock stays visible (#612). The board page, reorganised
  by #473: when the VIEWED version can run (the same read the client's bootstrap performs), the chart engine's
  files in their load order (§6.4, #987), then the runtime, the chart kind and the table and KPI renderers, in that
  order, the glue (`static/js/dashboards-page.js`) booting the runtime without a `charts` option (§6.1) and the
  FILTERS panel as the
  adapter's `parametersContainer` (§6.2 — the parameters pane lives BESIDE the chart container,
  never inside it, so no adapter's mount scope claims it and §2.2's breakpoint measures the
  board beside it; when the board region is 820 px or narrower the panel is a drawer announced by the toolbar's Filters
  button — a 1280 px window with the resource browser shown reaches it (202 px menu and 300 px browser leave <main> 778 px,
  less its `--app-main-pad` on both sides, ui-screens §3.6) — opened from it and closed on Escape or on leaving the Board tab with focus returned —
  its Close button heads the drawer and the pane mounts after it, so the drawer opens at the top of
  the form with focus on Close and the next Tab reaches the first field (#496) —
  and a widening of the board region back past the breakpoint ends an open drawer's state with it,
  including a resize of the resource browser at a fixed viewport;
  explicit action buttons are the pane's last children, including on a board without a parameter
  set (#543); a visible parameter OR an explicit button counts as filters-panel presence. On a board
  with neither — no parameters declared or every one hidden by the server's state, and no buttons — the
  page reserves no panel and shows no trigger, and a change re-fits the charts; the pane's rows
  speak the design system — a failing parameter's row is the field-error voice (the sentence,
  the catalogued code as a muted mono chip, the control in the vendored error border, #498),
  the row flows inline so the sentence wraps as prose at the row's width and the chip follows
  it or drops to its own line, never past the panel's edge (#507),
  and every checkbox or radio option is one row of a two-column grid, box and label centred,
  the caption and the note/error rows full-width (#499)) — the refusal
  region, and beneath the board the ACTIVITY DOCK: three tabs (Events, the live witness's
  events, `scope: "dashboard"` only; Errors, the error slice; History, the refreshes partial
  rendered AT LOAD — the same read the Refreshes tab's fragment route serves, whose bounded poll
  keeps it fresh) with count badges, a view-only Clear and a collapse. A board taller than its
  region scrolls inside the region, never `<main>`: the page grid pins the toolbar, the board and
  the dock to their own rows, the board keeps two grid rows (`--dp-board-floor`, 160px) and the
  dock's row gives way below that (#783). The dock's height is the shared `splitter.js`'s third
  pane ([UI Screens §4.4](ui-screens.md), #783): a `role="separator"` grip (drag, Arrow ±16px,
  Shift ±64px, Home/End, double-click back to the 200px default), floor 120px, ceiling the
  board's 160px, `--dp-dock-pane-h` on `<html>` remembered under `dp.pane.board-dock` and
  restored before first paint, so it survives a tab switch, Back and reload; collapse hides the
  grip and expand restores the height. The toggle names its action: it reads Expand while the dock is collapsed and Collapse while it is open, with `aria-expanded` matching, both set in `setCollapsed` (`dashboards-page.js`), so the automatic default, a tab click, a board action and the button itself always agree (#842). The dock starts collapsed when its 200px default would leave the board row below `--dp-board-auto-collapse-below` (320px: the 160px floor plus a 160px drag margin, the editor’s threshold), unless a remembered `dp.pane.board-dock` height says the person chose one. Until the first dock gesture the default follows the board page as it resizes; a tab click expands the dock, and a tab click, the collapse button or a splitter resize/reset makes the state the person’s. An explicit board action also ends the default and opens an automatically collapsed dock to show its outcome; a dock the person collapsed stays collapsed. Both docks use app.css’s shared handle class and cursor locks (#800/#801). Arrivals use prepared main-content navigation (§6.4,
  #460): the board mounts per arrival without a document load. Disposal stays the
  `htmx:beforeHistorySave` hook, which also runs the mount's teardown — the drawer's Escape and
  resize-close listeners, the tab-leave and filters observers — so a board revisited in-shell
  holds one listener set; the dock's height is not the page's to strip.
- **Overview** — the viewed version's definition, read-only: the sources with their pinned
  pipeline versions and statuses, the parameter set, the pinned visualizations with each
  pin's status, and the layout summary. DRAFT pins are available during draft preview and
  must be released before publication. No authoring control anywhere: the browser
  never authors a dashboard (#396) — agents author over MCP, and a person releases from the
  Versions tab.
- **Refreshes** — the refreshes listing full width (the same partial route; since #473 the board
  pane's beside-board copy lives in the Board tab's activity dock's History tab instead).
- **Dependencies** (#876) — what the viewed version pins, transitively (its parameter set, source pipelines and
  visualizations, then their templates, imports and datasources), as a graph and a list drawn by the shared
  Dependencies pane ([ui-screens §4.21](ui-screens.md)); the Overview tab lists the direct pins only.
- **Versions** — the admitted history (newest first, served/draft/discarded markers; created and
  released relative in the cell, absolute UTC on hover — the keys page's shape, #422) and the
  lifecycle verbs' dialogs in the pipeline dialogs' shape: Release (the ONE D61 consent —
  "Also release these N draft visualizations" — cascading a DRAFT visualization pin through
  its own gate in the dashboard's transaction; the set and the sources have no cascade and
  refuse as before; the form posts `bodyHash`, the hash of the draft the dialog read, and the
  release is made AT it — a draft changed after the dialog opened is refused
  `dashboard.version.conflict`, never released silently, #416; #397's generic dependency-aware
  dialog is HELD and is NOT this), Purge
  draft, Discard (naming where the pointer falls back, D60), Restore, Purge version, Switch
  (make current), Purge dashboard (typed confirm, sole-draft only). Every dialog's POST
  calls the SAME service the REST route wires, is session-only, is audited exactly as the
  REST route audits it (#332: each cascaded visualization's own event first, then the
  dashboard's own), and answers `HX-Redirect` back onto this tab with a flash toast — a
  lifecycle change moves the version set the whole page reads. The typed confirm is checked
  BEFORE the service; refusals ride the family's real 4xx.
- **Keys** — the `dashboard` keys bound to this dashboard (the folder itself or an
  ancestor), read-only, each row linking the Keys page's binding editor. Rendered — and
  fetched — only for a caller with `dashboard.key.bind`.

Tab state is IN-PAGE (`static/js/dashboards/workspace.js` over the SHARED tab core
`static/js/workspace/tabs.js`, the one admission and transition rule; the pipeline editor's
`pipeline-editor/tabs.js` runs the same machine since #420): a tab switch swaps no version and cancels no poll, the
URL's `?tab=` moves with a pushed history entry of the workspace's own (#402,
`static/js/workspace/history.js`, tab only — version switches use prepared main-content navigation) so
Back/Forward re-select the tab in page (a cached restore re-wires the strip once and shows the
tab it left), and lazy tabs (Overview,
Refreshes, Versions, Keys) load their fragment once, on the tab's first activation — a
hidden tab causes no fetch; the Dependencies pane reads its tree once on first activation the same way (#876). The Board pane's reveal runs the runtime instance's OWN
`resize()`, and the composite host observer places the grid when a `?tab=versions` deep link
reveals its 0-wide board, so a chart that booted while hidden re-fits its slot.
Every version switch preserves the rail through prepared main-content navigation (#460; the chart engine's files run once per document, §6.4), and
the version selector over the admitted history renders those deep links. **The draft
preview is the named-version view**: `/dashboards/{id}/preview?version=N` answers 303 onto
`/dashboards/{id}?version=N&tab=board`, so #369's deep links land in the workspace's Board
tab viewing exactly that version — the banner became the viewed-version chip the top bar
prints (the truth about what is on screen, "v2 · draft", never "latest release").

**The visualizations workspace (#399).** `/visualizations` is the flat catalog (`q` searches name,
display name and description) and the rail's Visualizations branch is the same lazy tree with the
same search box. `/visualizations/{id}?version=&tab=` is the version-explicit workspace on
`visualization.read` alone — a DISCARDED or lens-hidden version is the family's 404, a malformed
version a 400 that never echoes it. Its six tabs ([ui-screens §4.24](ui-screens.md)):

- **Preview (test fixtures)** — the default: the viewed version's saved test cases in the
  runtime's FIXTURE mode (§3.4.1's capability page's mount and builder — `PreviewViews.page` writes
  the same per-case configuration, keyed by the version), one case at a time. It renders FIXTURES
  only; live data runs inside a dashboard, under `dashboard.execute` — the page never executes.
- **Overview** — the version's definition, read-only (the renderer, the inputs,
  the transform pin and its status, the test-case count, the body hash).
- **Evidence** — the version's test runs (§3.4), newest first, capped at 100 and saying so; a
  run's screenshot through the existing screenshot route, else "no screenshot".
- **Used by** — the dashboard versions pinning this visualization, read through the caller's
  dashboard lens, each linking its dashboard's workspace.
- **Dependencies** (#876) — the opposite direction: what the viewed version pins (its transform block's template
  and that template's imports), drawn by the shared Dependencies pane; a chart with no transform says
  "No dependencies".
- **Versions** — the history (created and released relative in the cell, absolute UTC on hover,
  #422) and the lifecycle verbs' dialogs: Release (the refusals before the
  button, in the service's order — §3.1's test case and transform pin, then §3.4's evidence gate —
  and, since #876, the shared release plan — one checked row per DRAFT dependency, posted with its
  `tree_hash` ([UI Screens §4.3d](ui-screens.md)), D61; the form posts
  `body_hash`, the hash of the draft the dialog read, and the release is made AT it — a draft
  changed after the dialog opened is refused 409 with nothing released: since #876 the plan's
  `tree_hash` covers the root's draft, so the code is `visualization.release.plan_conflict`
  (`visualization.version.conflict` before #876), except that §3.4's
  evidence gate judges the CURRENT body and answers first when the new draft has no green run,
  #416), Purge draft,
  Discard (naming the D60 fallback), Restore, Purge version, Switch, Purge visualization (typed
  confirm, sole-draft only), and the Export link (§3.3). Every POST calls the SAME service the REST
  route wires, is session-only, is audited as the REST route audits it (a cascaded template's own
  event first) and answers `HX-Redirect` back onto this tab.

Every version switch uses prepared main-content navigation (§6.4), retaining the rail; a selected version's
page loads the chart engine's files, then the preview runtime (#987). The choose-a-version state mounts no chart.

The visualizations workspace's tab switches go through the same history helper as the dashboards'
(`static/js/workspace/history.js`, family `visualizations`, tab only — the pushed-entry wording of §7's
dashboards workspace above; the shared pane glue `workspace/panes.js` carries it, so Back/Forward
re-select the tab in page and a cached restore re-wires the strip once, #426). The parameter-set
workspace does not adopt tab-only history: its sections use prepared main-content links
(`?version=&tab=history` — the History arm renders no live form), there is no in-page
switch to make navigable, and the browser's own history already carries every section and version
change (#426). The templates workspace adopts the helper after #398's rework lands (follow-up to #426).

## Appendix A: Change Log

| Date | Version | Author | Change |
|---|---|---|---|
| 2026-12-11 | v0.114 | 1244 (#1244, the inventory's plan) — renumbered at merge after #1231's v0.113 | §5.7's inventory expands each depth's frontier in a step of its own, so its run time no longer depends on which tables have planner statistics and its report is unchanged. |
| 2026-12-11 | v0.113 | 1231 (#1231, chart render warnings and refusals) — renumbered at merge after #1234's v0.112 | **§6.1:** `chart.rule.null-position` also names scatter (null `x`, `y` or `size`, or an unreadable time `x`) and histogram (null `x`); `chart.rule.negative-part` leaves the `severity: "warning"` list and sits with the engine's six render refusals (`state` `"refused"` → `render.failed` on the card, §6.3/§6.6), naming radar beside pie, funnel and treemap. Text only: no code, schema, route, tool or permission row changes. |
| 2026-12-10 | v0.112 | #1234 — renumbered at merge after #1079's v0.108 | **§3.3:** a dashboard's end-user lookup travels: the export's `templates`, `manifest.template_pins` and `manifest.datasource`, the two places an import reads templates from, the indexed refusal of an unrelated one, the order of judging and writing, one bundle saved or none. |
| 2026-12-10 | v0.111 | #1136 — renumbered at merge after #1079's v0.108 | **§6.5:** a bound key's refresh streams are counted by the end user each names and then by the key, in place of the per-user cap; a "View as" member's by the person and then by the member. The request rate stays the key's. |
| 2026-12-09 | v0.110 | #1134 — renumbered at merge after #1079's v0.108 | §4.4 adds working-version search and test runs through MCP. |
| 2026-12-09 | v0.109 | #1133 — renumbered at merge after #1079's v0.108 | **§2:** Lookup document, bound query and trial. **§§5–7:** View as search and session adapter lifecycle, concrete version pinning and Stop. |
| 2026-12-09 | v0.108 | 1079 (#1079, conformance and docs) | **§2.1.2:** a choosing table for the fifteen chart types (what each answers, and when another type is the better choice), in the order of [Enumerations §63](enums.md). **§2.1.3:** `mark_count` is the marks a chart draws counted by its type, the visualization tools' `tests` description the authority for every type (the bar's cells kept as the example). No schema, rule or count changes. |
| 2026-12-06 | v0.107 | 1135 (#1135, a picker that depends on the person) | **§2.2:** validate's `reads_end_user` also counts the pinned set's pickers (a query that binds `:end_user_id`), and is omitted when that cannot be decided. **§5.2:** a `dashboard` key's parameters answer projects each inline error to its code, a fixed sentence and an allowlisted `reason`. **§5.5:** both evaluations bind the decided id as `:end_user_id` (never the render context); a selection of that name is refused `unknown_parameter`; an undecided set demands the header, then is `409 parameter.evaluate.end_user_required` (`undecided`); the set's own surfaces refuse a set that reads the end user (`reads_end_user`). **§5.7:** an evaluation's record carries no value; the operator's inventory, an executable read-only procedure over every stored set version and each picker's exact pins through transitive imports, conservative (it clears only plain-text bodies it read completely; `reserved_control`, `names_end_user`, `dynamic_template`, `unresolved_pin`, `ineligible_dependency`, `malformed_dependency`, `malformed_set`, `cycle` and `cutoff`, each with object, version, field and pin path, reported before the edge is pruned), its fail-fast `psql` invocation and the exit-status and `inventory_complete` checks before any row is read, its interpretation, the findings to clear before activation, and the rollback with the relay document §3.10's prerequisite. |
| 2026-12-04 | v0.106 | 1124 (#1124, the end user's id) | **§2.2:** a source binding or an outgoing override of the reserved `end_user_id` is refused (`body_invalid`, `end_user_bound` / `end_user_overridden`), a required `end_user_id` is never unbound, an import and a discarded version's restore judge by the same rules, and validate answers `reads_end_user`. **§2.3:** the id's bound lives at the runtime. **§5.2, §5.4, §5.5:** the parameters and refresh routes judge `DP-End-User-Id` after the dashboard resolves — `403 dashboard.end_user.refused` (`caller_may_not_send`) from a signed-in session (an `mcp`, `endpoint` or `server` key is refused by its kind first, `403 endpoint.key_kind_refused`), `400` `repeated`/`empty`/`too_long`/`bad_character`, `400 dashboard.end_user.missing` when the dashboard reads the end user and none came — and the plan gives the id to every source whose release declares it, after bindings and overrides. **§5.7:** the refresh record gains nothing; the id is stored with each execution's parameters, including its own `execution_started` event's parameter list (kept and replayed with its event history), readable by the members who may read that execution and by nobody else, and in no other event or failure; a member may run such a pipeline with any value (not hidden from members). |
| 2026-11-30 | v0.105 | 1120 (#1120, the relay document) — renumbered at the spec sync after #1126's v0.104 | **§6.5:** the relay's wire contract moves to the new relay document `dashboard-relay.md` (one paragraph and a link); the section keeps the two credential modes as the client sees them, fixture mode and one key one budget (shortened); the reference relay's bullet keeps its settings and points to that document's section 13, which now lists its tests and why the list of refreshes is not relayed. **§6, §6.1, §6.4, the Status line and the v0.83 and v0.103 rows:** the browser library is named the datapipelines-dashboard client (the runtime's quoted sentence "charts are drawn by the datapipelines client library" is unchanged). **§5.8:** the sentence on the `dashboard` key points to the relay document for the wire contract and keeps §6.5 for the two credential modes. **§5.9:** the client's name across a line break. No route, tool or permission row. |
| 2026-11-29 | v0.104 | 1126 (#1126, the KPI card's currency) | **§2.1.2:** a KPI's `format` gains `currency(XXX)` — three capital letters, an ISO 4217 code the server knows, the chart's form — refused at save at `format` when the code is unknown, naming the code; the bare `currency` stays valid and keeps meaning `currency(USD)` for older documents. **§6.3:** the KPI card reads the code from the format and passes `{ style: "currency", currency }` to the formatter hook, with the bare word's US-dollar meaning in one named constant. No route, tool or permission row. |
| 2026-11-28 | v0.103 | 1127 (#1127, the error reference) | **§5.9:** the error reference — one served document (`dashboards-errors`, the agent skill's) collecting every 400+ answer of the four runtime routes, the stream's failure frames, the datapipelines-dashboard client's own codes and the reference relay's codes, with status, `details` members, both texts and the handling per code; guarded both directions by `DashboardErrorReferenceE2eTest` (the walk) and `DashboardErrorReferenceCoverageTest` (the backward scan). No route, tool or permission row. |
| 2026-11-26 | v0.102 | 1123 (#1123, the client's host hooks) | **§5.3:** the served `timeouts` carries `heartbeat_seconds` for the stall watchdog. **§6.1:** the `host` option and its member table; `options.onStreamEvent` and `options.parameterLockSeconds` documented as not hooks. **§6.5:** relay mode's default `credentials` is `same-origin` (`host.credentials` may choose `include`/`omit`), with the forged-request note. **§6.6:** the codes `transport.stalled`, `transport.bad_answer`, `host.hook_failed`, `host.header_refused`, `host.session_ended` and the members `retryAfterSeconds`, `sessionEnded`, `userMessage`; relay mode shows the person's text or a fixed sentence while session mode keeps each path's own text; a 401 suspends; dispose/pagehide aborts use `keepalive`; the chart engine's text does not follow the hooks. No route, tool or permission row. |
| 2026-11-26 | v0.101 | 1119 (#1119, the reference relay) | **§6.5:** the reference proxy follows the relay document's rules (R1–R25 and, for the client's files, S1–S6): its own `proxy.*` envelopes for a bad path, a missing sign-in, an over-limit body and a failed or late upstream; the stream and no-store answer headers; a bounded body and memory; the upstream closed when the browser leaves; and the client's public files served behind `RELAY_CLIENT_FILES=on` with no key. No route, tool or permission row. |
| 2026-12-02 | v0.100 | 523 (#523, promotion walks the tree) | **§3.3:** promotion lands one object per step, a dashboard's pins as steps of their own sent before it; the aggregate ceiling stays on the import envelopes only, no ceiling on a promotion step or arm (O19). **§4.1** and **§5** (refresh isolation): the promoter's lens is R2a — current version released and a released version newer than the newest one the target stores, each family by its own row. |
| 2026-11-27 | v0.99 | 1117 (#1117) | **§2.1.2:** A chart whose occupied category-band marks run under one CSS pixel refuses the draw with `chart.rule.category-density` (axis, categories, groups), recoverable in a larger frame; the row and mark caps win. |
| 2026-11-27 | v0.98 | 1103 (#1103) | **§2.1.2:** Refuse gauge bands outside the domain or not ascending and a target outside it at save; bands may stop short of the end. |
| 2026-11-27 | v0.97 | 1077 (#1077) | Radar: category spokes, shared radial scale, polygons and selected-point cards. |
| 2026-11-27 | v0.96 | 1076 (#1076) | Sparkline: one measure, bare frame, last-value fit and selected-point card. |
| 2026-11-27 | v0.95 | 1071 (#1071) | **§2.1.2:** Histogram distributions, nice target bins, whole count ticks, share, cards and keyboard navigation. |
| 2026-11-27 | v0.94 | 1069 (#1069) | **§2.1.2:** Combo layers, shared axis scales, per-layer caps, card and bar hover. |
| 2026-11-27 | v0.93 | 1102 (#1102) — renumbered after #1094’s v0.92 | **§2.1.2:** Linear count value axes mark whole numbers, including domains with whole ends; fractional authored domains, log scales and normalized shares keep their ticks. |
| 2026-11-26 | v0.92 | 1094 (#1094) | **§2.1.2:** A line or area's number x writes its unit after the axis title and the tooltip's x value, never a tick. |
| 2026-11-26 | v0.91 | 1078 (#1078) | **§2.1.2:** Treemap channels, leaves, colours, caps, fitted labels, cards and keyboard access. |
| 2026-11-26 | v0.90 | 1075 (#1075) | **§2.1.2:** Add gauge: one aggregate on a 240° arc, tone bands, target and key-only legend. |
| 2026-11-26 | v0.89 | 1074 (#1074) | **§2.1.2, §6.1, §6.3:** Add funnel stages, labels, width and share rules, fixed twelve-stage cap, cards and keyboard navigation. |
| 2026-11-26 | v0.88 | 1073 (#1073) | Add waterfall running changes, total, fitted labels and key-only legend. |
| 2026-11-25 | v0.87 | 1072 (#1072) | Add box distributions and their fixed cards. |
| 2026-11-24 | v0.86 | 1070 (#1070) | Add heatmap: two category axes, shaded cells, optional fitted value labels and a fixed card. |
| 2026-11-24 | v0.85 | 1068 (#1068) | Add the pie family: parts of a whole, one value split by series, a ring or disc, at most eight slices. |
| 2026-11-22 | v0.84 | 1062 (#1062, js-rendered T1) | **§2.1.2:** the scatter family (its schema file served beside the others): one point per row over two continuous positions, `y` quantitative only; `color` a series or a shade; `size` the bubble's diameter, its area following the value, from `range` (default `[6, 40]`); the rows not drawn and their three warnings; a row outside an authored domain drawn at the axis's end; log on both axes, `zero` false by default; the value axis refits on a switch, x does not; at most 1,000 rows drawn. The skeleton's `size` is used. **§6.3:** the scatter's card on hover (the nearest point within 24 px, a ring in its colour). No route, tool or permission row. |
| 2026-11-22 | v0.83 | 1064 (#1064, js-rendered T13) | **§6:** an embedding host loads the runtime inside the datapipelines-dashboard client. **§6.4:** the client — `/js/datapipelines.js` (the engine's files in load order, then the manifest's five runtime files) and `/css/datapipelines.css` (the six sheets, the light theme among them), each source followed by one newline, joined by the application once per process and served under every script's rule; another theme loaded after it; the font files allow any origin. Decided by the js-rendered charts record (§4.11, O-10, §8 A6/A12) and the owner's ruling of 2026-11-21 (the light theme in the stylesheet). |
| 2026-11-21 | v0.82 | 1053 (#1053, js-rendered G5) | **§2.1.2:** the bar's `shade` takes `scale: "diverging"`: `mid`, zero where left out; seven steps, the same distance from the middle on both sides reaching the same step, the farthest shade setting the reach of both arms; the legend's two numbers (the end a drawn shade stands at in its exact text, the other its mirror around the middle); no legend when an end is not finite. The engine's render refusal for a diverging scale is taken out; the look contract's thirteen tokens (waterfall, gauge tones, the two-sided ramp) are set in `app.css`. No route, tool or permission row. |
| 2026-11-21 | v0.81 | 1050 (#1050, js-rendered G2) | **§2.1.2:** the bar's `color` in two forms, a series or a **shade** (colour by value): the shade's aggregate per bar, the seven-step sequential ramp, the null fill, its legend (places, compact, minimal, `null`, not a switch), exact numbers in the legend and the tooltip line, `stack` and `fields` refused beside it, only `sequential` admitted and a render refusal for a diverging scale handed to the engine (taken out in v0.82, #1053); the skeleton's `size`, `count` and `level` shapes, used by types that come later; a layer's shape judged by its own mark; save codes `chart.shade.mid_invalid` and `chart.size.range_invalid`, and `chart.measure.not_numeric` / `chart.category.nullable` on the new shapes. No route, tool or permission row. |
| 2026-11-17 | v0.80 | 1010 (#1010) | **§6.3:** a chart that carries a legend switch is a `group` on the page, not an image (owner ruling 2026-11-16, option 2 of #1010): named and described by its `title` and `desc` as before, everything in it but the switches hidden from assistive technology, and a switch answers a press (a click aimed at the entry or its text) as well as a pointer click; a chart without a switch and the server's standalone picture stay `role="img"`. No route, tool or permission row. |
| 2026-11-16 | v0.79 | 1008 (#1008) | **§6.1:** every render warning code the chart engine has carries its own fixed sentence on the page — `chart.rule.null-position` and `chart.rule.log-nonpositive` gain theirs and `chart.rule.non-finite`'s no longer names the bar; `chart.rule.null-position` also covers a position that cannot be read, `chart.rule.log-nonpositive` every type with a log axis, and a code the adapter does not know shows the general sentence. No code, route, tool or permission row changes. |
| 2026-11-15 | v0.78 | 990 (#990, js-rendered F6) | **§6.3:** the picture describes itself — `role="img"`, a `title` (the chart's name) and a `desc` (type, series, mark count, then the occurrence's `description`), the card body without a role or label; the new sub-section on what a chart does on the pointer, a click and the keyboard: one interaction layer for every type, hover highlight and dimming, the bar group and stack card (a stack's card heads with the category and the stack's total), the line and area crosshair, the card that shows what fits (look contract L8), the cut-text card, the legend switch kept by the adapter, one tab stop with a focus ring, motion. **§6.4:** the layer loads directly before the chart adapter; the stylesheet applies `--chart-tip-shadow` to the tooltip card and styles the layer's classes. **§6.6:** the layer needs nothing from the page policy. Decided by the js-rendered charts record (§5.3) and the look contract (L7, L8). |
| 2026-11-15 | v0.77 | 989 (#989, js-rendered F5) | **§2.1.2:** the chart document's line and area families (their schema files served beside bar's; the save judges a document by the file its `mark.type` names); the position shape (a continuous `x`; a temporal `x` on line and area has the one form position); `curve`, `points`, `labels: last`, the names at the lines' ends (`legend.orient` `direct`); the area's stack and its zero baseline; on every family `fields` (2 to 8), `unit` (16 characters), `encoding.tooltip` (6 details), `scale.type: "log"` and `scale.zero`; save codes `chart.scale.log_unsupported` and `chart.scale.domain_log`, and `chart.measure.not_numeric` / `chart.category.type_mismatch` on a position. **§6.1:** render warnings `chart.rule.null-position` and `chart.rule.log-nonpositive`. No route, tool or permission row. |
| 2026-11-15 | v0.76 | 988 (#988, js-rendered F4) | **§2.1:** the worked example drops its note on the retired kind, and the `renderer.kind` row says any other kind is refused as an unknown kind. **§2.1.2:** the chart paragraph keeps only its pointer to the engine. **§6.6:** the paragraph on the vendored bundles' two source patches (the colorbar reset and the heatmap hint) is removed with the bundles; nothing in the product draws through them. **Status line:** the earlier entries name no chart library. Text only: no rule, code or error code changes. |
| 2026-11-15 | v0.75 | 987 (#987, js-rendered F3) | **§6 opening:** the first-party runtime's bytes are pinned by `FirstPartyRuntimeAuditTest`. **§6.1:** `init` refuses a `charts` key with `init.invalid` and the sentence "charts is no longer an option: charts are drawn by the datapipelines client library"; the render warnings are the chart engine's (`chart.rule.null-category`, `chart.rule.non-finite`, `chart.frame-too-small`, `chart.text.width-missing`) and `chart.token-refused` naming its token; no rows is the no-data picture, not a warning; bootstrap validates the adapter, then the renderers. **§6.2:** the mount refusals lose the four chart-library rows; `init.invalid` carries no `details`. **§6.3:** the chart adapter draws with the js-rendered engine (four states, a refusal's fixed sentence on the card, the DOM writer only, the look contract's token grammar at each draw); the library converter is gone. **§6.4 (new content, same number): the chart engine on the page** — the engine's files served from the engine module under `/js/js-rendered/`, the page's load order, the chart tokens set once in `app.css`, `--chart-pad` on the chart's card. **§6.6:** the small-card minimum holds on the engine's container; an engine refusal's sentence on the card; the page policy needs nothing for the charts (no marker, no library stylesheet); the CSP collector exempts nothing, the empty-style hash filter is gone. **§7:** the Board pane, the Overview bullet and the two version-switch sentences describe loading the engine's files, without a bundle. **§2.1:** the pages draw charts with the product's own engine. Decided by the js-rendered charts record (O-13, §5.1, §5.4) and the look contract's §5.1. |
| 2026-11-15 | v0.74 | 986 (#986, js-rendered F2) | **§2.1, §2.1.2:** the retired `plotly` kind is refused as any unknown kind (`details.reason` `unknown_kind`, the message listing the allowed kinds), no longer by a message naming `chart`. A chart save has two layers, the schema and the save rules: the declared library's support table, `chart.unsupported.<field>` and the write response's `warnings` are gone (js-rendered record O-13), and a save never draws the chart (O-12). **§3.4:** the mechanical check draws each chart case through the chart engine in the server's sandbox at 640 × 400 with the server's width table and judges `rendered`, `mark_count`, `no_data` and `text_visible` from that canonical render (record §4.12; `text_visible` is a shown text); a chart case records its render's `state`; on a host without the JavaScript runtime the four are `unjudged` and the state is `not_available`. **§6.1:** the `chart.degraded.<field>` sentence names no save-time library judgement. No route, tool or permission row. |
| 2026-11-12 | v0.73 | #876 shared release dialog, alias flip — renumbered at final sync after #548's v0.71 | **§3.1, §3.2:** a DRAFT transform pin or visualization pin is released with its root when the caller's release plan selects it; a bare `release_pinned_templates` / `release_pinned_visualizations` is refused 428 `<family>.release.plan_required` ([Versioning §5.3](versioning.md#53-release-lock)), and the sentence that the dashboard's consent never reaches a visualization's transform pin leaves (the plan covers the closure). **§7:** the visualization Release dialog's ONE consent checkbox becomes the shared release plan, and a draft changed under an open dialog is refused `visualization.release.plan_conflict`, not `visualization.version.conflict`. |
| 2026-11-12 | v0.72 | #876 the Dependencies tabs — renumbered at final sync after #548's v0.71 | **§7:** the dashboards workspace gains a sixth tab and the visualizations workspace a sixth, **Dependencies** — the viewed version's exact pins, transitively, drawn by the shared Dependencies pane (UI Screens §4.21/§4.24 v1.234); the board itself is unchanged. |
| 2026-11-12 | v0.71 | 548 (#548) | **§6.2:** a table row for the optional `renderActionAvailability(availability)` hook — called right after `renderActionControls` and on every change of the action gate with `{ available, reason }`, the reason the gate's own refusal code; and the action-controls paragraph rewritten: the composite's buttons carry `aria-disabled="true"` and an `aria-describedby` note while the gate is closed ("Applying is paused while the parameters are checked.", "The dashboard is still loading.", "Fix the parameter errors to apply." — only the last shown, the others described), an unavailable press calls nothing and stops its click, the runtime gate stays authoritative for programmatic `refresh`/`reset` and races, and an in-flight refresh does not close the gate. "Tracked in #548" is dropped. |
| 2026-11-12 | v0.70 | 870 (#870) | **§6.3:** the chart bullet states the plot-area rule for a 2-row slot: #386's half floor holds for a chart whose axes carry `title: null`; a default chart with both axis titles keeps at least 40% (measured 79 px of 176, both themes), guarded by a new `DashboardGridRowUnitBrowserTest` case. The "about 45%" observation is replaced by the rule; no runtime, CSS or skill change. |
| 2026-11-12 | v0.69 | 852 (#852) one `renderData` signature | **§6.2:** the `renderData` row reads `renderData(occurrenceRef, rows, bindings)` — the runtime calls the mounted handle with exactly these three (`rows` the data frame's row count, `bindings` the columnar `{path: [values]}`, `{}` when absent), and the adapter-level function has the same three arguments; the composite's forwards them to the handle (it carried a fourth, a `refreshId` no caller passed). |
| 2026-11-12 | v0.68 | 842 (#842) | **§7:** the activity dock's toggle names its action — Expand while the dock is collapsed, Collapse while it is open — with `aria-expanded` matching; the label is set in `setCollapsed`, the one writer of the collapsed state, so the automatic short-window default, a tab click and a board action update it as the button does. Behaviour and the remembered pane height are unchanged. |
| 2026-11-12 | v0.67 | #463 read-only execution at the connection | **§5.1** "Sources are read-only": the declarative disclaimer and the #463 pointer are replaced by what is enforced — a refresh and a draft preview send a read-only request, every DQL node of the source and its children runs in the per-lease read-only mode, the database refuses a write on the `DATABASE` dialects — and where it is not (the `DECLARATIVE_ONLY` dialects keep the rule and a SELECT-only user), pointing at the DAG Executor §8.2 table. |
| 2026-11-08 | v0.66 | 860 (#860) the chart kind | **§2.1:** the example is a `chart` document; `renderer.kind` is `chart`, `table` or `kpi` (the retired `plotly` kind refused `renderer_unsupported`, its message naming `chart`); a chart's `bindings` are derived (`chart.bindings.mismatch` otherwise) and its `presentation` is refused. **§2.1.2:** the `chart` bullet replaces `plotly`'s: the bar family, the served schema at `/schemas/chart/1/`, the three save layers (schema, save rules, the declared library's support table with `warnings` on every write response) and the `details.reason` table. **§2.1.3:** `mark_count` replaces `trace_count`. **§3.4:** the mechanical check re-runs the chart's schema, judges `mark_count`/`no_data` over the chart model, and lists an unproven `text_visible` as `unjudged`. **§5.2/§5.3:** each `chart` occurrence of the runtime configuration carries `columns`, `{field: LogicalType}` of its encoded fields from the contract the save rules read (`{}` when unknowable). **§6.1:** `init`'s `charts = {library, instance}`, a key beside `options` — one of the eight library identities and the library's entry value; a malformed one is `init.invalid`; render warnings `chart.rule.*` / `chart.degraded.<field>`. **§6.2:** the shipped kinds are `chart` 1 (drawing through a registered converter; Plotly's bar family ships), `table` 1, `kpi` 1; the seven mount refusals, tabled. **§6.3:** the chart adapter and the Plotly converter replace the Plotly adapter — escaping in every Plotly text sink, the tokens per render, #473's duplicate-title rule, #386's size frame applied by the converter's `draw` (an axis titled `null` reserves no title line). **§6.4:** Plotly is the library, not a kind; `renderer.bundle` is always `"2d"`. **§6.6:** the colorbar and heatmap patches stay pinned; no v1 family exercises them. **§7:** the board's script order and its `charts` declaration. |
| 2026-11-06 | v0.65 | #800/#801 board dock defaults and shared handle | **§7:** the board starts collapsed below a 320px board-if-open threshold unless a height is remembered, follows resizes until the first gesture, and expands on a tab click. Both dock grips share app.css geometry, states and cursor locks. |
| 2026-11-05 | v0.64 | #771 a never-admissible refusal offers no Retry | **§5.5:** the board publishes the never-admissible saturated refusal with `retryable: false` and `recover: null`, its message the client runtime's own fixed sentence naming the configuration key to raise (never the error body's); a `busy` refusal keeps `retryable: true` with `recover: "retry"`. The server's code, status, `Retry-After` and `details` are unchanged. |
| 2026-11-03 | v0.63 | #783 board dock on the shared splitter | **§7:** a tall board scrolls inside its region and the activity dock stays inside `<main>` (the page grid pins its rows; the board keeps `--dp-board-floor`, 160px); the dock's height moves from the page-local drag (96–480 clamp, stripped at every teardown) to `splitter.js`'s `board-dock` pane — floor 120, ceiling board row + pane − 160, default 200px, remembered under `dp.pane.board-dock` across tab switches, Back and reload; the teardown no longer strips it. |
| 2026-11-01 | v0.62 | #762 never-admissible refresh | **§5.5:** the save-time bound is made true by a boot relation (`max-executions-per-refresh` ≤ the executor's instance ceiling, refused); a refresh over the smaller ceiling answers at once with `details.reason = never_admissible`, a full instance with `busy`; saved dashboards with an all-source upper bound over it are named at boot as possible refusals; the count is distinct executions. |
| 2026-10-24 | v0.61 | #517 release dependencies, core (S1) | **§3.3:** the landing refusal's two codes keep their spelling under the record's §14 switch; their details move to the shared blockers shape with #520 / #521. |
| 2026-10-20 | v0.60 | #550 an older selection's refresh never clears a later stale mark | **§6.6:** the runtime stamps each refresh with the selection generation it was sent under; a commit that marks occurrences stale advances the generation and records it on every affected occurrence, whatever its state. A status rendered for a refresh older than that record keeps the mark (`in-progress`, `success`, `ready`, `no-data`; error and abort keep their issue voice), so a refresh still streaming for the previous selection renders its result marked stale and settles to `ready`, still stale. Ownership (#383) is unchanged; this is a second condition on top of it, checked where every status is rendered. A refresh started after the commit clears the mark as before; occurrences outside the commit's `parameter_scopes` are untouched. |
| 2026-10-18 | v0.59 | #612 the Board tab fills the workspace | **§7:** the Board tab is a full-height column: with the Board pane visible, `.dp-ws-root` flexes (column, `min-height: 0`) and its panes shrink into it, so `<main>` does not scroll and the activity dock stays visible; the other tabs keep their ordinary flow. The Board bullet leads with it; `dashboards.css` carries the `:has()`-scoped flex and `DashboardWorkspaceBrowserTest` pins the fit. |
| 2026-10-18 | v0.58 | #573 the main gutter by band | **§7:** the filters-drawer paragraph says that a 1280 px window with the resource browser shown puts the board region under the 820 px threshold (202 + 300 leave <main> 778 px, less `--app-main-pad` on both sides), and that the browser's resize at a fixed viewport, not the retired rail resize, is what crosses it. The board opts out of the 1500 px content frame (`app-canvas`, ui-screens §3.1), so its region keeps the whole track on a wide window. |
| 2026-10-16 | v0.57 | #536 a drawable minimum for small Plotly cards | **§6.2/§6.6:** a Plotly body keeps `--space-16` (64 px); its card grows inside the scrollable fixed grid slot. A wrapped heading cannot reduce the draw area to 16 px and trigger axis-scaling failure. Tables, KPIs, the border states and the hidden chip are unchanged. The 3D browser case forces the 38 px heading that reproduces CI’s failure while retaining its single canvas verdict. |
| 2026-10-16 | v0.56 | #536 render-failure diagnostics | **§5.3/§6.6:** a rejected renderer logs the occurrence, code and bounded message/stack to the browser console; the card and notification keep their fixed sentence. The 3D failure clue includes card messages, notifications, statuses and console lines. |
| 2026-10-16 | v0.55 | #542 parameter changes leave affected cards stale — re-cut by the lander after #544's v0.54 | **§6.6:** parent commits mark after evaluation applies, including changed dependent scopes; leaves mark immediately. Declared groups resolve through nested membership, unscoped parameters affect all, no-data and ownerless ready cards are included, and the mark survives the success settle. Bound targeted refreshes clear their targets while other affected cards stay stale. |
| 2026-10-16 | v0.54 | #544 the stale border is the warning accent — lane 536b, after #536's v0.53 | **§6.6:** `--stale` paints `--accent-warning` (`#a16207` light, `#eab308` dark), which no other card state uses (owner ruling 2026-10-16). #536 first ruled gray `--text-muted` over `--border-hover` (1.06:1 against the resting border in light, 1.05:1 in dark); on the running board the owner found the gray indistinguishable. A settled issue border still wins over stale (the rule order is unchanged); every other state is #536's. `DashboardCardsBrowserTest` reads the stale border against the warning accent in both themes. |
| 2026-10-16 | v0.53 | #536 the card's border carries every state; the chip is never shown — re-cut by lane 536b after #543's v0.52 | **§6.6:** the runtime's card classes and the sheet's rules were two vocabularies — the runtime wrote `--aborted` and `--empty` where the sheet styled `--abort` and `--no-data`, and nothing styled `--success` or `--stale` (a successful load, a stale card and a cancelled refresh painted no border; the `--issue` literal was never applied). The runtime now writes the wire's words (`--abort`, `--no-data`; the dead literal is gone) and `DashboardCardStateVocabularyTest` holds the two files to one set. The border speaks every state: an animated `--accent-info` pulse while `in-progress` (none under reduced motion), green `--accent-success` for `SUCCESS_SETTLE_MS`, raised 1.2 s → 3 s and exposed on `_internal`, red `--accent-danger` loud and `--border-danger` settled for `error`/`abort` (the settled phase was amber), gray `--text-muted` for `stale` (owner ruling 2026-10-16 over `--border-hover`, measured 1.06:1 against the resting border in light and 1.05:1 in dark), the dashed `no-data` frame kept. The chip is visually hidden in every state (the clip recipe, never `display:none`), so `role=status`, its text and `data-dp-state` remain; `DashboardCardsBrowserTest` measures each phase's computed border against its token in both themes. **§6.2:** the mountVisualization row's chip clause follows. |
| 2026-10-16 | v0.52 | #543 explicit action controls render | **§6.2/§7:** an optional bootstrap hook hands resolved explicit controls to the adapter; the composite renders labelled design-system buttons last in the parameters pane, retained across parameter renders and mounted without a parameter set. A press emits the existing action callback through the refresh gate. Buttons count as filters-panel presence. Disabled-state presentation is tracked in #548. The MCP dashboards manual names both control kinds and `parameter_scopes`. |
| 2026-10-16 | v0.51 | #537 draft-only workspace opens its draft directly | **§7:** default resolution selects the current release, else the draft re-read through the caller’s lens, labelled, else #409’s choose-a-version state. The default draft’s number rides the board version attribute so its runtime boots the same version. Explicit versions, release precedence, session-only named runtime reads and narrowing-lens refusals keep their existing rules. |
| 2026-10-15 | v0.50 | #531 default heatmaps render with crisp cells under the CSP | **§6.6:** the second vendored Plotly patch writes the heatmap image’s `image-rendering` fallbacks through the CSSOM, ending in `pixelated`; the workspace and preview browser fixtures use the default `zsmooth: false` and assert the computed hint in both themes. No policy or schema change. Merge follow-up (#539): §6.4's provenance sentence names the patch series (0001 colorbar reset, 0002 heatmap hint) and links the recipe's own section, Deployment §6.2A. |
| 2026-10-14 | v0.49 | #525 the colorbar's fill reset removes the style attribute — renumbered at merge after #526's v0.48 | **§6.4/§6.6:** the vendored Plotly bundles are rebuilt with one source patch — the colorbar resets its fill rects with `.attr('style', null)` (the attribute is removed) instead of `.attr('style', '')` (an inline-style write the enforced policy refuses, the empty-text hash) — so a colorbar draws under `style-src 'self'` with no `unsafe-inline`, `unsafe-hashes`, nonce or hash. The collector's one named exception for `plotly-3d.min.js` (the #456 follow-up) is deleted; the 3D surface preview and a 2D heatmap with a colorbar are measured CSP-clean in both themes, with the colorbar's fills present and painted (not transparent) and a re-render clean. The heatmap fixtures pin `zsmooth: "fast"`: Plotly's default (`false`) writes a separate `image-rendering` style attribute on the heatmap image, which this patch does not touch (#531). The rebuild is the recipe's first since 2026-09-30 and is not byte-identical to that build beyond the patch (#530: the output depends on the clone's absolute path; the recipe now fixes it). `VendoredPlotlyAuditTest` pins the new hashes. #525 merge follow-up (2026-10-15): §6.6 itself names the default heatmap's refusal (#531), which only this row did. |
| 2026-10-14 | v0.48 | #526 the missing-marker fallback creates a compliant marker | **§6.6:** a host that pre-places no marker gets the opt-out from the runtime's `_ensureStyleElement` as the hosts' own template shape — measured, Chromium refuses EVERY script-created `<style>` element at insertion as an inline style (with a text child, an empty comment or childless alike, each with the empty-text hash), while a template is never processed as a stylesheet and Plotly's check reads the id and the class alone. Idempotence and the add-the-class path are unchanged; the policy is unchanged and the collector stays strict; the pinned runtime hash moves with the bytes. |
| 2026-10-13 | v0.47 | #456 Plotly's marker precedes bundle load | **§6.6:** the host places an empty `template#plotly.js-style-global.no-inline-styles` marker in its head before scripts (Chromium refuses a parser-written empty style element); the runtime's later configuration bootstrap cannot prevent bundle-load injection. Shared-layout boards/workspaces and the session-less visualization preview retain the external `plotly.css` and the existing policy. The browser collector distinguishes harness-only empty-style refusals by source location, records exemptions, and fails application-origin emissions. The preview guard pins first-lookup ordering, zero sheet rules and applied external rules in both themes. #456 merge follow-ups (2026-10-14, owner ruling): the synthetic dashboard hosts carry the marker, and the collector names one temporary exception, `plotly-3d.min.js` colorbar style attributes (#525). |
| 2026-10-13 | v0.46 | #507 the error row wraps its sentence as prose and its code chip stays inside the panel | **§6.2:** the error row flows inline instead of a non-wrapping flex row — the anonymous sentence text wraps as prose at the row's width (a flex item cannot shrink below its longest word), and the code chip is an inline-block baseline-aligned after it: it follows the sentence when it fits and drops to its own line when it does not, `max-width: 100%` with `overflow-wrap: anywhere` so a code longer than the panel breaks inside the chip rather than overflowing it. Measured by `DashboardParametersPaneBrowserTest` at both board widths and in the 390 px drawer, light and dark; the parameter-set page's wider row carries the same chip-inside bound. |
| 2026-10-10 | v0.45 | #496/#497 the drawer's Close heads the form and a rejected typed value stays in its field | **§6.2:** with `parametersContainer` the pane APPENDS after the host's own head controls (the layout container still takes it as its first child, before the grid), so the board drawer's Close heads the form (#496). An `INPUT` whose committed text the server rejected keeps that text beside the server's error for it while the reads carry the last valid value, until the field changes, the resolved value moves or `reset()` restores (`renderParameters(state, { restore: true })`); a commit made on an invalid state fires its bound action once its retry comes back valid (#497 option (a), owner ruling 2026-10-09, refined 2026-10-10; amends parameter-engine P27 for this case). **§7:** the drawer opens at the top of the form, focus on Close, the next Tab on the first field. `DashboardFiltersBrowserTest` case 3 re-enabled; its new #497 case reads the refresh POSTs. |
| 2026-10-10 | v0.44 | #498/#499 the parameters pane's error voice and option rows — renumbered at merge after #475's v0.43 | **§6.2/§7:** a failing parameter's row renders the design system's field-error voice — the sentence first, the catalogued code after it as a muted mono chip (`data-dp-code` carries the codes; composed with createElement/textNode, never a server string as markup) and the row's design-system control wearing the vendored error border while in error, in both themes on the board's panel and on the parameter-set page's live form (#498). A checkbox or radio group is a two-column grid: every option's box and its label share one centred row, the boxes on one left edge, the caption and the note/error rows full-width (#499). `DashboardParametersPaneBrowserTest` measures the tokens resolved in page and the rows' geometry. |
| 2026-10-10 | v0.43 | #475 the KPI label is removed — owner ruling; renumbered at merge after #501's v0.41 and #492's v0.42 | **§2.1.2/§6.3:** no top-level KPI `label` key and no renderer label row; the card heading alone titles it (`presentation.title`, else the pinned `display_name`). `comparison.label` stays. Immutable stored versions render with legacy `label` ignored; a next write or release refuses it at path `label`. This ruling supersedes the former required-label schema. |
| 2026-10-09 | v0.42 | #492 filters drawer by board-region width — renumbered at merge after #501's v0.41 | **§7:** a named CSS container on the board page switches the filters to a drawer at 820 px or narrower (1100 viewport px minus the default 232 px rail and two 24 px gutters). Rail resizing crosses the same boundary without a viewport resize; returning to a column clears open drawer state. `DashboardFiltersBreakpointBrowserTest` pins both directions, Escape/focus return and drawer presentation at the maximum rail width; the column/drawer crossings have no horizontal overflow. |
| 2026-10-09 | v0.41 | #501 the compact chart card (a #473 merge follow-up) | **§6.2:** the card puts the status chip on the heading line (a row held at `--space-6` whether or not the chip shows), takes a description line only when there is text, overlays the message on the body's lower edge, and pads by `--gap-sm`. The chrome around a chart with no description is 50 px (it was 102: `--gap-md` padding and a reserved status row), so a 2-row slot's figure is 126 px with a 92 px plot area, above #386's half-slot floor (it was 74 and 58). **§6.6:** a state change never resizes the chart. |
| 2026-10-09 | v0.40 | #473 the board's filters panel, chart cards and activity dock — rebased in recovery onto #460's v0.36 and #412's v0.38, renumbered after #458's v0.39 | **§6.1/§6.2:** `adapters(container, { parametersContainer })` mounts the parameters pane in a host-supplied element; every occurrence renders in a card (heading from the pinned `display_name`, optional description, renderer body, status foot). **§6.6:** the border carries the state, a failure's loud accent settles after 3 s while its in-card message stays, ready shows no badge. **§7:** the Board tab's filters panel/drawer (absent with no visible parameter; a widening back past the breakpoint ends an open drawer), the bottom dock, and the mount's teardown under prepared navigation; the stale "never boosted" sentence corrected. |
| 2026-10-09 | v0.39 | #458/#457 binding contracts — v0.37 in recovery after #460's v0.36, renumbered at merge after #435's v0.37 and #412's v0.38 | **§3.4:** renderer-specific scalar acceptance, Plotly numeric wire restrictions and unchanged KPI compatibility; transform output nullability distinguishes present null from missing keys. Null stays a gap and supplies no assertion text; visual evidence and release revalidation remain required. |
| 2026-10-09 | v0.38 | #412 the layout breakpoint measures the composite host, default 640 — renumbered in recovery after #460's v0.36, then at merge after #435's v0.37 | **§2.2 and §6.2:** `breakpoint_px` is judged against the composite host's width; a zero-width host holds its stored grid until layout, and the `ResizeObserver` re-places on reveal or a crossing. The default is 640 so a 694 px board at a 1280 px viewport keeps its grid; the reader narrows the board by widening the user-resizable navigation rail (#460's separator, keyboard included), and the crossing stacks it. The client, KDoc and implementation spec use the same rule. |
| 2026-10-08 | v0.37 | #435 a target the refresh's own abort cancelled reports `abort`, whichever side of the race wins — renumbered at merge after #460's v0.36 | **§6.6:** one paragraph — the target an abort's execution cancel ended reports `abort` in its status frame (the flag is raised before the cancel, so it is readable at record time) and, when the flag became readable only after (another instance), in the terminal frame's `targets`; an execution aborted with no request on the refresh stays an `error` at the `abort` stage (refresh `FAILED`); a delivered `ok` is never rewritten. The rule lives in the engine's two layers (`record`, `finish`); the client is unchanged. |
| 2026-10-06 | v0.36 | #460 reusable REST navigation | §6.4/§7: one lazy compatible bundle in the signed-in shell, explicit per-container mounts and prepared navigation; standalone bundle choice and refresh cancellation preserved. |
| 2026-10-06 | v0.35 | 459 merge follow-up | "Sources are read-only" now says what the rule checks: declared node types, output targets and sources, enforced at the listed points. It is not a read-only database connection, and with draft previews running unreviewed source bodies that difference matters. Database-enforced read-only is #463. "Last updated" brought current (the lane's v0.34 row left it at 2026-10-04). |
| 2026-10-05 | v0.34 | #459 draft dashboard dependencies | Draft save and explicitly selected draft runtime admit live draft dependencies transitively. Released runtime, release and import remain strict. Configuration identity includes mutable nested pipeline and template/import content; each loaded source/child is admitted for lifecycle and read-only execution. Overview explains draft availability and release requirements. Supersedes #369 R1 for draft development. |
| 2026-10-04 | v0.33 | #416 the Release dialogs post the hash they read | **§7:** the dashboards and visualizations workspaces' Release dialog forms carry a hidden hash of the draft the dialog read (`bodyHash`; `body_hash` for visualizations), the POST requires it (a missing one is a 400 at binding) and releases AT it. Before, the POST re-read the draft and released whatever hash it found, so a draft changed after the dialog opened went live unseen. A stale hash is `*.version.conflict` (409) and, for a cascading release, rolls the cascade back (§3.2). The same change covers the pipelines and templates dialogs ([UI Screens §4.3d](ui-screens.md)). No service, REST or matrix change. |
| 2026-10-03 | v0.32 | #377 numeric bound-value assertion feasibility | **§3.4:** bound INTEGER/DECIMAL scalar text joins strings in the static substring scan; `42` and `10.5` can satisfy `text_visible`/`value_visible`. Browser formatting remains the agent's preview check; rendered state remains `not_available`. |
| 2026-10-03 | v0.31 | #426 the visualizations workspace on the shared history helper — renumbered at merge after 420's v0.30 | **§7:** the visualizations workspace's tab switches push tab-only `visualizations` entries through `workspace/history.js` (via `workspace/panes.js`), Back/Forward re-select in page, a restored root re-wires once; the parameter-set workspace stays on full-document section links — the helper is not adopted there (decision recorded); the templates workspace follows after #398's rework. |
| 2026-10-03 | v0.30 | #420 the pipeline editor re-adopts the shared tab core | **§7:** the tab-core sentence no longer says the editor keeps its own copy — `pipeline-editor/tabs.js` delegates admission and transition to `workspace/tabs.js` (its 18 getters keep reading `this`, so Alpine's proxy tracks them), so the dashboards, visualizations and pipeline workspaces run one machine. No dashboards behaviour changes. |
| 2026-10-03 | v0.29 | #422 the Versions tables' time shape | **§7:** the dashboards and visualizations Versions tabs render created/released relative in the cell with the absolute UTC stamp on `title` (the keys page's shape, computed in the model's fill); the dashboards partial gains its own `dp-versions-pane` class so the framed table scrolls inside its viewport at 390 px. |
| 2026-10-03 | v0.28 | #402 Back/Forward across the dashboards workspace's tab switches | **§7:** a tab switch PUSHES a tab-only entry through `workspace/history.js` (it was `replaceState`, so Back left the page); Back/Forward re-select in page through the helper's one window listener; a cached restore re-wires the strip once and re-paints the tab it left. |
| 2026-10-02 | v0.27 | #399 the visualizations workspace (#396) | **§4:** "There is no UI page yet (L3)" leaves — a person reads both families and drives their lifecycle verbs from §7's pages. **§7:** the visualizations workspace subsection — the catalog and the searchable sidebar branch, and the version-explicit workspace's five tabs: Preview (test FIXTURES only, §3.4.1's builder keyed by the version), Overview, Evidence (the 100-run cap; the screenshot or "no screenshot"), Used by (through the dashboard lens) and Versions (the seven dialogs, the one `release_pinned_templates` consent, the Export link). No route, permission, code or lifecycle rule changed. |
| 2026-10-02 | v0.26 | #400 the dashboards workspace (#409 closes with it) | **§5.2:** the version routes' page is the session workspace (the preview route a 303 redirect onto it). **§5.8:** the draft preview named where it lives now. **§6.1:** `init`'s `"released"` is the workspace's DEFAULT (no version attribute unless the URL named one). **§7 rewritten:** the flat catalog (`GET /dashboards`, the tree retired to the sidebar, the branch gaining the Pipelines branch's search), the tabbed version-explicit workspace (`?version=&tab=`; Board = the L3b page exactly with the glue unchanged; Overview read-only with the pins' statuses and the R1 hint; Refreshes; Versions with the seven lifecycle dialogs — the ONE D61 consent, no #397; Keys on `dashboard.key.bind`), #409's choose-a-version state (the name, the draft, "no release yet" — never the empty `h1` and the "not found"), the 303 preview redirect, in-page tab state over the shared `workspace/tabs.js` core, full-navigation version switches (the one-bundle rule). No MCP tool, no migration, no new permission row. |
| 2026-10-02 | v0.25 | 386 (#386, #387) the small-slot margins and the breakpoint collapse | **§6.3:** the Plotly adapter's size defaults — a compact margin (`t` opens for a title only) and `automargin` on the axes, UNDER the author's stored `margin`/`automargin` key by key, beside the theme's colours OVER the author (both precedences side by side); a 2-row slot keeps a plot area of at least half its height (measured by `DashboardGridRowUnitBrowserTest`). **§6.2:** the first-party adapter implements §2.2's promise — below `breakpoint_px` (768 when absent) every item spans the 12 columns in grid order with its own row span, the row unit kept; a viewport crossing re-places and resizes; the grid gap is the `--space-4` token. §2.2 is unchanged: its sentence is now true. |
| 2026-10-02 | v0.24 | #369 the dashboard draft preview — renumbered at merge (main sat at v0.23) | **§5.2:** the four runtime routes take an optional `version` query parameter naming a DRAFT or RELEASED version (R2, owner-confirmed): absent = the current RELEASED version unchanged; a value is a bounded positive integer, must resolve for the caller (the family 404 naming it), and is refused to a `dashboard` key (`dashboard.key.kind_refused` — the version routes are the session page's). R1 (owner-confirmed): the pin rule is RELEASED-only on a draft exactly as on a release — a draft pinning a DRAFT pin is `dashboard.runtime.dependency_missing`/`not_released` naming the pin, the message carrying the release hint. **§6.1:** `init` admits `"released"` or a positive integer; the integer rides `?version=N` on every runtime path the instance builds. **§7:** the draft preview page (`GET /dashboards/{id}/preview?version=N`) — the board template for a named version, the banner with the way back to the released view, the version on the `data-dp-dashboard-version` attribute channel, refusals in place, the promoter's 404, session-only. No MCP tool, no migration, no new permission row. |
| 2026-10-02 | v0.23 | 328 (#328) a SQL source is judged against the release's record | **§4.3 rewritten:** a SQL caller node's columns are the release's RECORD (`caller_output_json`, pipeline-contract §3.3.1) — judged at save like a declared contract; `not_observed` (no qualifying run at release) is the one remaining skip, left to the runtime (L2). The record outlives the datasource: read from the release, never from the live schema. No tool, route, permission or error-shape change (`dashboards_validate`'s input is unchanged). |
| 2026-10-02 | v0.22 | 371 (#371) the board grid has a row unit | **§6.2:** the first-party adapter's grid rows are each `--dashboard-row-unit` (app.css, `var(--space-20)`, 5rem) — a FIXED `grid-auto-rows` track, so a slot of `h` rows is `h` units plus its gaps tall and a Plotly figure fills its slot instead of collapsing (measured on the base: 34 px for a 4-row slot). The adapter's empty default slot is hidden, so the board is exactly its grid's rows tall. One unscoped rule serves the board page and the visualization preview; #353's preview-scoped copy is retired. Routes, permissions, roles: none changed. |
| 2026-10-02 | v0.21 | 370 (#370) the late-abort ending | **§5.6:** a late abort changes nothing on a refresh that delivered — the ending consults the work's outcome, not the flag's timing: every target delivered `ok`/no-data ends the refresh DONE with its frames standing, an abort that actually interrupted the work still ends ABORTED. |
| 2026-10-02 | v0.20 | 373 (#373) the upload gate judges expiry before the body | §3.4.1's confinement sentence names the one exception to the one-answer rule: a presented token matching an UNCONSUMED upload capability past its deadline is 410 `capability_expired`, judged before any byte of the body; a wrong or consumed token keeps the one 404 `session_not_found`. Authority: rest-api §22.2's error ladder. |
| 2026-10-02 | v0.19 | 344 (#344) the envelope is the artifact's pins | **§3.3:** what the artifact pins travels unlensed — a dashboard's pinned visualizations and each one's templates ride whatever the visualization and template lenses say; only the root is lensed (the owner's ruling of 2026-10-02, auth §11A.1's lens clause). No behaviour changed. |
| 2026-10-01 | v0.18 | L5 (#367, #10) the `dashboard` key kind | **§4.1: the `dashboard_viewer` column and the binding row are HERE** — the key's one role holds `dashboard.read` + `dashboard.execute`, `bound` in both cells, the bindings ARE the lens (`dashboard_key_bindings`, R-EP2 verbatim: deeper replaces, unbound = the family 404). **§5.8:** the key kind is no longer "not here" — the runtime routes have a non-session caller. **§6.5:** the wire contract gained its implementation — the reference proxy is `examples/dashboard-proxy/proxy.mjs`, its conformance test `dashboard-proxy.test.mjs` (the streaming timing is the buffering detector) and the real-stack E2E; `/refreshes` is deliberately not relayed (owner-scoped by the key; one key = one budget, sized by `max-streams-per-user`); refresh rows carry `principal_key_id`, executions `executed_by_key_kind = 'dashboard'`. |
| 2026-10-01 | v0.17 | L4b (#353) the test workflow on the wire | **New §3.4.1** — the five-step workflow over REST and MCP (start, the session-less preview page, submit, the single-use screenshot upload, the human release), the confinement (each capability opens one route for one run; the starter re-judged at the moment of use; one indistinguishable answer for every capability failure) and the lensed evidence reads; §3.4's retention bullet gains the UI sentence (an author who re-tests keeps only the last screenshot). **§6.5:** the runtime's fixture mode (the transport swapped, nothing else; no `fetch`). §4.4 names the two test tools; §5.8 no longer lists the test surfaces. |
| 2026-10-01 | v0.16 | 332 (#332, #330, #331) the lifecycle audit + the pins projection | **§3:** the five human verbs and the release audit (the `dashboard.*` events, the cascaded visualization releases named with `cascade_from_dashboard_id`) — the pipelines mould, ids/names/versions/counts only. |
| 2026-10-01 | v0.15 | L4a (#352) the test sessions and the release gate — renumbered at merge after #356's v0.14 | **New §3.4 The test sessions and the evidence** — the durable run per session over the exact draft hash, the two hash-only capabilities (preview; the single-use screenshot upload minted at submit), the mechanical check (the reduced vendored 4.1.1 plot-schema at save AND release, binding type rules, the real fixture evaluation, static assertion feasibility, `not_available` rendered state), the screenshot's detected-type validation and retention (D35), and the release gate's installed verdicts (§3.1). §2.1.2's Plotly schema is the deep one now; §4.4's test tools and §5.8's test surfaces are explicitly L4b's (#353), the dashboard draft preview is #369's and marked unavailable until then. No new route, tool or permission row. **At merge (the orchestrator's follow-up):** an OPEN latest session refuses `tests_missing`/`run_open` and a RUNNING row past its deadline is `run_expired` without a sweep (F1/F6); the mechanical report keeps its first 100 failures and COUNTS the rest (`failures_dropped`, F2); the upload consume stamps the app clock (F3); a 12-byte or top-bit RIFF WebP is `truncated`, not a 500 (F4); the gate's draft lock is `FOR NO KEY UPDATE` so two releases serialize (F5). |
| 2026-10-01 | v0.14 | #356 the abort before the row — renumbered at merge after L3b's v0.13 | **§5.6:** an abort arriving before `insertRunning` writes its row is honoured — the start registers a transient, per-principal-bounded marker, a matching caller is answered the same 202 and the refresh ends `ABORTED` before any source runs; the four no-cases (unknown, another person's, another instance's, finished) answer the identical `dashboard.refresh.not_found`. **§6.6:** the abort chip renders `abort.requested` until the server answers; a 202 sets `abortAcked`, a 404 re-renders `abort not confirmed` and the terminal frame decides — a delivered `ok` restores its state, and the stream stays open through the abort. Merge follow-up: the marker is written once (SET NX, before the bound set) — a replayed start of an id already in flight is the reused-id 400 and cannot delete the first start's marker or slot. |
| 2026-10-01 | v0.13 | L3b (#10) the first-party pages — renumbered at merge after #343's v0.12 | **New §7 The first-party pages** — the tree page and the sidebar's Dashboards branch (D58; the landing item renamed Home, the route unchanged), the board page (the server-declared ONE bundle, the glue as a file, the refusal state for a board that cannot run, never a blank pane) and the events pane (the caller's refreshes, execution links by the reader's visibility, a bounded poll chosen over the runtime's notification hooks, with the why stated). The one-bundle rule's navigation half is stated as the brief's rule it is: every link to a board carries `hx-boost="false"`, which is also the §10.5 disposal answer — full navigation, no htmx history, no second instance. Permissions: the pages on `dashboard.read`, the pane fragment on `dashboard.execute` beside the refreshes route it mirrors (auth §7.6's Surfaces cells). `dashboards.css` and `plotly.css` load from the layout head (ui-screens §3.0 is normative). |
| 2026-09-30 | v0.12 | #343 stream workspace authority | Recheck the opening workspace by immutable id for every event and heartbeat; a different membership cannot keep the stream alive, while the refresh continues. |
| 2026-09-30 | v0.11 | #343 dashboard runtime residue — renumbered at merge after L1c-c's v0.10 | Require RELEASED visualization, set and transform pins at runtime; clarify the unchanged bounded parameter response and current-authority execution-id projection on source frames. |
| 2026-09-30 | v0.10 | L1c-c (#10) transfer limits and evidence | **§3.3:** the count ceiling is stated as AGGREGATE — `max-visualizations-per-dashboard` also caps each whole envelope array and each whole promotion batch arm, an additional ceiling on top of the per-document bound (two individually valid dashboards can together exceed it; the batch refuses whole, no partial writes, no split; a batch at exactly the ceiling lands whole — E2E-proven both ways). The promotion page's `body_invalid` flash renders its toast (it was unmapped, hence silent; the `missing_datasources` and `key_invalid` branches' `&#39;` entities inside fragment-expression literals were a latent render-500, fixed with typographic apostrophes). The transfer service now receives the operator's configured value (the bean factory passed nothing; the constructor default stood in silently). |
| 2026-09-30 | v0.9 | L1c-b (#10) the transfer round's corrections | **§3.3:** the dashboard import is ONE transaction (a refused dashboard leaves nothing landed) and its audit carries one `visualization.imported` row per landed bundled visualization (F1); a landing's pins are judged by the RELEASE rules — a present-but-not-RELEASED pin refuses the family's `release.dependency_not_released` (O2); the envelope's bundle and the batch's family arms are count-bounded by `max-visualizations-per-dashboard` before any member binds (O7); a dashboard root's pins travel as entries of the batch's `visualizations` arm, the dashboard arm carrying dashboards alone (O1). |
| 2026-09-29 | v0.8 | L1c (#10) the transfer — renumbered at merge after L3a-c's v0.7 | **§3.3** names the manifest's `evidence: null` (L4 fills it) and the import audit's `imported_with_evidence`; the import verb is the workspace-admin verb by the owner's ruling (the `api_key.bind` cells — the envelope lands RELEASED with no evidence re-run), and the promotion wire's receive order and reader binding are stated (the bounds hold on receive as on save; the import lens resolves inside the receive's transaction). §4.1's "the import rows land with the transfer routes" is past tense. |
| 2026-09-30 | v0.7 | L3a-c (#10) typed controls and the absolute deadline | The composite's BOOLEAN `INPUT` renders the house tri-state select (`— not given —` / `true` / `false`) so an unresolved null is read as null and a visible edit travels as a wire boolean (§6.2); radio groups are named per adapter instance, so two boards in one document never share a native group (§6.2). The lock's absolute deadline is enforced by the clock at both admission points — before the adapter is invoked with a response and again before a resolved render commits — with the inclusive boundary stated (§6.6). The completed target's REAL wire outcome (`ok`, rest-api §23.3) no longer errors a delivered target: completion never clobbers the state the data frame set. |
| 2026-09-30 | v0.6 | L3a-b (#10) the client runtime corrections | The client consumed the WIRE now (corrections on the delivered tip, the server wire authoritative): §6.2 states the parameter state's real writer shape (flat definition + `state`, typed values, `overrides_applied`, `valid`), the composite's per-definition controls and typed selections, the row-replacing renders and dispose's DOM removal; §6.6 states the lock's corrected coverage — held through the host's asynchronous render, deadline live through it, late renders and reset installs yield to a newer attempt. The abort route is the controller's one-`runtime`-segment path (§5's route table unchanged). |
| 2026-09-30 | v0.5 | L3a (#10) the client runtime | **New §6 The client runtime** — the vendored artifact and what it owns (§6.1's API), the twelve-function adapter contract (§6.2), the three renderers and the data-is-text rule (§6.3), the two Plotly bundles and the one-bundle rule (§6.4), both credential modes' wire contract including the proxy contract L5's reference proxy implements (§6.5), and the states, notifications and the CSP design-around (§6.6). §5.8's "not here" loses the client runtime; the pages remain L3b's. |
| 2026-09-29 | v0.4 | L2 (#10) the runtime — renumbered at merge after 320's v0.3 | **New §5 The runtime** — the delegated act (D50) and what keeps it safe, the six routes, `configuration_id`, the parameter evaluation, a refresh (order, sharing, admission, caps, dependencies, deadlines, the stream), abort, the record. §4.4's `last_refresh` is live (the caller's own). |
| 2026-09-30 | v0.3 | 320 (#320) dependency guards | §3.1: the guard's other direction — a pipeline release, parameter set or transform template a dashboard or visualization pins can no longer be discarded or purged from under it (`pipeline.version.pinned`, `parameter.in_use`, `template.in_use`; [Versioning §3.5.3](versioning.md#353-the-reverse-arrows-into-other-families-320)); why the visualization's own LIVE-only guard is complete; restoring a DISCARDED dashboard version re-judges its dependencies. |
| 2026-09-29 | v0.2 | L1b (#10) the surfaces | **New §4 The surfaces** — the fourteen permission rows and the promoter's lens (§4.1), validate as an author verb (§4.2, owner ruling), what a source must declare for the save-time input check (§4.3), and the eleven MCP tools (§4.4); the REST routes are rest-api §22/§23. The status line names what L1b added. |
| 2026-09-29 | v0.1 | L1a (#10) the module | The two documents, their bounds and their lifecycle (§1–§3). |
