---
area: dashboards
layer: reference
purpose: The chart types one by one — each type's rules, options and example, from the five bar forms to the treemap — for the type the dashboards guide's choosing table picked.
---

# Chart types — each type's rules and example

Read this after the `dashboards` guide's "Charts" section: its choosing table picks the type, and it holds what every
type shares — the one document and its schema, the density refusal, `fields`, `unit`, `encoding.tooltip`, `scale` —
and the table of refusal reasons. Here is each type's own part, in the guide's order. Where this page and the type's
schema at `/schemas/chart/1/<type>.schema.json` disagree, the schema wins; the visualization tools' `tests`
description lists what each type's `mark_count` counts.

## Bar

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

## Line and area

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

## Scatter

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

## Pie and combo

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

## Heatmap, histogram and box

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

## Waterfall, funnel and gauge

**`waterfall`:** each bar starts where the previous one ended; the first is the opening and `total: "end"` (default) closes with the sum. `x` is a band (`sort: null` keeps row order), `y` one value (`aggregate` required; no `fields`, `stack`, `color` or `tooltip`; axis always holds zero, log refused). Options: `"total": "end" | "none"`, `"labels": "values" | "none"`. At most 50 bars. Repeated categories form one step; zero keeps its bar. Rises, falls and total take three theme colours; the legend is a key only. Example: `{"mark":{"type":"waterfall"},"encoding":{"x":{"field":"step","type":"nominal","sort":null},"y":{"field":"amount","type":"quantitative","aggregate":"sum","unit":"USD"}}}`.

**`funnel`:** choose for the ordered steps something passes through, at most twelve; choose a bar to compare unrelated categories. `stage` is a nominal/ordinal band, `value` one aggregate. Zero remains a thin bar; negatives refuse. No legend, `color`, `tooltip`, temporal stage, value `fields`, `stack`, `scale` or `axis`. `labels` is `percent_of_first` (default), `percent_of_previous` or `value`; options and share edge cases: `docs/dashboards.md`. Example: `{"mark":{"type":"funnel"},"encoding":{"stage":{"field":"step","type":"nominal","sort":null},"value":{"field":"n","type":"quantitative","aggregate":"sum"}}}`.

**Gauge?** Choose `gauge` for one number against a known range, with optional zones or a target. For a trend
choose a line; for several values choose a bar. `value` aggregates all rows; its `scale.domain` is required.
No `fields`, `stack`, channel title, axis, `color` or authored tooltip. The true number stays in the card
when the arc clamps to an end. Bands and Target have keys, never switches. Options: `docs/dashboards.md`.
```json
{"mark":{"type":"gauge","target":70,"bands":[{"to":100,"tone":"good"}]},"encoding":{"value":{"field":"uptime","type":"quantitative","aggregate":"mean","scale":{"domain":[0,100]},"unit":"%"}}}
```


## Sparkline, radar and treemap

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
