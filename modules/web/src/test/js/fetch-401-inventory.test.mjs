// #1146 — the inventory guard (A.2 item 4): every script `fetch(` the page sends answers the
// question "has the session ended?" through session.js's one helper. For every file under
// static/js (`*.js` AND `*.mjs`; the vendored libraries live under static/vendor, outside it)
// the count of `DpSession.leaveIfSignedOut(` calls must be at least the count of `fetch(` call
// sites, unless the file is on the allowlist below with its reason. A new `fetch` without the
// helper is red here, by file name.

import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { fileURLToPath } from "node:url";
import path from "node:path";

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "../../main/resources/static/js");

/** Exactly two files send a `fetch` that is not answered by the helper — each for a stated reason. */
const ALLOWED = new Map([
  ["datapipelines-dashboard.js", "loaded by host pages, never navigates; #1148"],
  ["page-assets.mjs", "fetches only /js/ and /vendor/ sources admitted by assetPath; both are public paths"],
]);

/** Fewer files with a `fetch(` than this means the walk found the wrong tree. */
const FLOOR = 8;

function walk(dir) {
  return readdirSync(dir, { withFileTypes: true }).flatMap(entry => {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) return walk(full);
    return /\.m?js$/.test(entry.name) ? [full] : [];
  });
}

/** A call site: `fetch(` not preceded by an identifier character or a dot (so `prefetch(`, `x.fetch(` and `fetchImpl(` are not counted). */
const count = (text, pattern) => (text.match(pattern) || []).length;
const FETCH = /(?<![\w.$])fetch\(/g;
const HELPER = /DpSession\.leaveIfSignedOut\(/g;

test("every script fetch is answered by DpSession.leaveIfSignedOut, or allowlisted with its reason", () => {
  const rows = walk(root)
    .map(file => {
      const text = readFileSync(file, "utf8");
      return { file: path.relative(root, file), fetches: count(text, FETCH), helpers: count(text, HELPER) };
    })
    .filter(row => row.fetches > 0);
  for (const row of rows) console.log(`fetch-401 inventory: ${row.file} fetch=${row.fetches} helper=${row.helpers}`);
  console.log(`fetch-401 inventory: ${rows.reduce((n, row) => n + row.fetches, 0)} call sites in ${rows.length} files`);

  assert.ok(rows.length >= FLOOR, `only ${rows.length} files with a fetch( were found under ${root} (floor ${FLOOR})`);
  const missing = rows.filter(row => row.helpers < row.fetches && !ALLOWED.has(path.basename(row.file)));
  assert.deepEqual(missing.map(row => `${row.file}: ${row.fetches} fetch, ${row.helpers} helper calls`), []);
  for (const name of ALLOWED.keys()) {
    assert.ok(rows.some(row => path.basename(row.file) === name), `the allowlisted ${name} no longer sends a fetch; remove it from the list`);
  }
});
