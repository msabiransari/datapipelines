---
area: dashboards
layer: guide
purpose: Visualizations and dashboards — author a chart bound to named inputs, pin it on a dashboard over exact pipeline versions, validate, and hand release to a person.
---

# Dashboards — visualizations, dashboards and the authoring loop

A **visualization** is a versioned chart, table or KPI bound to named inputs: its renderer (`chart`,
`table` or `kpi`, each at version `"1"`), the renderer's `config`, the input contracts (named column lists), an optional
pinned script template that reshapes the inputs, the `bindings` that connect columns to `config`, and
saved test cases. It has no pipeline of its own — it is input-bound and reusable. A **dashboard** pins
exact pipeline versions as `sources`, places occurrences of pinned visualizations, maps each visualization
input to a source, and arranges them with groups, actions and controls on a 12-column grid. Both are
versioned exactly like parameter sets: draft → release → (discard / restore / purge / switch), the same
hash precondition (`body_hash` → `expected_hash`) and the same promoter lens. Every tool after a list
takes the **id** the list returns, never the name.

In `action_controls`, a control with `parameter` runs its action on that parameter's commit; without
`parameter` it is an explicit button (for example, labelled "Apply") in the filters pane, while
`parameter_scopes` maps parameter changes to the groups they invalidate.
Put each action control in the grid or in one group. Set `initial: true` on an action to run it at
startup. To also run it when a leaf picker commits, bind that picker's name to a control for the action.
The grid has a zero-based origin, positive widths and heights, and `x + w` must fit `layout.columns`
(default 12). The layout can put the parameter set at `top`, `left`, `right` or `bottom`, for example
`{"parameter_set":{"position":"top"},"grid":[{"name":"scores","x":0,"y":0,"w":6,"h":4}]}`.
`breakpoint_px`, `parameter_placements` and an occurrence's `timeout_seconds` can be omitted.

## The authoring loop

When a source or picker reads the end user, set `end_user_lookup` to
`{"template":{"id":"sales/people/search.sql","version":2},"datasource":"accounts"}`.
The pinned read-only SQL binds `:search` and returns ordered text columns `value` and
`display_value`. See the View as section of `dashboards-end-user` for the complete query.

Build in this order — each step's refusal names the path to fix.

1. **List the roots.** `visualizations_list` and `dashboards_list` with `prefix: ""`. Reuse a root; a name
   under a root nobody has used is refused `*.validation.new_root_requires_confirmation` until you ask the
   person and pass `confirm_new_root: true`. `test/` never needs it.
2. **Read the sources' schemas.** A draft dashboard source pins a live DRAFT or RELEASED read-only pipeline version; its
   parameters must all be bound (to a set parameter, or to a literal). Read the pipeline before you pin it.
   Published boards and release/import still require released dependencies throughout the graph.
   Preview an explicitly selected draft version in the dashboard workspace; no dependency release is needed.
   Draft edits, including nested pipelines and template imports, invalidate the mounted configuration.
   A SQL source's columns are what its pinned version RECORDED from its last run — `dashboards_validate` judges
   your visualization inputs against that record at save, so run the draft before handing back for release.
3. **Create the visualization** with `visualizations_create`: `renderer`, `inputs` (the columns you will
   feed it), `config`, and at least one test case. A chart's `config` and rules are "Charts" below; its
   `bindings` are derived from its encoding — omit them. A table or KPI binds a path that `config` already holds (`"values": []`) to a
   column of the single input (or of the transform's output). A KPI's `format` is `number`, `integer`,
   `percent` or `currency(XXX)` (three capital letters, an ISO 4217 code — e.g. `currency(EUR)`); the bare
   `currency` is kept for older documents and means `currency(USD)`. It lands as a
   DRAFT.

   For a v1 table, `config` takes 1–64 `columns` and optional `page_size` (1–1,000). Each column needs
   a `label` (up to 120 characters) and `values` to bind. Optional `format` is `text`, `number`, `integer`,
   `percent`, `date` or `datetime`. Optional `align` is `left`, `center` or `right`.
   For a two-column table, use `"config":{"columns":[{"label":"Lesson","values":[]},{"label":"Score","values":[]}]}`
   and `"bindings":{"columns[0].values":"lesson","columns[1].values":"score"}`. A test's `fixtures` maps each
   input to an array of row objects keyed by the input's column names, for example
   `{"rows":[{"lesson":"Fractions","score":91}]}` for the input named `rows`.
4. **Create the dashboard** with `dashboards_create`: `sources`, one `visualizations` occurrence per chart
   with every input mapped to a source, and a `layout.grid` that places each occurrence exactly once. A
   DRAFT visualization may be pinned at save.
5. **Edit** with `visualizations_update` / `dashboards_update`: send the WHOLE document and the
   `expected_hash` you read from the matching `_get` (or the previous write). A mismatch is
   `*.version.conflict` — re-read and rebase; never retry blindly.
6. **Validate** with `dashboards_validate` whenever a pinned pipeline, set or visualization may have
   changed: it judges the working version against the dependencies as they are now and answers `valid`
   with every failure. A SQL source is judged against the columns its release recorded from its last
   run; a release whose pipeline never ran records nothing (`not_observed`) and the input check is
   left to the runtime — execute the draft before relying on the verdict. `dashboards_get` shows each
   pin's status and each source's read-only verdict. `last_refresh` reads member-owned history.
   `dashboards_test_run` runs the working version and answers what happened, without data. Check each picker and card
   and keep the `refresh_id` the test answers. For boards that read the end user, follow “A dashboard per person”
   in `dashboards-end-user`.
7. **Test every visualization you wrote** — the loop in "Proving a visualization" below. A
   visualization is released only on a GREEN test run of its exact current content: the release
   refuses `visualization.release.tests_missing` with no run (or an open one, `run_open`),
   `tests_stale` after any edit, `tests_red` on a red or incomplete run.
8. **Release and import are human verbs.** No tool releases anything, and no tool imports an exported
   envelope — `POST /api/v1/visualizations|dashboards/import` is a workspace-admin verb, and a
   promotion lands artifacts through the promotion wire, never through the import route. Either brings
   a lookup's templates along; the datasource it names must already be there (`dashboards-end-user`
   §9). When the
   tests are GREEN, tell the person the visualization and the dashboard are ready for review. If the
   dashboard is headed for a page outside this app, the `dashboards-embedding` reference is the step
   after that release (the host page and the key), and the `dashboards-relay` reference is the relay
   you build in the host's backend.
9. **Clean up** a draft you abandoned with `visualizations_purge_draft` / `dashboards_purge_draft`
   (`expected_hash` required). A visualization draft a live dashboard pins is refused
   `visualization.version.pinned` — the refusal names the dashboards.

## Charts — one document for every host

A chart is ONE document. The product's own chart engine draws it — on the page and in the server's check, from the
same files — so you never write a charting library's configuration, and one document serves every host. Its contract is the JSON Schema served without a key at
`/schemas/chart/1/<type>.schema.json` for the type in `config.mark.type` — `bar`, `line`, `area`, `scatter`, `pie`, `combo`, `heatmap`, `histogram`, `box`, `waterfall`, `funnel`, `gauge`, `sparkline`, `radar` or `treemap` (each includes
`/schemas/chart/1/skeleton.schema.json`): check your document against it before you write. Where this page and the schema disagree, the schema wins.

```json
{
  "renderer": { "kind": "chart", "version": "1" },
  "inputs": { "sales": { "columns": [ { "name": "region", "type": "STRING", "nullable": false },
                                      { "name": "product", "type": "STRING", "nullable": false },
                                      { "name": "amount", "type": "DECIMAL", "nullable": false } ] } },
  "config": {
    "title": { "text": "Sales by region" },
    "mark": { "type": "bar" },
    "encoding": {
      "x": { "field": "region", "type": "nominal", "sort": "-y" },
      "y": { "field": "amount", "type": "quantitative", "aggregate": "sum", "stack": "zero", "format": "currency(EUR)" },
      "color": { "field": "product", "type": "nominal", "sort": "ascending" }
    }
  }
}
```

(Plus `name`, `display_name` and `tests`, as for any visualization.) A chart reads exactly one input (or the one
output of its pinned script template), and every `field` names one of its columns.

A chart can refuse at render for **density**: when an occupied mark's final category-band allocation (after grouping
and gaps) is under one CSS pixel — too many categories for the frame — the draw refuses with
`chart.rule.category-density`, naming the displayed axis, the category count and the group count. Widen the frame or
aggregate categories to recover; the same document draws in a larger frame. The row and mark caps are judged first.

- **Five bar forms.** `x` the band and `y` the value draws **vertical** bars; `y` the band and `x` the value,
  **horizontal** ones. A `color` field splits each band into series, and then the value's `stack` is required:
  `"zero"` **stacked** (above), `null` **grouped** side by side, `"normalize"` **normalized** to 100 % of each band
  (its `format` must be `percent`). Without `color`, leave `stack` out.
- **Nothing is left to a library's default.** The band's `sort` is required: `"ascending"`, `"descending"`, `null`
  (input order), an explicit list of values, or by each band's total — `"y"`/`"-y"` vertical, `"x"`/`"-x"`
  horizontal. The value's `aggregate` is required: `sum`, `mean`, `min`, `max`, or `count` (which takes no
  `field`; on a linear scale its value axis marks whole numbers only, except under a `scale.domain` with an end that is not whole; a log scale and a `normalize` share keep their own ticks). A series' `sort` is required too, in the same forms without the by-total ones.
- **Types.** The band is `nominal`, `ordinal` or `temporal` (a DATE or TIMESTAMP column); the value is
  `quantitative` over a numeric column; the band and series columns are not nullable. A temporal band is
  grouped and labelled in UTC, its `format` one of `date`, `month`, `year`, `datetime`.
- **Named number formats only:** `integer`, `decimal(n)` (n 0–6), `percent`, `compact`, `currency(XXX)` (an ISO
  currency code). The objects are closed — no format string, colour, font, size or library option; the host's
  theme styles the chart.
- **Text is plain.** A title or label is at most 200 characters, no control characters; `<` and `>` are allowed
  and drawn as text, never as markup. A channel's `title` absent is its default (the field name, `Sum of amount`
  for the value), `null` is none; without `config.title` the chart draws no title (the card heading names it).
- **Never write `bindings`.** The save derives them from the encoding (`{"amount": "amount", ...}`) and the read
  returns them; any other map is refused. A chart has no `presentation`.
- **Count bars with `mark_count`:** the distinct band × series cells with a value. The example with 2 regions ×
  2 products in its fixture has `mark_count` 4.

**Colour by value.** When the bars' length shows one measure and you want a second measure read from their colour,
write `color` as a **shade** — a quantitative `color` with an `aggregate` and `scale: "sequential"`:

```json
"encoding": {
  "x": { "field": "region", "type": "nominal", "sort": "-y" },
  "y": { "field": "amount", "type": "quantitative", "aggregate": "sum" },
  "color": { "field": "margin", "type": "quantitative", "aggregate": "mean", "scale": "sequential" }
}
```

- Each bar takes one of seven steps from the smallest to the largest shade of the bars drawn; the legend is that
  scale (the two end values and the seven steps), at the top unless `color.legend` places it (`null` for none).
- The shade's field is a numeric column, with every aggregate (`count` counts its non-null values). The bar then has
  one series: leave `stack` and `fields` out.
- A shade has no `title` or `sort`. `mark_count` counts the bars, one per band, as without a colour.

**Sequential or diverging?** `scale: "sequential"` runs from the smallest shade to the largest. Use
`scale: "diverging"` when the shade lies on two sides of a middle that means something — a change (up or down), a
difference from a target — and give that middle as `mid` (zero when left out). Both sides use the same distance, so
equal gaps above and below the middle get equally strong colours; the legend reads the middle minus and plus the
farthest gap:

```json
"color": { "field": "vs_target", "type": "quantitative", "aggregate": "sum", "scale": "diverging", "mid": 100 }
```

- `mid` is admitted with `diverging` only, and must be a finite number.

**Line or area?** A `line` shows how values move along an ordered axis (time, a number, an ordered category) and
compares a few series; an `area` shows the same where the amount itself matters — filled down to zero, or stacked
to show how the parts add up to a total (`"normalize"`: shares of it). Prefer a bar for unordered categories.

```json
"config": {
  "mark": { "type": "line" },
  "encoding": {
    "x": { "field": "day", "type": "temporal", "format": "date" },
    "y": { "field": "amount", "type": "quantitative", "aggregate": "sum", "format": "compact", "unit": "kWh" },
    "color": { "field": "site", "type": "nominal", "sort": "ascending" }
  }
}
```

- **A time `x` is a position, never a band**, on a line or an area: `{field, type: "temporal", format?}` — a
  continuous UTC axis (`format` `date`, `month`, `year` or `datetime`), no `sort`. A number `x` is a position too
  (`type: "quantitative"`, a number format, optional `unit` and `scale`). A category `x` is a band, as on a bar
  (`nominal` or `ordinal`, `sort` required). A time `x` and a category `x` take no `unit`.
- **The look is fixed:** a smooth line that never overshoots its points, a dot on each line's last point, and with
  2 to 4 series their names at the lines' ends. You may write `mark.curve` (`smooth`, `step`, `linear`),
  `mark.points` (`end`, `markers`, `none`), `mark.labels: "last"` (the last value at the line's end) and a legend
  place (`color.legend.orient` `top`, `bottom`, `left`, `right`; `null` for none) — nothing else. A null value is a
  gap in the line.
- **A line never stacks** (leave `stack` out). An area may: with `color` or `fields`, `stack` is `"zero"`,
  `"normalize"` (format `percent`) or `null`; without them, leave it out.

**Scatter?** A `scatter` shows how two measures of the same rows relate: one point per row, never aggregated, at its
`x` and `y`. A third measure can set each point's size (`size`: the bubble chart, the area following the value), a
fourth its colour (`color` as a shade, as the bar's), or `color` can split the points into series (at most 8).

```json
"config": {
  "mark": { "type": "scatter" },
  "encoding": {
    "x": { "field": "visits", "type": "quantitative", "format": "compact" },
    "y": { "field": "revenue", "type": "quantitative", "format": "currency(EUR)" },
    "size": { "field": "orders" },
    "color": { "field": "channel", "type": "nominal", "sort": "ascending" }
  }
}
```

- `x` and `y` are positions with no `aggregate` and no `sort`: `x` `quantitative` or `temporal`, `y` `quantitative`
  only. A log `scale` is allowed on both; `zero` is false unless you write it.
- `size` is `{field, range?}`: a numeric column, `range` the smallest and largest diameter (default `[6, 40]`,
  each 4 to 64, increasing).
- At most **1,000 rows** are drawn; above that the chart is refused. With more rows, aggregate in the query (a row
  per group) or pick another type. A row with a null `x`, `y` or size is not drawn.
- `mark_count` counts the rows drawn.

**Pie?** Parts of a whole, at most eight slices; default `inner: 0.6` is a ring, `inner: 0` a disc.
With many parts prefer a bar. The smallest parts fold into Other, last. Negative aggregates refuse the chart.
Labels stay inside slices where they fit; switching a slice off re-proportions the rest. Options: dashboards §2.1.2.

```json
"config": {"mark": {"type": "pie"}, "encoding": {
  "theta": {"field": "amount", "type": "quantitative", "aggregate": "sum"},
  "color": {"field": "channel", "type": "nominal", "sort": null}
}}
```

**Combo?** Choose `combo` for an amount beside a rate on one category band, two to four layers; for one measure use
bar or line. Each layer is `{mark: "bar"|"line"|"area"|"point", y, axis?: "left"|"right", title?}`, with one
aggregated value, no fields/stack/colour. At least one layer is left (default). One scale and format per axis,
inherited even from hidden layers; any bar/area makes that axis linear with zero in its domain, never zero:false.
The category heads the card; visible layer rows retain layer order; pointing inside a bar selects it and keeps its row.

```json
{"mark":{"type":"combo"},"encoding":{"x":{"field":"month","type":"nominal","sort":null},"layers":[{"mark":"bar","y":{"field":"amount","type":"quantitative","aggregate":"sum"}},{"mark":"line","axis":"right","y":{"field":"rate","type":"quantitative","aggregate":"mean","format":"percent"}}]}}
```

**Heatmap?** Use `heatmap` for a measure over two categories, such as weekday by hour: a few dozen to 1,000 cells. Aggregate in the query above 1,000; use a line for an ordered time series. Missing or all-null cells are empty, not zero. Labels default to none; choose `values` for a few cells.
```json
"config": {"mark": {"type": "heatmap", "labels": "values"}, "encoding": {
  "x": {"field": "hour", "type": "nominal", "sort": "ascending"},
  "y": {"field": "weekday", "type": "nominal", "sort": null},
  "color": {"field": "orders", "type": "quantitative", "aggregate": "sum", "scale": "sequential"}
}}
```

**Histogram?** Choose one numeric column's distribution; add a series to compare groups, or `share` for unequal groups. Aggregate nothing in the query: the engine bins the rows. `bins` is a target (5–50, default Sturges); nice edges may give fewer bins. The last bin includes its upper edge. Options: dashboards §2.1.2.

```json
"config": {"mark": {"type": "histogram", "bins": 10}, "encoding": {
  "x": {"field": "duration", "type": "quantitative", "unit": "ms"},
  "y": {"aggregate": "count"},
  "color": {"field": "site", "type": "nominal", "sort": null}
}}
```

**Box?** Use `box` for a number's spread in each category; use a bar for a total or one number per category.
The median, interpolated quartiles and whiskers are fixed; `outliers` is `points` (default) or `none`.
At most 50 boxes, 200 outside points per box and 1,000 drawn overall; the card counts every outside point.
No legend or authored tooltip. A box's value axis includes zero only with `zero: true`. Options: dashboards §2.1.2.
```json
"config": {"mark": {"type": "box"}, "encoding": {
  "x": {"field": "region", "type": "nominal", "sort": null},
  "y": {"field": "amount", "type": "quantitative"}
}}
```

**`waterfall`:** each bar starts where the previous one ended; the first is the opening and `total: "end"` (default) closes with the sum. `x` is a band (`sort: null` keeps row order), `y` one value (`aggregate` required; no `fields`, `stack`, `color` or `tooltip`; axis always holds zero, log refused). Options: `"total": "end" | "none"`, `"labels": "values" | "none"`. At most 50 bars. Repeated categories form one step; zero keeps its bar. Rises, falls and total take three theme colours; the legend is a key only. Example: `{"mark":{"type":"waterfall"},"encoding":{"x":{"field":"step","type":"nominal","sort":null},"y":{"field":"amount","type":"quantitative","aggregate":"sum","unit":"USD"}}}`.

**`funnel`:** choose for the ordered steps something passes through, at most twelve; choose a bar to compare unrelated categories. `stage` is a nominal/ordinal band, `value` one aggregate. Zero remains a thin bar; negatives refuse. No legend, `color`, `tooltip`, temporal stage, value `fields`, `stack`, `scale` or `axis`. `labels` is `percent_of_first` (default), `percent_of_previous` or `value`; options and share edge cases: `docs/dashboards.md`. Example: `{"mark":{"type":"funnel"},"encoding":{"stage":{"field":"step","type":"nominal","sort":null},"value":{"field":"n","type":"quantitative","aggregate":"sum"}}}`.

**Gauge?** Choose `gauge` for one number against a known range, with optional zones or a target. For a trend
choose a line; for several values choose a bar. `value` aggregates all rows; its `scale.domain` is required.
No `fields`, `stack`, channel title, axis, `color` or authored tooltip. The true number stays in the card
when the arc clamps to an end. Bands and Target have keys, never switches. Options: `docs/dashboards.md`.
```json
{"mark":{"type":"gauge","target":70,"bands":[{"to":100,"tone":"good"}]},"encoding":{"value":{"field":"uptime","type":"quantitative","aggregate":"mean","scale":{"domain":[0,100]},"unit":"%"}}}
```


**Sparkline?** Choose `sparkline` for one measure over ordered x in a table row or card only a few
lines high. Choose a line chart when axes help. No axes, title or legend. The end dot remains at every
size; the last value follows it where it fits. The value's unit follows the value; a number x's unit follows x only in
its card heading. Options: `docs/dashboards.md`.

```json
{"mark":{"type":"sparkline"},"encoding":{"x":{"field":"day","type":"temporal"},"y":{"field":"visits","type":"quantitative","aggregate":"sum"}}}
```

**Radar?** Compare several series across 3 to 12 category axes, at most 6 series, on one scale from zero.
Use a bar for more axes or series, or negative values. `theta` is a band (`sort` required), `r` one
aggregate, `color` optional series. Each cell is one point; nulls leave gaps joined by the polygon;
negatives refuse the chart. `fill` defaults to true. The card heads with the axis and lists the visible
series, keeping the hovered row. No authored scale, channel title or extra tooltip.
```json
{"mark":{"type":"radar"},"encoding":{"theta":{"field":"metric","type":"nominal","sort":null},"r":{"field":"score","type":"quantitative","aggregate":"mean"},"color":{"field":"team","type":"nominal","sort":null}}}
```

**Treemap?** Choose `treemap` for a whole split into nested parts by size: one to three levels, at most
500 positive leaves. Use a bar for exact comparisons; negative aggregates refuse the chart.
Without `color`, the first path level supplies colours; a series field splits paths by its values.
A quantitative shade colours leaves by another aggregate. The legend is a key; ArrowRight reaches every cell.

```json
{"mark":{"type":"treemap"},"encoding":{"path":[{"field":"region"},{"field":"product"}],"size":{"field":"amount","type":"quantitative","aggregate":"sum"}}}
```

Options, omitted labels and tiny-cell behaviour: `docs/dashboards.md`.

**On every type, except where an item names its types:**
- **`fields` instead of `color`** (bar, line and area only; a scatter's and a box's `y` take one `field` and no `aggregate`):
  `"y": {"fields": [{"field": "plan"}, {"field": "actual", "title": "Actual"}], "type": "quantitative",
  "aggregate": "sum"}` draws one series per field, in the list's order (2 to 8 fields;
  `field` and `color` are then left out).
- **`unit`** (at most 16 characters) is written after each value: on the value, a field entry, a number `x`, a
  scatter's `y`, a box's `y`, a pie's `theta`, a radar's `r`, a tooltip detail. On a sparkline only values and the card's number x carry it. On an axis the unit also follows the title
  (`Distance (km)`; `title: null` writes neither title nor unit), never a tick.
- **`encoding.tooltip` (bar, line, area, scatter and combo only):** up to 6 details `{field, title?, format?, unit?}` to show beside each point or bar (not on a funnel or gauge; not on a treemap or radar: their cards are the type's own).
- **`scale` (on a value or a number axis; not on a pie, a histogram's x, a sparkline's x or a radar's r):** `{domain?: [lo, hi], type?: "linear" | "log", zero?: true | false}` (not on a funnel's value or a treemap's `size`; a gauge requires only `{domain: [lo, hi]}`). A bar's, an area's and a waterfall's value
  always start at zero (`zero: false` is refused). A log scale is for an unstacked bar, a line, a sparkline, a scatter or a box only, with no
  `zero`; a value at or below zero is then not drawn.

A chart refusal is `visualization.validation.config_schema_invalid` with `details.renderer: "chart"`; each
failure's `path` names the field. Its `details.reason` says what to fix:

| `details.reason` | Fix |
|---|---|
| `schema` | the document breaks the schema at `details.pointer` (`details.keyword` says how) — often a missing `sort`, `aggregate` or `stack`, or an unknown key |
| `chart.inputs.cardinality` / `chart.transform.output_unknown` | several inputs and no script template, so the chart cannot know its columns: keep one input, or pin a script template that combines them |
| `chart.field.unknown` / `chart.field.binary` / `chart.field.null_type` | name a column that exists and is neither BINARY nor NULL-typed |
| `chart.measure.not_numeric` | put a numeric column on the value, on a `quantitative` `x`, or on a shade (`color` quantitative) |
| `chart.category.type_mismatch` | a `temporal` band or `x` needs a DATE or TIMESTAMP column — or make it `nominal` |
| `chart.category.nullable` / `chart.color.nullable` | use a non-nullable band or series column |
| `chart.scale.domain_normalize` / `chart.scale.domain_invalid` | drop `scale.domain` on a normalized stack; else make it increasing, and include zero on a bar, an area or beside `zero: true` |
| `chart.scale.log_unsupported` | use a linear scale — a log scale is refused on an area, on a stacked or normalized value and beside `scale.zero` |
| `chart.scale.domain_log` | a log `domain` must be greater than 0 and increasing |
| `chart.shade.mid_invalid` / `chart.size.range_invalid` | a shade's `mid` must be a finite number; a scatter's `size.range` must increase |
| `chart.bands.outside_domain` / `chart.bands.not_ascending` / `chart.target.outside_domain` | on a gauge, give each band a `to` above the scale's low end and at most its high end, each greater than the one before, and a `target` inside the domain; bands may stop short of the end |
| `chart.format.normalize_percent` / `chart.format.currency_unknown` | format a normalized value `percent`; use a known currency code |
| `chart.bindings.mismatch` | delete `bindings` — the save derives them |

## Proving a visualization — the test loop

A visualization's `tests.cases` are its proof: fixture rows for every input and the assertions a
reader checks (`rendered`, `mark_count` — a chart's bars, `no_console_errors`, `text_visible`, `no_data`,
`value_visible`). For a `chart` the server draws each case with the same chart engine the browser
runs, at 640 × 400, and judges `rendered`, `mark_count`, `no_data` and `text_visible` from that
drawing: a `text_visible` string must be in a text the chart shows. A server without the JavaScript
runtime lists those four as `unjudged` instead. For a `table` or `kpi` the mechanical feasibility
check scans configuration strings and bound strings or INTEGER/DECIMAL scalar numeric text (for
example, `42` and `10.5`) by substring, without numeric normalization. Locale, currency, percent and
rounded display text still need your visual check in the preview. Run the cases against the real
renderer before you hand the work over:

1. **Start** with `visualizations_test_start` (`id`). It tests the WORKING version (the draft) and
   answers `preview_url`, the case names and `expires_at`. Any edit afterwards voids the session —
   finish editing first.
2. **Open `preview_url` in a browser** (Playwright or any headless browser). The page needs no
   login: the token inside the URL is its only credential, so never paste the URL anywhere else.
   It renders every case from its saved fixtures through the same runtime the dashboards use — no
   pipeline runs, no live data. Each case is a `section[data-dp-case="<name>"]`; it gains
   `data-dp-ready="true"` once mounted (or `data-dp-error="<code>"`), and the chart's status chip
   is `.dp-dashboard-status[data-dp-state]` (`success` or `ready` once rendered; `no-data`; `error`). Check
   each case's assertions there. Add `&theme=light` or `&theme=dark` to see both themes.
3. **Submit** with `visualizations_test_submit` — the SAME key that started: `id`, `session_id`,
   one `{name, verdict: "green" | "red", notes}` per case, and optionally the `environment` you
   looked in (`theme`, `viewport`, `browser`, `locale`, `renderer_version`). The server re-runs its
   own mechanical test and answers the status: GREEN only when every verdict is green and that
   test passes; a missing verdict is INCOMPLETE. The preview link stops working.
4. **Upload one screenshot** when the answer is GREEN: `upload` names the `url`, the `header`
   (`DP-Upload-Token`) and the single-use `token`. POST the PNG or WebP bytes (raw body, `Content-Type:
   image/png` or `image/webp`, at most 4 MiB) to `url` with the token in that header — from your
   browser or any HTTP client; your MCP key is not used there. This is the ONE REST call an agent
   makes, and the server audits it. The token works once; a second upload is refused.
   The screenshot is review evidence for the person, not a server check.
5. **Hand over.** Tell the person the run is GREEN and the visualization awaits their release in
   the UI. A RED or INCOMPLETE run: fix the visualization (or the case), then start a new session.

## What the refusals mean

- `visualization.validation.body_invalid` / `dashboard.validation.body_invalid` — the document's shape:
  an unknown key, a wrong JSON type, a missing key, or a collection over its bound. `details.path` names it.
- `visualization.validation.binding_unbound` — a binding path that is not in `config`, or a column the
  input (or the transform's output) does not have.
- `visualization.validation.config_schema_invalid` — the renderer's configuration: for a chart, the v1
  JSON Schema (`details.keyword` and `details.pointer`) or a chart save rule (`details.reason`, a `chart.*` code —
  the table in "Charts" above).
- `dashboard.validation.input_unbound` — a pinned visualization input no source feeds.
- `dashboard.validation.parameter_unbound` — a required pipeline parameter left unbound.
- `dashboard.validation.source_not_released` / `source_not_read_only` — release requires a released pipeline; every source must stay transitively read-only.
- `dashboard.validation.layout_invalid` — an occurrence or control not placed exactly once.
- `dashboard.validation.dependency_not_found` — a pin this workspace does not hold.
- `visualization.test.session_not_found` — the session is not yours (another key started it), or
  the id or token is wrong; `visualization.test.session_expired` — it was already submitted, it
  expired, or the visualization changed since it started: start a new session.

## Rules that hold everywhere here

- A name is a folder path, lower-case, 2–10 segments; it is never renamed.
- The server stores `config` verbatim and never executes it; `presentation.tokens` (table and KPI)
  names theme tokens, never colours.
- Validation is exhaustive: fix every failure the list names, then write once.
- A value chosen in a browser is a request, never proof. When a dashboard's rows depend on the person viewing it,
  read the `dashboards-end-user` reference before you design it: the person's id reaches the pipelines as
  `end_user_id` from the host's relay, never from a binding or a selection.
