// The host-seam guard (#1123, A.2 / REC §4.3 C2): the client library's 35 files reach `fetch`,
// `location`, `navigator`, `document.cookie`, `toLocale*`, `Intl`, `window.open`, storage, the
// clipboard, dialogs and a bare `document`/`window` ONLY inside the one seam section of the runtime.
// It builds the file list exactly as the page is served (the engine's LOAD-ORDER.txt, then the vendor
// manifest's runtime block), strips comments and string literals, and fails on any use outside the
// seam that its allow-list does not name — an entry whose use is gone fails too, so neither a miss nor
// a removed guard can pass. It fails when it scanned fewer than 35 files or found no seam section.

import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

import { ENGINE_DIR, STATIC_JS, engineFiles } from "./support/js-rendered.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const STATIC_ROOT = resolve(here, "../../main/resources/static");
const manifest = JSON.parse(readFileSync(join(STATIC_ROOT, "vendor/design-system/vendor-manifest.json"), "utf8"));

// The forbidden patterns, one per dependency class (A.2). The allow-list names a (file, pattern) pair
// with its exact count and reason; an additional access fails, and a removed one fails.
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

const ALLOW = {
  "datapipelines-dashboard.js": [
    { pattern: "window.", count: 1, reason: "the runtime export (A.2: keep the runtime export)" },
  ],
  "datapipelines-dashboard-table.js": [
    { pattern: "window.", count: 2, reason: "the module export assignment and its api.register (A.2)" },
  ],
  "datapipelines-dashboard-kpi.js": [
    { pattern: "window.", count: 2, reason: "the module export assignment and its api.register (A.2)" },
  ],
  "datapipelines-chart-interactions.js": [
    { pattern: "window.", count: 1, reason: "outside lane 1123" },
  ],
  "datapipelines-dashboard-chart.js": [
    { pattern: "window.", count: 2, reason: "outside lane 1123" },
  ],
};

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

function seamLines(text) {
  const lines = text.split("\n");
  let begin = -1;
  let end = -1;
  for (let i = 0; i < lines.length; i++) {
    if (lines[i].includes("// host-seam:begin")) begin = i;
    if (lines[i].includes("// host-seam:end")) end = i;
  }
  return { begin, end };
}

/** The (pattern, line) hits in one file's code, outside the seam (which only RT has). */
function scan(name, text) {
  const { begin, end } = seamLines(text);
  const insideSeam = (i) => begin !== -1 && end !== -1 && i >= begin && i <= end;
  const lines = strip(text).split("\n");
  const hits = {};
  for (let i = 0; i < lines.length; i++) {
    if (insideSeam(i)) continue;
    for (const pattern of PATTERNS) {
      if (lines[i].includes(pattern)) (hits[pattern] ||= []).push(i + 1);
    }
  }
  return hits;
}

test("the guard scans all 35 files and finds the seam section", () => {
  const { all } = files();
  assert.ok(all.length >= 35, `scanned ${all.length} files (floor 35)`);
  assert.equal(all.length, 35, "the library is the engine's 30 files plus the runtime's 5");
  const rt = readFileSync(resolve(STATIC_ROOT, "js/datapipelines-dashboard.js"), "utf8");
  const { begin, end } = seamLines(rt);
  assert.ok(begin !== -1 && end !== -1 && end > begin, "the runtime has a host-seam section");
});

test("every forbidden use outside the seam is allow-listed, with its exact count", () => {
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
      } else {
        assert.equal(
          got,
          0,
          `${name}: ${pattern} at lines [${(hits[pattern] || []).join(",")}] — outside the seam, not allow-listed`,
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
