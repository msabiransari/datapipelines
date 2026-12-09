// Brief 1079 (design record 2026-11-14 §9 T14, "all fifteen types together on the reference page"): one conformance
// test over the look reference page's inputs. D1–D3: one ordered family, written here and nowhere else in this file,
// is the page script's WIRES in order, the page's wire sections in order, and, as sets without a repeat, the engine's
// registered types and the tile files. D4: the tile caption guards each optional field. D5–D7: every type has the nine
// standard tiles at their frames with their intended expectations. Then every tile, at its fixed frame or at the four
// widths of a fluid tile, is drawn by the product engine and compared with its hand-written expect (type, state,
// rendered level when the expect names one, the exact refusal code). A failure names the wire, the tile and the frame.
// Reads fixed paths under MODULE only; no browser (font fitting, CSP and the page's own drawing are the browser test's).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";
import vm from "node:vm";
import { MODULE, engine } from "./engine.mjs";

/** The fifteen wires in the record's §4.5 order: the independent oracle (brief D1; G8 keeps it). */
const FAMILY = ["bar", "line", "area", "scatter", "pie", "combo", "heatmap", "histogram", "box", "waterfall", "funnel", "gauge", "sparkline", "radar", "treemap"];
/** The page's sections that are not a wire's (D2); `dashboard-row` sits between combo and heatmap. */
const NOT_WIRES = new Set(["study", "levels", "dashboard-row", "forest", "tokens"]);
const REFERENCE = join(MODULE, "src/reference");
const TILES = join(REFERENCE, "tiles");
/** The width each level of a fluid tile is drawn at, height from the tile (D6). */
const FLUID_WIDTHS = { full: 480, compact: 240, minimal: 100, "too-small": 60 };
/** The seven standard tiles (D5) with their frames and the level each frame gives. */
const STANDARD = [
  ["full-edge", 360, 240, "full"],
  ["full-below", 359, 240, "compact"],
  ["compact-edge", 200, 140, "compact"],
  ["compact-below", 199, 140, "minimal"],
  ["minimal-edge", 80, 24, "minimal"],
  ["minimal-below", 79, 24, "too-small"],
];
const NINE = ["empty", "hostile", ...STANDARD.map((s) => s[0]), "fluid"];
/** D5's table for the twelve wires after spec 1: tiles before → after, legend at full/compact/minimal, counts. */
const ADDED = {
  scatter: { before: 7, legend: ["none", "none", "none"], counts: { points: 12, dots: 0 } },
  pie: { before: 7, legend: ["top", "bottom", "none"], counts: { slices: 8, dots: 0 } },
  combo: { before: 7, legend: ["top", "bottom", "none"], counts: { dots: 6 } },
  heatmap: { before: 9, legend: ["top", "bottom", "none"], counts: { cells: 12, dots: 0 } },
  histogram: { before: 7, legend: ["none", "none", "none"], counts: { dots: 0 } },
  box: { before: 10, legend: ["none", "none", "none"], counts: { points: 2, dots: 0 } },
  waterfall: { before: 9, legend: ["top", "bottom", "none"], counts: { dots: 0 } },
  funnel: { before: 12, legend: ["none", "none", "none"], counts: { dots: 0 } },
  gauge: { before: 8, legend: ["top", "bottom", "none"], counts: { arcs: 1, dots: 0 } },
  sparkline: { before: 10, legend: ["none", "none", "none"], counts: { dots: 1 } },
  radar: { before: 8, legend: ["top", "bottom", "none"], counts: { points: 12, dots: 0 } },
  treemap: { before: 10, legend: ["top", "bottom", "none"], counts: { cells: 4, dots: 0 } },
};
const LEVELS = ["full", "compact", "minimal"];

const script = readFileSync(join(REFERENCE, "reference.js"), "utf8");
const html = readFileSync(join(REFERENCE, "index.html"), "utf8");

/** The page script's `var WIRES = [...]`, or a failure when it has none or an empty one (the assembly reads it too). */
function scriptWires(text) {
  const m = /var WIRES = \[([^\]]*)\];/.exec(text);
  assert.ok(m, "reference.js declares no `var WIRES = [...]`");
  const names = Array.from(m[1].matchAll(/"([^"]+)"/g), (x) => x[1]);
  assert.ok(names.length > 0, "reference.js declares an empty WIRES");
  return names;
}

/** index.html's section ids in document order, the known non-wire sections removed. */
function htmlWires(text) {
  return sectionIds(text).filter((id) => !NOT_WIRES.has(id));
}

function sectionIds(text) {
  return Array.from(text.matchAll(/<section\b[^>]*?\sid=["']([^"']+)["']/g), (section) => section[1]);
}

function tileFiles() {
  return readdirSync(TILES).filter((f) => f.endsWith(".json")).map((f) => f.slice(0, -5));
}

function tilesOf(wire) {
  return JSON.parse(readFileSync(join(TILES, wire + ".json"), "utf8"));
}

const repeats = (list) => list.filter((x, i) => list.indexOf(x) !== i);
const sorted = (list) => list.slice().sort();

test("D1-D3: the page script's WIRES and the page's wire sections are the family in order", () => {
  assert.deepEqual(scriptWires(script), FAMILY, "reference.js WIRES against the family");
  assert.deepEqual(htmlWires(html), FAMILY, "index.html's wire sections (study, levels, dashboard-row, forest, tokens removed) against the family");
  const ids = sectionIds(html);
  assert.ok(ids.indexOf("dashboard-row") === ids.indexOf("combo") + 1 && ids.indexOf("heatmap") === ids.indexOf("dashboard-row") + 1, "dashboard-row sits between combo and heatmap: " + ids);
  for (const wire of FAMILY) assert.ok(html.includes(`id="tiles-${wire}"`), `index.html has no tile grid tiles-${wire}`);
});

test("D1-D3: the engine's registered types and the tile files are the family, each once", () => {
  const registered = Array.from(engine().types(), (t) => t.name);
  assert.deepEqual(repeats(registered), [], "a type registered twice");
  assert.deepEqual(sorted(registered), sorted(FAMILY), "the engine's registered types against the family");
  const files = tileFiles();
  assert.deepEqual(repeats(files), [], "a tile file twice");
  assert.deepEqual(sorted(files), sorted(FAMILY), "the tile files against the family");
});

test("D1-D3: control - a missing wire, an unknown section and an empty WIRES are each a mismatch", () => {
  assert.notDeepEqual(scriptWires(script.replace('"waterfall", ', "")), FAMILY);
  const planted = html.replace('<section id="tokens"', '<section class="ref-section" id="donut"></section>\n    <section id="tokens"');
  assert.notDeepEqual(htmlWires(planted), FAMILY);
  assert.throws(() => scriptWires(script.replace(/var WIRES = \[[^\]]*\];/, "var WIRES = [];")), /empty WIRES/);
  assert.throws(() => scriptWires(script.replace(/var WIRES = /, "var KINDS = ")), /declares no/);
});

test("D1: study pairs are counted for a truthy tile.study only (waterfall carries null)", () => {
  const pairs = {};
  for (const wire of FAMILY) for (const t of tilesOf(wire)) if (t.study) pairs[wire] = (pairs[wire] || 0) + 1;
  assert.deepEqual(pairs, { bar: 3, line: 1, area: 1 });
  assert.ok(tilesOf("waterfall").every((t) => t.study === null), "waterfall's tiles carry study: null");
});

/** reference.js's caption function, evaluated alone (D4): the page draws it through textContent. */
function expectLineFn() {
  const start = script.indexOf("function expectLine(e) {");
  assert.ok(start >= 0, "reference.js has no expectLine");
  let depth = 0;
  let end = -1;
  for (let i = script.indexOf("{", start); i < script.length; i++) {
    if (script[i] === "{") depth++;
    else if (script[i] === "}" && --depth === 0) {
      end = i + 1;
      break;
    }
  }
  return vm.runInNewContext("(" + script.slice(start, end) + ")");
}

test("D4: the caption guards each optional rendered field, and a zero dot count is said", () => {
  const line = expectLineFn();
  const bare = line({ state: "rendered" });
  assert.equal(bare.includes("undefined"), false, bare);
  assert.equal(bare, "expect: rendered · labels not asserted");
  assert.equal(line({ state: "rendered", level: "minimal", legend: "none", struck: [], dots: 0 }), "expect: rendered · minimal · legend none · 0 end dots · labels not asserted");
  assert.equal(line({ state: "rendered", level: "full", legend: "top", struck: ["string:A"], dots: 1, labels: "none" }), "expect: rendered · full · legend top · struck string:A · 1 end dot · labels none");
  assert.equal(line({ state: "refused", code: "chart.too_many_series" }), "expect: refused (chart.too_many_series)");
  assert.equal(line({ state: "too-small" }), "expect: too-small");
});

for (const wire of FAMILY) {
  test(`D5-D7: ${wire} carries the nine standard tiles at their frames, with their intended expectations`, () => {
    const tiles = tilesOf(wire);
    const ids = tiles.map((t) => t.id);
    assert.deepEqual(repeats(ids), [], `${wire}: a tile id twice`);
    const missing = NINE.filter((id) => !ids.includes(id));
    assert.deepEqual(missing, [], `${wire}: tiles missing of the nine`);
    assert.ok(tiles.length >= NINE.length, `${wire}: ${tiles.length} tiles, under the floor of nine`);
    const by = Object.fromEntries(tiles.map((t) => [t.id, t]));
    assert.deepEqual(by.empty.frame, { w: 360, h: 240 }, `${wire}:empty frame`);
    assert.equal(by.empty.expect.state, "no-data", `${wire}:empty expect`);
    assert.deepEqual(by.hostile.frame, { w: 480, h: 300 }, `${wire}:hostile frame`);
    assert.equal(by.hostile.expect.state, "rendered", `${wire}:hostile state`);
    assert.equal(by.hostile.expect.level, "full", `${wire}:hostile level`);
    for (const [id, w, h, level] of STANDARD) {
      assert.deepEqual(by[id].frame, { w, h }, `${wire}:${id} frame`);
      assert.equal(by[id].expect.state, level === "too-small" ? "too-small" : "rendered", `${wire}:${id} state`);
      if (level !== "too-small") assert.equal(by[id].expect.level, level, `${wire}:${id} level`);
    }
    assert.equal(by.fluid.frame.fluid, true, `${wire}:fluid is fluid`);
    assert.equal(by.fluid.frame.h, 240, `${wire}:fluid height`);
    assert.deepEqual(Object.keys(by.fluid.expect).sort(), ["compact", "full", "minimal", "too-small"], `${wire}:fluid's four level-keyed expects`);
    const added = ADDED[wire];
    if (!added) return;
    assert.equal(tiles.length, added.before + 7, `${wire}: ${added.before} tiles before, seven appended`);
    assert.deepEqual(ids.slice(added.before), [...STANDARD.map((s) => s[0]), "fluid"], `${wire}: the seven are appended after every existing tile`);
    const want = (level) => (level === "too-small" ? { state: "too-small" } : Object.assign({ state: "rendered", level, legend: added.legend[LEVELS.indexOf(level)], struck: [] }, added.counts));
    for (const [id, , , level] of STANDARD) assert.deepEqual(by[id].expect, want(level), `${wire}:${id} expect`);
    for (const level of Object.keys(FLUID_WIDTHS)) assert.deepEqual(by.fluid.expect[level], want(level), `${wire}:fluid@${level} expect`);
    for (const id of ids.slice(added.before)) assert.deepEqual(by[id].hidden, [], `${wire}:${id} hides nothing`);
  });
}

/** Every draw of one tile: [label, frame, expect]; a fluid tile is drawn at the four widths of D6. */
function drawsOf(tile) {
  if (tile.frame.fluid) return Object.entries(FLUID_WIDTHS).map(([level, w]) => [`@${level} ${w} x ${tile.frame.h}`, { w, h: tile.frame.h }, tile.expect[level]]);
  return [[`${tile.frame.w} x ${tile.frame.h}`, { w: tile.frame.w, h: tile.frame.h }, tile.expect]];
}

test("A.1-A.2: every tile of every wire, drawn by the product engine, is what its expect says", () => {
  const R = engine();
  const problems = [];
  const states = {};
  let tiles = 0;
  let draws = 0;
  const perWire = [];
  for (const wire of FAMILY) {
    const list = tilesOf(wire);
    tiles += list.length;
    let wireDraws = 0;
    for (const tile of list) {
      for (const [label, frame, e] of drawsOf(tile)) {
        const where = `${wire}:${tile.id} (${label})`;
        draws++;
        wireDraws++;
        if (!e || !e.state) {
          problems.push(`${where}: no expect`);
          continue;
        }
        const r = R.render({ type: wire, document: tile.document, columns: tile.columns, types: tile.types, frame, theme: "light", measure: null, hidden: tile.hidden.slice() });
        states[r.state] = (states[r.state] || 0) + 1;
        if (r.type !== wire) problems.push(`${where}: type ${r.type}`);
        if (r.state !== e.state) problems.push(`${where}: state ${r.state}, the expect says ${e.state}`);
        if (r.state === "rendered" && e.level && r.level !== e.level) problems.push(`${where}: level ${r.level}, the expect says ${e.level}`);
        if (e.state === "refused") {
          const code = r.summary && r.summary.refusal ? r.summary.refusal.code : null;
          if (code !== e.code) problems.push(`${where}: refusal ${code}, the expect says ${e.code}`);
        }
        if (r.state === "rendered" && !(r.primitives && r.primitives.length > 0)) problems.push(`${where}: rendered with no primitive`);
      }
    }
    perWire.push(`${wire}=${list.length}/${wireDraws}`);
  }
  console.log(`reference conformance: tiles/draws per wire ${perWire.join(" ")}`);
  console.log(`reference conformance: ${tiles} tiles, ${draws} draws, states ${JSON.stringify(states)}`);
  assert.deepEqual(problems, [], "tiles that differ from their expect");
  assert.ok(Object.keys(states).length >= 4, "four distinct states across the page: " + JSON.stringify(states));
  assert.ok(tiles >= 259 && draws >= 304, `non-vacuity: ${tiles} tiles and ${draws} draws (brief 1079: 259 and 304)`);
});

test("A.1: a sample of each wire's source tile (the chart inventory's first tile), drawn at its own frame", () => {
  const R = engine();
  const SOURCE = { bar: "one-series", line: "one-series", area: "one-series", scatter: "plain", pie: "ring", combo: "bar-line", heatmap: "plain", histogram: "plain", box: "plain", waterfall: "bridge", funnel: "five-stages", gauge: "zones", sparkline: "value", radar: "two-series", treemap: "plain" };
  assert.deepEqual(Object.keys(SOURCE), FAMILY);
  for (const wire of FAMILY) {
    const t = tilesOf(wire).find((x) => x.id === SOURCE[wire]);
    assert.ok(t, `${wire}: no source tile ${SOURCE[wire]}`);
    const r = R.render({ type: wire, document: t.document, columns: t.columns, types: t.types, frame: t.frame, theme: "light", measure: null, hidden: t.hidden.slice() });
    assert.equal(r.state, "rendered", `${wire}:${t.id}`);
    console.log(`sample ${wire}:${t.id} state=${r.state} level=${r.level} marks=${r.summary.marks} series=${(r.summary.series || []).length}`);
  }
});
