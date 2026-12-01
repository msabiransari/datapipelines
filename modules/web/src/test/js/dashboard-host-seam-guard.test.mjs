// The host-seam guard (#1123, A.2 / REC §4.3 C2): the client library's files reach `fetch`,
// `location`, `navigator`, `document.cookie`, `toLocale*`, `Intl`, `window.open`, storage, the
// clipboard, dialogs and a bare `document`/`window` ONLY inside the one seam section of the runtime.
// It builds the file list exactly as the page is served (the engine's LOAD-ORDER.txt, then the vendor
// manifest's runtime block), strips comments and string literals, and fails on any use outside the
// seam that its allow-list does not name — an entry whose use is gone fails too, so neither a miss nor
// a removed guard can pass. It fails when it scanned fewer than FILE_FLOOR files, when the engine's
// load order and the engine's folder name different files, or when it found no seam section. The count
// is a floor, not a pin: the chart engine gains a file with every chart type, and a new file is scanned
// because the list is read, not written here.
//
// Each allow-list entry ANCHORS its occurrences to the exact approved expressions (the module export
// and the api.register), so a replacement access in the same file is a violation, and every pattern is
// matched whitespace-insensitively (`fetch (` is `fetch(`). Only the runtime may hold the seam section:
// forged `host-seam` markers in any other file grant nothing.

import test from "node:test";
import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { dirname, join, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";

import { ENGINE_DIR, engineFiles } from "./support/js-rendered.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const STATIC_ROOT = resolve(here, "../../main/resources/static");
const manifest = JSON.parse(readFileSync(join(STATIC_ROOT, "vendor/design-system/vendor-manifest.json"), "utf8"));

// The forbidden patterns, one per dependency class (A.2). The allow-list names a (file, pattern) pair
// with its exact count and its anchor expressions; an additional access fails, and a removed one fails.
const PATTERNS = [
  "fetch(",
  "XMLHttpRequest",
  "WebSocket",
  "EventSource",
  "sendBeacon",
  "location.",
  "location[",
  "history.",
  "navigator.",
  "document.cookie",
  "localStorage",
  "sessionStorage",
  "indexedDB",
  "toLocale",
  "Intl.",
  "window.open",
  ".href =",
  "alert(",
  "confirm(",
  "prompt(",
  "console.",
  "document.",
  "window.",
];

/** Each pattern as a whitespace-insensitive regex (insignificant whitespace around `.`, `(`, `[`, `=`). */
function patternRegex(pattern) {
  switch (pattern) {
    case "fetch(": return /\bfetch\s*\(/g;
    case "XMLHttpRequest": return /\bXMLHttpRequest\b/g;
    case "WebSocket": return /\bWebSocket\b/g;
    case "EventSource": return /\bEventSource\b/g;
    case "sendBeacon": return /\bsendBeacon\b/g;
    case "location.": return /\blocation\s*\./g;
    case "location[": return /\blocation\s*\[/g;
    case "history.": return /\bhistory\s*\./g;
    case "navigator.": return /\bnavigator\s*\./g;
    case "document.cookie": return /\bdocument\s*\.\s*cookie\b/g;
    case "localStorage": return /\blocalStorage\b/g;
    case "sessionStorage": return /\bsessionStorage\b/g;
    case "indexedDB": return /\bindexedDB\b/g;
    case "toLocale": return /\btoLocale[A-Z]/g;
    case "Intl.": return /\bIntl\s*\./g;
    case "window.open": return /\bwindow\s*\.\s*open\b/g;
    case ".href =": return /\.\s*href\s*=/g;
    case "alert(": return /\balert\s*\(/g;
    case "confirm(": return /\bconfirm\s*\(/g;
    case "prompt(": return /\bprompt\s*\(/g;
    case "console.": return /\bconsole\s*\./g;
    case "document.": return /\bdocument\s*\./g;
    case "window.": return /\bwindow\s*\./g;
    default: throw new Error("no regex for pattern " + pattern);
  }
}

/**
 * The allow-list, keyed by file basename. Each entry names a pattern, its exact count, the reason, and
 * the exact anchor expressions (regexes over the stripped line) the occurrences MUST be. The number of
 * anchors equals the count; every occurrence must match an anchor and every anchor must match exactly
 * one occurrence, so a substitution (the export replaced by another `window.` access) fails.
 */
const ALLOW = {
  "datapipelines-dashboard.js": [
    {
      pattern: "window.",
      count: 1,
      reason: "the runtime export (A.2: keep the runtime export)",
      anchors: [/window\.DatapipelinesDashboard\s*=\s*api/],
    },
  ],
  "datapipelines-dashboard-table.js": [
    {
      pattern: "window.",
      count: 2,
      reason: "the module export assignment and its api.register (A.2)",
      anchors: [/window\.DatapipelinesDashboardTable\s*=\s*api/, /window\.DatapipelinesDashboard\s*\)/],
    },
  ],
  "datapipelines-dashboard-kpi.js": [
    {
      pattern: "window.",
      count: 2,
      reason: "the module export assignment and its api.register (A.2)",
      anchors: [/window\.DatapipelinesDashboardKpi\s*=\s*api/, /window\.DatapipelinesDashboard\s*\)/],
    },
  ],
  "datapipelines-chart-interactions.js": [
    {
      pattern: "window.",
      count: 1,
      reason: "outside lane 1123 (the export at its own api assignment)",
      anchors: [/window\.DatapipelinesChartInteractions\s*=\s*api/],
    },
  ],
  "datapipelines-dashboard-chart.js": [
    {
      pattern: "window.",
      count: 2,
      reason: "outside lane 1123 (the export and its api.register)",
      anchors: [/window\.DatapipelinesDashboardChart\s*=\s*api/, /window\.DatapipelinesDashboard\s*\)/],
    },
  ],
};

/**
 * The fewest files a whole scan reads: the engine's 41 and the runtime's 5 when this floor was last
 * raised. A scan below it lost a file; a scan above it is a library that grew (raise the floor then).
 */
const FILE_FLOOR = 46;

/** Every `.js` file under the engine's folder, `types/` included, as LOAD-ORDER.txt names them, sorted. */
function engineFolderFiles() {
  const found = [];
  (function walk(dir) {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      if (entry.isDirectory()) walk(join(dir, entry.name));
      else if (entry.name.endsWith(".js")) found.push(relative(ENGINE_DIR, join(dir, entry.name)).split(sep).join("/"));
    }
  })(ENGINE_DIR);
  return found.sort();
}

/** The runtime's file basename — the only file whose marked seam section is excluded. */
const RUNTIME_FILE = "datapipelines-dashboard.js";

function files() {
  const runtime = manifest["datapipelines-dashboard-runtime"].files.map((f) => resolve(STATIC_ROOT, f));
  const engine = engineFiles().map((f) => resolve(ENGINE_DIR, f));
  return { runtime, engine, all: [...engine, ...runtime] };
}

/** Comments and string literals become spaces (line breaks kept), so a code line keeps its number. */
function strip(text) {
  let out = "";
  let i = 0;
  const n = text.length;
  while (i < n) {
    const c = text[i];
    const next = text[i + 1];
    if (c === "/" && next === "/") {
      while (i < n && text[i] !== "\n") { out += " "; i++; }
    } else if (c === "/" && next === "*") {
      out += "  "; i += 2;
      while (i < n && !(text[i] === "*" && text[i + 1] === "/")) {
        out += text[i] === "\n" ? "\n" : " ";
        i++;
      }
      if (i < n) { out += "  "; i += 2; }
    } else if (c === "'" || c === '"' || c === "`") {
      const quote = c;
      out += " "; i++;
      while (i < n) {
        const ch = text[i];
        if (ch === "\\") { out += "  "; i += 2; continue; }
        if (ch === quote) { out += " "; i++; break; }
        out += ch === "\n" ? "\n" : " ";
        i++;
      }
    } else {
      out += c;
      i++;
    }
  }
  return out;
}

/** The seam markers' 1-based line numbers; the runtime alone may hold exactly ONE begin/end pair, in order. */
function seamMarkers(text) {
  const lines = text.split("\n");
  const begins = [];
  const ends = [];
  for (let i = 0; i < lines.length; i++) {
    if (lines[i].includes("// host-seam:begin")) begins.push(i + 1);
    if (lines[i].includes("// host-seam:end")) ends.push(i + 1);
  }
  return { begins, ends };
}

/** The 1-based line number of a character index in [text], via the precomputed line starts. */
function lineIndex(text) {
  const starts = [0];
  for (let i = 0; i < text.length; i++) if (text[i] === "\n") starts.push(i + 1);
  return (index) => {
    let lo = 0;
    let hi = starts.length - 1;
    while (lo < hi) {
      const mid = (lo + hi + 1) >> 1;
      if (starts[mid] <= index) lo = mid;
      else hi = mid - 1;
    }
    return lo + 1;
  };
}

/**
 * The (pattern → [{line, start, text}]) accesses in one file's code, outside the seam. Every individual
 * match is recorded (not one per line), and the code is scanned as ONE string so insignificant whitespace
 * across a line break (`fetch (\n`, `window.\nfoo`) is still seen. Only the RUNTIME's marked seam section
 * is excluded; a forged `host-seam` marker in any other file grants nothing.
 */
function scan(name, text) {
  const { begins, ends } = name === RUNTIME_FILE ? seamMarkers(text) : { begins: [], ends: [] };
  const begin = begins.length === 1 ? begins[0] : -1;
  const end = ends.length === 1 ? ends[0] : -1;
  const stripped = strip(text);
  const lineAt = lineIndex(stripped);
  const insideSeam = (line) => begin !== -1 && end !== -1 && line >= begin && line <= end;
  const hits = {};
  for (const pattern of PATTERNS) {
    const re = patternRegex(pattern);
    for (const m of stripped.matchAll(re)) {
      const line = lineAt(m.index);
      if (insideSeam(line)) continue;
      (hits[pattern] ||= []).push({ line, start: m.index, text: m[0] });
    }
  }
  return hits;
}

/**
 * The occurrences of [pattern] in [name] that are not an approved expression. An occurrence is anchored
 * by matching the anchor AT ITS OWN start position (a sticky match), so a whole line containing an allowed
 * export PLUS a forbidden access on the same line fails: only the exact approved access is admitted.
 */
function anchorViolations(name, text, occurrences, entry) {
  const stripped = strip(text);
  return occurrences.filter((occ) => !entry.anchors.some((anchor) => anchoredAt(anchor, stripped, occ.start)));
}

function anchoredAt(anchor, stripped, index) {
  const sticky = new RegExp(anchor.source, "y");
  sticky.lastIndex = index;
  return sticky.test(stripped);
}

test("the guard scans the whole client library and finds exactly one ordered runtime seam section", () => {
  const { all } = files();
  assert.deepEqual(
    engineFiles().map((f) => f.trim()).sort(),
    engineFolderFiles(),
    "the engine's load order names every .js file of the engine's folder, and no other",
  );
  assert.equal(new Set(all).size, all.length, "no file is scanned twice");
  assert.ok(all.length >= FILE_FLOOR, `scanned ${all.length} files (floor ${FILE_FLOOR})`);
  const rt = readFileSync(resolve(STATIC_ROOT, "js/datapipelines-dashboard.js"), "utf8");
  const { begins, ends } = seamMarkers(rt);
  assert.equal(begins.length, 1, "the runtime has exactly one host-seam:begin marker");
  assert.equal(ends.length, 1, "the runtime has exactly one host-seam:end marker");
  assert.ok(begins[0] < ends[0], "the seam begin precedes its end");
});

test("every forbidden use outside the seam is allow-listed, anchored to its exact expression, with its exact count", () => {
  const { all } = files();
  for (const file of all) {
    const name = file.split("/").at(-1);
    const text = readFileSync(file, "utf8");
    const hits = scan(name, text);
    const allowed = ALLOW[name] || [];
    const expectByPattern = Object.fromEntries(allowed.map((a) => [a.pattern, a]));
    for (const pattern of PATTERNS) {
      const got = (hits[pattern] || []).length;
      const entry = expectByPattern[pattern];
      if (entry) {
        assert.equal(
          got,
          entry.count,
          `${name}: ${pattern} — ${got} use(s), the allow-list says ${entry.count} (${entry.reason})`,
        );
        // Each occurrence must be an approved expression at its OWN position, and each anchor exactly one.
        const violations = anchorViolations(name, text, hits[pattern] || [], entry);
        assert.deepEqual(
          violations.map((v) => v.line),
          [],
          `${name}: ${pattern} — an occurrence is not one of the approved expressions (${entry.reason})`,
        );
        for (const anchor of entry.anchors) {
          const matching = (hits[pattern] || []).filter((occ) => anchoredAt(anchor, strip(text), occ.start));
          assert.equal(
            matching.length,
            1,
            `${name}: ${pattern} — an anchor matches ${matching.length} occurrence(s), exactly one expected (${entry.reason})`,
          );
        }
      } else {
        assert.equal(
          got,
          0,
          `${name}: ${pattern} at lines [${(hits[pattern] || []).map((h) => h.line).join(",")}] — outside the seam, not allow-listed`,
        );
      }
    }
    // An allow-list entry whose pattern is gone from the file fails the other direction.
    for (const entry of allowed) {
      assert.ok(
        PATTERNS.includes(entry.pattern),
        `${name}: the allow-list names an unknown pattern '${entry.pattern}'`,
      );
    }
  }
});

test("G2: a replacement of the table's export with another window access is a violation naming the table", () => {
  const text = readFileSync(resolve(STATIC_ROOT, "js/datapipelines-dashboard-table.js"), "utf8");
  const replaced = text.replace("window.DatapipelinesDashboardTable = api;", "window.requestAnimationFrame(function () {});");
  assert.notEqual(replaced, text, "the export was found and replaced exactly once");
  const hits = scan("datapipelines-dashboard-table.js", replaced);
  const entry = ALLOW["datapipelines-dashboard-table.js"].find((e) => e.pattern === "window.");
  const violations = anchorViolations("datapipelines-dashboard-table.js", replaced, hits["window."] || [], entry);
  assert.ok(violations.length >= 1, "the substituted export is flagged as an unapproved window access");
  assert.ok(violations.some((v) => strip(replaced).slice(v.start).startsWith("window.requestAnimationFrame")), "it names the substituted access");
});

test("G2: an added forbidden window access on the same line as an allowed export is a violation", () => {
  const text = readFileSync(resolve(STATIC_ROOT, "js/datapipelines-dashboard-table.js"), "utf8");
  const anchor = "window.DatapipelinesDashboardTable = api;";
  const added = text.replace(anchor, `${anchor} window.requestAnimationFrame(function () {});`);
  assert.notEqual(added, text, "the export was found and the access appended exactly once");
  const hits = scan("datapipelines-dashboard-table.js", added);
  const entry = ALLOW["datapipelines-dashboard-table.js"].find((e) => e.pattern === "window.");
  // The allowed export AND the forbidden access both count: three window accesses, one of them unapproved.
  assert.equal((hits["window."] || []).length, 3, "each individual access is counted, not one per line");
  const violations = anchorViolations("datapipelines-dashboard-table.js", added, hits["window."] || [], entry);
  assert.ok(violations.some((v) => strip(added).slice(v.start).startsWith("window.requestAnimationFrame")), "the same-line forbidden access is flagged");
  assert.equal(violations.length, 1, "only the added access is a violation, the export is still approved");
});

test("G2: a spaced fetch call is a violation (whitespace-insensitive matching)", () => {
  const text = readFileSync(resolve(STATIC_ROOT, "js/datapipelines-dashboard-kpi.js"), "utf8");
  const spaced = text.replace("api.register(window.DatapipelinesDashboard);", "api.register(window.DatapipelinesDashboard);\nfetch (\"x\");");
  const hits = scan("datapipelines-dashboard-kpi.js", spaced);
  assert.equal((hits["fetch("] || []).length, 1, "the spaced `fetch (` is recognized as a fetch access");
});

test("G2: a fetch call split across a line break is a violation", () => {
  const text = readFileSync(resolve(STATIC_ROOT, "js/datapipelines-dashboard-kpi.js"), "utf8");
  const split = text.replace("api.register(window.DatapipelinesDashboard);", "api.register(window.DatapipelinesDashboard);\nfetch\n(\"x\");");
  const hits = scan("datapipelines-dashboard-kpi.js", split);
  assert.equal((hits["fetch("] || []).length, 1, "a fetch split across a line break is recognized");
});

test("G2: forged host-seam markers in a non-runtime file grant no exemption", () => {
  const text = readFileSync(resolve(STATIC_ROOT, "js/datapipelines-dashboard-kpi.js"), "utf8");
  const forged = text.replace(
    "api.register(window.DatapipelinesDashboard);",
    "api.register(window.DatapipelinesDashboard);\n// host-seam:begin\nlocation.href = \"x\";\n// host-seam:end",
  );
  const hits = scan("datapipelines-dashboard-kpi.js", forged);
  assert.equal((hits["location."] || []).length, 1, "the forged seam markers do not hide the location access");
});
