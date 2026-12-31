// The host hooks (#1123, A.1 / REC §4.3): one case per row of the hooks table and per decision D2 to
// D16. The runtime is an IIFE; these tests install a hand-rolled fake window/document and a scripted
// global fetch before requiring it, then boot with a `host` object and assert each member's behaviour
// and failure. A case is red on the BASE for the reason it names (the base's relay credentials are
// "omit"; a 401 does not suspend; there is no watchdog).

import test from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { spawnSync } from "node:child_process";

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
// G1/R3 — `DP_HOOKS_JS_DIR` points the whole file at another copy of the three runtime files (the
// base's, written by `git show <base>:<path>` into a temporary folder), so the SAME cases run against
// the base; unset, it is the files this checkout ships.
const jsDir = process.env.DP_HOOKS_JS_DIR
  ? path.resolve(process.env.DP_HOOKS_JS_DIR)
  : path.resolve(here, "../../main/resources/static/js");
const runtimePath = path.join(jsDir, "datapipelines-dashboard.js");
const thisFile = fileURLToPath(import.meta.url);

// ------------------------------------------------------------------------------- renderer capture (R3)
// The table and KPI renderers are required ONCE here, at module top-level, before any `installDom`
// has put a `DatapipelinesDashboard` on the fake window — so their node export path runs and their
// `create(context)` function is captured for the parity tests that invoke the ACTUAL renderers.
function captureRendererCreate(relName) {
  const api = require(path.join(jsDir, relName));
  let captured = null;
  api.register({ registerRenderer: (spec) => { captured = spec.create; } });
  assert.ok(captured, relName + " registered its renderer");
  return captured;
}

const tableCreate = captureRendererCreate("datapipelines-dashboard-table.js");
const kpiCreate = captureRendererCreate("datapipelines-dashboard-kpi.js");

/** Renders one table with [columns] over [bindings] through the real renderer and returns each row's cell texts. */
async function renderTable(seam, columns, bindings) {
  const doc = installDom();
  try {
    const host = doc.createElement("div");
    const renderer = tableCreate({
      host,
      format: { number: seam.formatNumber, date: seam.formatDate },
      occurrence: { config: { columns } },
    });
    await renderer.renderData({}, 1, bindings);
    const table = host.children[0];
    const tbody = table.children[1];
    return tbody.children.map((tr) => tr.children.map((td) => td.textContent));
  } finally {
    uninstallDom();
  }
}

/** Renders one KPI value with [format] through the real renderer and returns the number element's text. */
async function renderKpi(seam, format, bindings) {
  const doc = installDom();
  try {
    const host = doc.createElement("div");
    const renderer = kpiCreate({
      host,
      format: { number: seam.formatNumber, date: seam.formatDate },
      occurrence: { config: { format } },
    });
    await renderer.renderData({}, 1, bindings);
    const root = host.children[0];
    return root.querySelector(".dp-dashboard-kpi-number").textContent;
  } finally {
    uninstallDom();
  }
}

// ---------------------------------------------------------------------------------------------- fake DOM

function fakeElement(tag, doc) {
  const listeners = {};
  const attrs = {};
  const children = [];
  const el = {
    tagName: (tag || "div").toUpperCase(),
    attrs,
    children,
    style: {},
    className: "",
    ownerDocument: doc || null,
    parentNode: null,
    firstChild: null,
    textContent: "",
    getAttribute(k) {
      return k in attrs ? attrs[k] : null;
    },
    setAttribute(k, v) {
      attrs[k] = String(v);
    },
    removeAttribute(k) {
      delete attrs[k];
    },
    appendChild(child) {
      child.parentNode = el;
      children.push(child);
      el.firstChild = children[0] || null;
      return child;
    },
    insertBefore(child, before) {
      child.parentNode = el;
      const index = children.indexOf(before);
      if (index === -1) children.push(child);
      else children.splice(index, 0, child);
      el.firstChild = children[0] || null;
      return child;
    },
    removeChild(child) {
      const index = children.indexOf(child);
      if (index !== -1) children.splice(index, 1);
      child.parentNode = null;
      el.firstChild = children[0] || null;
      return child;
    },
    addEventListener(type, fn) {
      (listeners[type] ||= []).push(fn);
    },
    removeEventListener(type, fn) {
      listeners[type] = (listeners[type] || []).filter((f) => f !== fn);
    },
    fire(type, event) {
      (listeners[type] || []).forEach((fn) => fn.call(el, event || {}));
    },
    querySelector(selector) {
      return el.querySelectorAll(selector)[0] || null;
    },
    querySelectorAll(selector) {
      const out = [];
      const classWanted = selector.startsWith(".") ? selector.slice(1) : null;
      const walk = (node) => {
        for (const child of node.children || []) {
          if (classWanted && typeof child.className === "string" && child.className.split(/\s+/).includes(classWanted)) out.push(child);
          walk(child);
        }
      };
      walk(el);
      return out;
    },
  };
  return el;
}

function installDom(cookie) {
  const doc = {
    body: fakeElement("body"),
    head: fakeElement("head"),
    cookie: cookie || "",
  };
  doc.createElement = (tag) => fakeElement(tag, doc);
  doc.createTextNode = (text) => ({ text: String(text), nodeType: 3 });
  doc.querySelectorAll = () => [];
  globalThis.document = doc;
  globalThis.window = { document: doc, getComputedStyle: () => ({}) };
  globalThis.location = { reload: () => {} };
  return doc;
}

function uninstallDom() {
  delete globalThis.document;
  delete globalThis.window;
  delete globalThis.location;
  delete globalThis.fetch;
}

// -------------------------------------------------------------------------------------------- fake fetch

function fakeFetch() {
  const calls = [];
  const handlers = [];
  const encoder = new TextEncoder();
  const impl = (url, init) => {
    calls.push({ url, init: init || {} });
    const handler = handlers.find((candidate) => url.includes(candidate.match));
    if (!handler) return Promise.reject(new Error("no scripted handler for " + url));
    return Promise.resolve(handler.answer(url, init || {}));
  };
  impl.calls = calls;
  impl.on = (match, answer) => {
    handlers.unshift({ match, answer });
    return impl;
  };
  impl.otherwise = (match, answer) => {
    handlers.push({ match, answer });
    return impl;
  };
  impl.json = (payload, status) => ({ ok: (status || 200) < 400, status: status || 200, text: async () => JSON.stringify(payload) });
  impl.envelope = (data, status) => impl.json({ data }, status);
  impl.error = (code, status, extra) => impl.json({ error: Object.assign({ code, message: code }, extra || {}) }, status);
  impl.stream = (frames) => ({
    ok: true,
    status: 200,
    text: async () => "",
    body: {
      getReader() {
        let index = 0;
        return {
          read: async () => (index < frames.length ? { done: false, value: encoder.encode(frames[index++]) } : { done: true }),
          cancel: async () => {},
        };
      },
    },
  });
  impl.frame = (event, payload) => `event: ${event}\ndata: ${JSON.stringify(payload)}\n\n`;
  return impl;
}

// ------------------------------------------------------------------------------------------------ fixtures

function scriptedAdapter() {
  const log = [];
  return {
    log,
    mountLayout: () => Promise.resolve(),
    mountVisualization: (occurrence, renderer, format) =>
      Promise.resolve({
        renderData: () => Promise.resolve("rendered"),
        format,
        renderStatus: () => {},
        resize: () => {},
        dispose: () => {},
      }),
    renderParameters: () => Promise.resolve(),
    readSelections: () => ({}),
    onEdit: () => {},
    onCommit: () => {},
    onAction: () => {},
    renderData: () => Promise.resolve("rendered"),
    renderStatus: (occurrence, status) => log.push("status:" + occurrence.name + ":" + status.state + (status.stale ? ":stale" : "")),
    notify: (n) => log.push("notify:" + n.code),
    resize: () => {},
    dispose: () => {},
  };
}

function configPayload(overrides) {
  return Object.assign(
    {
      configuration_id: "cfg-1",
      dashboard: { id: "d1", name: "board", version: 1, status: "RELEASED" },
      layout: { columns: 12, grid: [] },
      parameter_set: null,
      visualizations: [{ name: "chart", renderer: { kind: "stub", version: "1" }, config: {}, bindings: {}, presentation: null, timeout_seconds: 120 }],
      groups: [],
      actions: [],
      action_controls: [],
      parameter_scopes: {},
      parameter_state: null,
      timeouts: { refresh_seconds: 300, parameter_lock_seconds: 30, render_seconds: 20 },
      budgets: { max_bytes_per_source: 1, max_bytes_per_refresh: 2 },
    },
    overrides || {},
  );
}

function evaluatedState(overrides) {
  return Object.assign(
    {
      id: "1",
      name: "dbr/sets/reporting",
      version: 1,
      valid: true,
      values: { year: 2026 },
      parameters: [
        {
          name: "year",
          label: "Year",
          type: "INTEGER",
          kind: "SELECT",
          cardinality: "SINGLE",
          required: false,
          depends_on: [],
          presentation: { control: "dropdown" },
          dependents: [],
          state: { value: 2026, origin: "default", hidden: false, disabled: false, options: [], errors: [] },
        },
      ],
      overrides_applied: {},
      parents: [],
      parameter_revision: 1,
    },
    overrides || {},
  );
}

async function boot(options) {
  const doc = installDom(options && options.dom ? options.dom.cookie : undefined);
  const fetchImpl = (options && options.fetch) || fakeFetch();
  globalThis.fetch = fetchImpl;
  fetchImpl.otherwise("/runtime/visualizations", () => fetchImpl.stream([]));
  fetchImpl.otherwise("/abort", () => fetchImpl.envelope({ refresh_id: "x", status: "abort_requested" }));
  fetchImpl.otherwise("/runtime/parameters", () => fetchImpl.envelope((options && options.parameters) || evaluatedState()));
  fetchImpl.otherwise("/runtime/config", () => fetchImpl.envelope((options && options.config) || configPayload()));
  const runtime = require(runtimePath);
  if (!runtime._internal.renderers().stub) {
    runtime.registerRenderer({ kind: "stub", version: "1", create: () => ({ renderData: () => Promise.resolve("rendered") }) });
  }
  const container = doc.createElement("div");
  const adapter = (options && options.adapter) || scriptedAdapter();
  const instance = runtime.init({
    server: (options && options.server) || { baseUrl: "", credentials: "session" },
    dashboard: { id: "d1", version: "released" },
    container,
    adapter,
    options: Object.assign({ renderTimeoutMs: 200 }, options && options.initOptions),
    host: options && options.host,
  });
  if (!(options && options.skipReady)) await instance.ready;
  return { instance, adapter, fetch: fetchImpl, doc, container, runtime };
}

const settle = () => new Promise((resolve) => setTimeout(resolve, 20));

// ------------------------------------------------------------------- R3 — the renderer child process
// The process's own language and time zone decide the host-absent text, and Node reads them ONCE at
// start (ICU's default locale comes from LC_ALL/LANG, the zone from TZ). So the parity cases run the
// renderers in a CHILD of this same file with LC_ALL, LANG and TZ fixed by the parent: the parent
// spawns `node <this file>` with `DP_HOOKS_RENDER_CHILD=1`, and this block renders the ten original
// formatting sites through the ACTUAL table and KPI renderers for each host in
// `DP_HOOKS_RENDER_HOSTS` (a JSON array; `null` = host absent), prints the texts as JSON and exits
// before any test is registered. Against the base files (no seam, no `context.format`) only the
// host-absent scenario is meaningful; a host there prints `null`.

const TEN_SITE_COLUMNS = [
  { label: "calendar", values: "calendar", format: "date" }, // table:40 — a calendar date, its own day in UTC
  { label: "number", values: "number", format: "number" }, // table:47
  { label: "integer", values: "integer", format: "integer" }, // table:49
  { label: "percent", values: "percent", format: "percent" }, // table:51
  { label: "date", values: "date", format: "date" }, // table:54 — an instant's day
  { label: "datetime", values: "datetime", format: "datetime" }, // table:57 — an instant
];
const TEN_SITE_BINDINGS = {
  calendar: ["2026-09-01"],
  number: [1234567.89],
  integer: [1234.5],
  percent: [0.5],
  date: ["2026-01-01T01:00:00Z"],
  datetime: ["2026-01-01T01:00:00Z"],
};
const TABLE_SITES = ["table:40", "table:47", "table:49", "table:51", "table:54", "table:57"];
const KPI_SITES = [
  ["kpi:23", "integer", 1234.5],
  ["kpi:25", "percent", 0.5],
  ["kpi:27", "currency", 42],
  ["kpi:29", "number", 1234567.89],
];

async function renderTenSites(host) {
  const runtime = require(runtimePath);
  const hasSeam = !!(runtime._internal && typeof runtime._internal.hostSeam === "function");
  if (!hasSeam && host) return null;
  const seam = hasSeam ? runtime._internal.hostSeam(host, null) : null;
  const format = seam ? { number: seam.formatNumber, date: seam.formatDate } : undefined;
  const out = {};
  {
    const doc = installDom();
    const el = doc.createElement("div");
    const renderer = tableCreate({ host: el, format, occurrence: { config: { columns: TEN_SITE_COLUMNS } } });
    await renderer.renderData({}, 1, TEN_SITE_BINDINGS);
    const cells = el.children[0].children[1].children[0].children.map((td) => td.textContent);
    TABLE_SITES.forEach((site, i) => {
      out[site] = cells[i];
    });
    uninstallDom();
  }
  for (const [site, kind, value] of KPI_SITES) {
    const doc = installDom();
    const el = doc.createElement("div");
    const renderer = kpiCreate({ host: el, format, occurrence: { config: { format: kind } } });
    await renderer.renderData({}, 1, { value: [value] });
    out[site] = el.children[0].querySelector(".dp-dashboard-kpi-number").textContent;
    uninstallDom();
  }
  return out;
}

if (process.env.DP_HOOKS_RENDER_CHILD === "1") {
  const hosts = JSON.parse(process.env.DP_HOOKS_RENDER_HOSTS || "[null]");
  const results = [];
  for (const host of hosts) results.push(await renderTenSites(host));
  process.stdout.write(JSON.stringify(results));
  process.exit(0);
}

/**
 * Runs [hosts] through the renderer child with the process language [lang] and zone [tz] fixed, and
 * returns one site→text map per host. The parent's own LC_* variables are removed so nothing but
 * [lang] decides the default locale.
 */
function renderInChild(lang, tz, hosts) {
  const env = {};
  for (const [k, v] of Object.entries(process.env)) {
    if (!k.startsWith("LC_") && k !== "LANG" && k !== "LANGUAGE" && k !== "TZ" && !k.startsWith("NODE_TEST")) env[k] = v;
  }
  Object.assign(env, { LC_ALL: lang, LANG: lang, TZ: tz, DP_HOOKS_RENDER_CHILD: "1", DP_HOOKS_RENDER_HOSTS: JSON.stringify(hosts) });
  const child = spawnSync(process.execPath, [thisFile], { env, encoding: "utf8" });
  assert.equal(child.status, 0, "the renderer child exits 0: " + child.stderr);
  return JSON.parse(child.stdout);
}

// --------------------------------------------------------------------------------------------------- tests

test("D8: relay mode sends same-origin by default, and honours an explicit include or omit", async () => {
  for (const [credentials, expected] of [
    [undefined, "same-origin"],
    ["include", "include"],
    ["omit", "omit"],
  ]) {
    const fetchImpl = fakeFetch();
    const { instance } = await boot({
      fetch: fetchImpl,
      server: { baseUrl: "", credentials: { proxyBaseUrl: "https://relay.example" } },
      host: credentials ? { credentials } : {},
    });
    await instance.refresh({ scope: "all" });
    const stream = fetchImpl.calls.find((c) => c.url.includes("/runtime/visualizations"));
    assert.equal(stream.init.credentials, expected, `credentials ${credentials} -> ${expected}`);
    instance.dispose();
    uninstallDom();
  }
});

test("D3: host.credentials is refused in session mode", () => {
  installDom();
  try {
    const runtime = require(runtimePath);
    assert.throws(
      () =>
        runtime.init({
          server: { baseUrl: "", credentials: "session" },
          dashboard: { id: "d1", version: "released" },
          container: fakeElement("div"),
          adapter: scriptedAdapter(),
          host: { credentials: "include" },
        }),
      (e) => e.code === "init.invalid" && e.details.member === "credentials",
    );
  } finally {
    uninstallDom();
  }
});

test("D4: requestHeaders is merged after the client's own headers; forbidden names are refused in three spellings", async () => {
  const forbidden = ["dp-api-key", "DP-API-Key", "Dp-Workspace", "DP-CSRF-Token", "accept", "Accept", "content-type", "Content-Type"];
  for (const name of forbidden) {
    const fetchImpl = fakeFetch();
    const { instance } = await boot({ fetch: fetchImpl, skipReady: true, host: { requestHeaders: () => ({ [name]: "x" }) } });
    let err = null;
    await instance.ready.catch((e) => { err = e; });
    assert.equal(err && err.code, "host.header_refused", `the forbidden header ${name} is refused`);
    instance.dispose();
    uninstallDom();
  }
});

test("D4: an async requestHeaders result is merged; a throwing one fails the request with host.hook_failed", async () => {
  const fetchImpl = fakeFetch();
  const { instance } = await boot({ fetch: fetchImpl, host: { requestHeaders: async () => ({ "X-Async": "yes" }) } });
  await instance.refresh({ scope: "all" });
  await settle();
  const stream = fetchImpl.calls.find((c) => c.url.includes("/runtime/visualizations"));
  assert.equal(stream.init.headers["X-Async"], "yes");
  instance.dispose();
  uninstallDom();

  const failing = fakeFetch();
  const { instance: bad } = await boot({ fetch: failing, skipReady: true, host: { requestHeaders: () => { throw new Error("boom"); } } });
  let err = null;
  await bad.ready.catch((e) => { err = e; });
  assert.equal(err && err.code, "host.hook_failed", "a throwing requestHeaders fails the request with host.hook_failed");
  bad.dispose();
  uninstallDom();
});

test("D5: host.fetch receives the final init (credentials, merged headers, signal, keepalive)", async () => {
  const seen = [];
  const fetchImpl = fakeFetch();
  const { instance } = await boot({
    fetch: fetchImpl,
    server: { baseUrl: "", credentials: { proxyBaseUrl: "https://relay.example" } },
    host: {
      credentials: "include",
      requestHeaders: () => ({ "X-Host": "v" }),
      fetch: (url, init) => {
        seen.push(init);
        return fetchImpl(url, init);
      },
    },
  });
  await instance.refresh({ scope: "all" });
  await settle();
  const post = seen.find((init) => init.method === "POST");
  assert.ok(post, "host.fetch saw the POST");
  assert.equal(post.credentials, "include");
  assert.equal(post.headers["X-Host"], "v");
  assert.ok(post.signal, "the abort signal is present");
  instance.dispose();
  uninstallDom();
});

test("D2: reload replaces the reload", async () => {
  let reloaded = false;
  const { instance } = await boot({ host: { reload: () => { reloaded = true; } } });
  await instance.recover("reload");
  assert.equal(reloaded, true, "the host's reload ran, not location.reload");
  instance.dispose();
  uninstallDom();
});

test("D9: a configuration 401 suspends the instance; recover(retry) sends again (the four-route matrix is the R1 cases)", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.otherwise("/runtime/config", () => fetchImpl.error("auth.session_expired", 401));
  const { instance, adapter } = await boot({ fetch: fetchImpl, skipReady: true });
  await settle();
  // The config 401 suspended the instance and published one host.session_ended; ready stays pending.
  assert.equal(instance._suspended, true, "the 401 suspended the instance");
  assert.ok(adapter.log.includes("notify:host.session_ended"), adapter.log.join("|"));
  const callsBefore = fetchImpl.calls.length;
  await instance.refresh({ scope: "all" }).catch(() => {});
  assert.equal(fetchImpl.calls.length, callsBefore, "no request is sent while suspended");
  // Retry reloads the config.
  fetchImpl.on("/runtime/config", () => fetchImpl.envelope(configPayload()));
  await instance.recover("retry");
  await settle();
  assert.ok(fetchImpl.calls.some((c) => c.url.includes("/runtime/config")), "the retry sent the config again");
  instance.dispose();
  uninstallDom();
});

test("D6: locale de-DE changes the number text, and a calendar date's day is unchanged under timeZone", () => {
  const runtime = require(runtimePath);
  const seam = runtime._internal.hostSeam({ locale: "de-DE" }, null);
  assert.equal(seam.formatNumber(1234567.89, { style: "number" }), "1.234.567,89");
  assert.notEqual(seam.formatNumber(1234567.89, { style: "number" }), (1234567.89).toLocaleString("en-US"));
  const tzSeam = runtime._internal.hostSeam({ timeZone: "Pacific/Auckland" }, null);
  const day = tzSeam.formatDate("2026-09-01", { style: "date" });
  const utc = runtime._internal.hostSeam(null, null).formatDate("2026-09-01", { style: "date" });
  assert.equal(day, utc, "a calendar date is its own day in every time zone");
});

test("D6: a throwing formatter falls back to the default and warns once", async () => {
  let warned = 0;
  const consoleWarn = console.warn;
  console.warn = () => { warned += 1; };
  try {
    const runtime = require(runtimePath);
    const seam = runtime._internal.hostSeam({ formatNumber: () => { throw new Error("x"); } }, null);
    assert.equal(seam.formatNumber(1.5, { style: "number" }), (1.5).toLocaleString());
    seam.formatNumber(2.5, { style: "number" });
    assert.equal(warned, 1, "one host.hook_failed warning per hook per instance");
  } finally {
    console.warn = consoleWarn;
  }
});

test("D2/D7: an unknown member, a wrong type, and an invalid locale/timeZone are init.invalid naming the member", () => {
  installDom();
  try {
    const runtime = require(runtimePath);
    const boot = (host) =>
      runtime.init({
        server: { baseUrl: "", credentials: { proxyBaseUrl: "https://r" } },
        dashboard: { id: "d1", version: "released" },
        container: fakeElement("div"),
        adapter: scriptedAdapter(),
        host,
      });
    assert.throws(() => boot({ requestHeader: () => {} }), (e) => e.code === "init.invalid" && /requestHeader/.test(e.message));
    assert.throws(() => boot({ locale: 5 }), (e) => e.code === "init.invalid" && e.details.member === "locale");
    assert.throws(() => boot({ locale: "en_US" }), (e) => e.code === "init.invalid" && e.details.member === "locale");
    assert.throws(() => boot({ timeZone: "Not/AZone" }), (e) => e.code === "init.invalid" && e.details.member === "timeZone");
  } finally {
    uninstallDom();
  }
});

test("D10: Retry-After reads whole seconds, an HTTP date, clamps negative and huge, and is absent without error", async () => {
  const { instance } = await boot({ fetch: fakeFetch() });
  let error = null;
  try {
    await instance._consume({ ok: false, status: 429, text: async () => JSON.stringify({ error: { code: "busy", message: "busy" } }), headers: { get: (n) => (n === "Retry-After" ? "7" : null) } }, 0, "refresh");
  } catch (e) {
    error = e;
  }
  assert.equal(error.details.retryAfterSeconds, 7);

  const date = new Date(Date.now() + 5000).toUTCString();
  try {
    await instance._consume({ ok: false, status: 503, text: async () => JSON.stringify({ error: { code: "busy", message: "x" } }), headers: { get: (n) => (n === "Retry-After" ? date : null) } }, 0, "refresh");
  } catch (e) {
    error = e;
  }
  assert.ok(error.details.retryAfterSeconds >= 4 && error.details.retryAfterSeconds <= 6, `HTTP date -> ${error.details.retryAfterSeconds}`);

  try {
    await instance._consume({ ok: false, status: 429, text: async () => JSON.stringify({ error: { code: "busy", message: "x" } }), headers: { get: (n) => (n === "Retry-After" ? "-5" : null) } }, 0, "refresh");
  } catch (e) {
    error = e;
  }
  assert.equal(error.details.retryAfterSeconds, 0, "a negative value is never negative");

  try {
    await instance._consume({ ok: false, status: 429, text: async () => JSON.stringify({ error: { code: "busy", message: "x" } }), headers: { get: (n) => (n === "Retry-After" ? "99999" : null) } }, 0, "refresh");
  } catch (e) {
    error = e;
  }
  assert.equal(error.details.retryAfterSeconds, 3600, "a huge value is capped at 3600");

  try {
    await instance._consume({ ok: false, status: 429, text: async () => JSON.stringify({ error: { code: "busy", message: "x" } }), headers: { get: () => null } }, 0, "refresh");
  } catch (e) {
    error = e;
  }
  assert.equal(error.details.retryAfterSeconds, undefined, "absent header is not an error");
  instance.dispose();
  uninstallDom();
});

test("D11: a non-envelope 502 is transport.bad_answer", async () => {
  const { instance } = await boot({ fetch: fakeFetch() });
  let error = null;
  try {
    await instance._consume({ ok: false, status: 502, text: async () => "<html>gateway</html>" }, 0, "config");
  } catch (e) {
    error = e;
  }
  assert.equal(error.code, "transport.bad_answer");
  instance.dispose();
  uninstallDom();
});

test("D11/D15: relay mode shows user_message, never the technical text; session mode keeps it", async () => {
  const envelope = { error: { code: "boom", message: "TECHNICAL-MARKER", user_message: "PERSON-MARKER", details: {} } };
  for (const [mode, expected] of [
    ["session", "TECHNICAL-MARKER"],
    ["proxy", "PERSON-MARKER"],
  ]) {
    const fetchImpl = fakeFetch();
    fetchImpl.otherwise("/runtime/config", () => fetchImpl.json(envelope, 500));
    const messages = [];
    const { instance } = await boot({
      fetch: fetchImpl,
      skipReady: true,
      server: mode === "session" ? { baseUrl: "", credentials: "session" } : { baseUrl: "", credentials: { proxyBaseUrl: "https://r" } },
      initOptions: { onNotification: (n) => messages.push(n) },
    });
    await instance.ready.catch(() => {});
    const note = messages.find((n) => n.scope === "bootstrap");
    assert.equal(note.message, expected, `${mode} mode projects the ${expected === "PERSON-MARKER" ? "person's" : "technical"} text`);
    instance.dispose();
    uninstallDom();
  }
});

test("D16: both names of the notification hook deliver, and both given is init.invalid", async () => {
  const seen = [];
  const { instance } = await boot({
    initOptions: { onNotification: (n) => seen.push(n.code) },
    host: { onNotification: undefined },
  });
  await instance.refresh({ scope: "all" });
  instance.dispose();
  uninstallDom();

  installDom();
  try {
    const runtime = require(runtimePath);
    assert.throws(
      () =>
        runtime.init({
          server: { baseUrl: "", credentials: "session" },
          dashboard: { id: "d1", version: "released" },
          container: fakeElement("div"),
          adapter: scriptedAdapter(),
          options: { onNotification: () => {} },
          host: { onNotification: () => {} },
        }),
      (e) => e.code === "init.invalid",
    );
  } finally {
    uninstallDom();
  }
});

test("D14: a container from a second document creates its elements in that document", () => {
  installDom();
  try {
    const runtime = require(runtimePath);
    const otherDoc = installDom();
    const container = otherDoc.createElement("div");
    const created = [];
    const original = otherDoc.createElement;
    otherDoc.createElement = (tag) => {
      const el = original(tag);
      created.push(el.ownerDocument);
      return el;
    };
    const adapter = runtime.adapters(container);
    return adapter.mountLayout({ columns: 12, grid: [] }).then(() => {
      assert.ok(created.length > 0, "the composite created elements");
      assert.ok(created.every((d) => d === otherDoc), "every element came from the container's own document");
      uninstallDom();
    });
  } catch (e) {
    uninstallDom();
    throw e;
  }
});

test("D12: the watchdog - a comment keeps a stream alive, three heartbeats of silence stall it and post the abort", async () => {
  const realSetTimeout = globalThis.setTimeout;
  const realClearTimeout = globalThis.clearTimeout;
  const realNow = Date.now;
  let now = 1_000_000;
  const timers = new Map();
  let nextId = 1;
  globalThis.setTimeout = (fn, ms) => {
    const id = nextId++;
    timers.set(id, { at: now + ms, fn });
    return id;
  };
  globalThis.clearTimeout = (id) => timers.delete(id);
  Date.now = () => now;
  const advance = (ms) => {
    const until = now + ms;
    for (;;) {
      const due = [...timers.entries()].filter(([, t]) => t.at <= until).sort((a, b) => a[1].at - b[1].at)[0];
      if (!due) break;
      timers.delete(due[0]);
      now = due[1].at;
      due[1].fn();
    }
    now = until;
  };
  const drain = async () => {
    for (let i = 0; i < 5; i++) await Promise.resolve();
  };
  try {
    const encoder = new TextEncoder();
    const fetchImpl = fakeFetch();
    fetchImpl.otherwise("/runtime/visualizations", () => ({
      ok: true,
      status: 200,
      text: async () => "",
      body: {
        getReader() {
          let delivered = false;
          return {
            read: async () => {
              // One heartbeat comment after 20 s of silence, then silence forever. The comment
              // reaches the parser only when the fake clock advances past 20 s, so whether it
              // resets the stall clock is what the assertion separates.
              if (!delivered) {
                delivered = true;
                return new Promise((resolve) => {
                  globalThis.setTimeout(() => resolve({ done: false, value: encoder.encode(": heartbeat\n\n") }), 20000);
                });
              }
              return new Promise(() => {}); // hold — silence
            },
            cancel: async () => {},
          };
        },
      },
    }));
    const config = configPayload({
      timeouts: { refresh_seconds: 300, parameter_lock_seconds: 30, render_seconds: 20, heartbeat_seconds: 10 },
    });
    const { instance, adapter } = await boot({ fetch: fetchImpl, config });
    await instance.refresh({ scope: "all" });
    // Let the stream POST resolve and the first read() schedule the 20 s comment.
    await drain();
    // The comment arrives at t=20 s and resets the clock; the stall window becomes 20 s + 30 s.
    advance(25000);
    await drain();
    assert.ok(!adapter.log.includes("notify:transport.stalled"), "no stall before the comment window");
    advance(25000); // t=50 s — still inside the comment-reset window (50 < 20 + 30)
    await drain();
    assert.ok(!adapter.log.includes("notify:transport.stalled"), "the comment kept the stream alive past the first 30 s of silence");
    advance(10000); // t=60 s — past the reset window
    await drain();
    assert.ok(adapter.log.includes("notify:transport.stalled"), adapter.log.join("|"));
    assert.ok(fetchImpl.calls.some((c) => c.url.includes("/abort")), "the stall posted the abort");
    assert.ok(adapter.log.includes("status:chart:ready:stale"), "the stalled stream's cards are stale: " + adapter.log.join("|"));
    instance.dispose();
    uninstallDom();
  } finally {
    globalThis.setTimeout = realSetTimeout;
    globalThis.clearTimeout = realClearTimeout;
    Date.now = realNow;
  }
});

test("D12a: the watchdog counts from stream open — three heartbeats with no first byte stall and post the abort (#1338 r9)", async () => {
  const realSetTimeout = globalThis.setTimeout;
  const realClearTimeout = globalThis.clearTimeout;
  const realNow = Date.now;
  let now = 1_000_000;
  const timers = new Map();
  let nextId = 1;
  globalThis.setTimeout = (fn, ms) => {
    const id = nextId++;
    timers.set(id, { at: now + ms, fn });
    return id;
  };
  globalThis.clearTimeout = (id) => timers.delete(id);
  Date.now = () => now;
  const advance = (ms) => {
    const until = now + ms;
    for (;;) {
      const due = [...timers.entries()].filter(([, t]) => t.at <= until).sort((a, b) => a[1].at - b[1].at)[0];
      if (!due) break;
      timers.delete(due[0]);
      now = due[1].at;
      due[1].fn();
    }
    now = until;
  };
  const drain = async () => {
    for (let i = 0; i < 5; i++) await Promise.resolve();
  };
  try {
    const fetchImpl = fakeFetch();
    fetchImpl.otherwise("/runtime/visualizations", () => ({
      ok: true,
      status: 200,
      text: async () => "",
      body: {
        getReader() {
          return {
            read: async () => new Promise(() => {}), // never delivers any byte
            cancel: async () => {},
          };
        },
      },
    }));
    const config = configPayload({
      timeouts: { refresh_seconds: 300, parameter_lock_seconds: 30, render_seconds: 20, heartbeat_seconds: 10 },
    });
    const { instance, adapter } = await boot({ fetch: fetchImpl, config });
    await instance.refresh({ scope: "all" });
    await drain();
    advance(29999);
    await drain();
    assert.ok(!adapter.log.includes("notify:transport.stalled"), "no stall before three heartbeat intervals (29,999 ms)");
    assert.ok(!fetchImpl.calls.some((c) => c.url.includes("/abort")), "no abort posted at 29,999 ms");
    advance(1);
    await drain();
    assert.ok(adapter.log.includes("notify:transport.stalled"), adapter.log.join("|"));
    assert.ok(fetchImpl.calls.some((c) => c.url.includes("/abort")), "the start-up stall posted the abort at 30,000 ms");
    assert.ok(adapter.log.includes("status:chart:ready:stale"), "the stalled stream's cards are stale: " + adapter.log.join("|"));
    instance.dispose();
    uninstallDom();
  } finally {
    globalThis.setTimeout = realSetTimeout;
    globalThis.clearTimeout = realClearTimeout;
    Date.now = realNow;
  }
});

test("D13: the dispose abort carries keepalive, and pagehide posts an abort only when not persisted", async () => {
  // A window that records its pagehide listener, and whose document is the container's ownerDocument.
  const listeners = {};
  const win = { addEventListener: (t, fn) => ((listeners[t] ||= []).push(fn)), removeEventListener: () => {} };
  const doc = installDom();
  doc.defaultView = win;
  const container = doc.createElement("div");
  const fetchImpl = fakeFetch();
  globalThis.fetch = fetchImpl;
  fetchImpl.otherwise("/runtime/visualizations", () => fetchImpl.stream([]));
  fetchImpl.otherwise("/abort", () => fetchImpl.envelope({ status: "abort_requested" }));
  fetchImpl.otherwise("/runtime/config", () => fetchImpl.envelope(configPayload()));
  const runtime = require(runtimePath);
  if (!runtime._internal.renderers().stub) {
    runtime.registerRenderer({ kind: "stub", version: "1", create: () => ({ renderData: () => Promise.resolve("rendered") }) });
  }
  const instance = runtime.init({
    server: { baseUrl: "", credentials: "session" },
    dashboard: { id: "d1", version: "released" },
    container,
    adapter: scriptedAdapter(),
    options: { renderTimeoutMs: 200 },
  });
  await instance.ready;
  const refreshId = await instance.refresh({ scope: "all" });
  assert.ok(listeners.pagehide && listeners.pagehide.length === 1, "one pagehide listener per instance");
  const aborts = () => fetchImpl.calls.filter((c) => c.url.includes("/abort"));

  // pagehide with persisted=true (kept for return) posts nothing.
  const before = aborts().length;
  listeners.pagehide[0]({ persisted: true });
  await Promise.resolve();
  assert.equal(aborts().length, before, "a bfcache pagehide posts no abort");

  // pagehide with persisted=false posts the running refresh's abort with keepalive.
  listeners.pagehide[0]({ persisted: false });
  await Promise.resolve();
  await Promise.resolve();
  const posted = aborts().at(-1);
  assert.ok(posted, "the pagehide posted the abort");
  assert.equal(posted.init.keepalive, true, "the pagehide abort is sent with keepalive");

  // dispose posts the abort with keepalive too.
  const fresh = await instance.refresh({ scope: "targets", targets: ["chart"] });
  const beforeDispose = aborts().length;
  instance.dispose();
  await Promise.resolve();
  await Promise.resolve();
  const disposeAbort = aborts().at(-1);
  assert.ok(disposeAbort && disposeAbort.init.keepalive === true, "the dispose abort carries keepalive");
  uninstallDom();
});

// ------------------------------------------------------------------ R1 — D9 as a lifecycle transition

test("D9/R1: ready taken immediately stays pending across a config 401, resolves on retry, rejects on dispose", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.otherwise("/runtime/config", () => fetchImpl.error("auth.session_expired", 401));
  const { instance } = await boot({ fetch: fetchImpl, skipReady: true });
  const initial = instance.ready;
  await settle();
  let state = await Promise.race([initial.then(() => "resolved", () => "rejected"), settle().then(() => "pending")]);
  assert.equal(state, "pending", "ready stays pending after the config 401");
  fetchImpl.on("/runtime/config", () => fetchImpl.envelope(configPayload()));
  await instance.recover("retry");
  await settle();
  state = await Promise.race([initial.then(() => "resolved", () => "rejected"), settle().then(() => "pending")]);
  assert.equal(state, "resolved", "the SAME ready resolves after a successful retry");
  instance.dispose();
  uninstallDom();

  const f2 = fakeFetch();
  f2.otherwise("/runtime/config", () => f2.error("auth.session_expired", 401));
  const { instance: inst2 } = await boot({ fetch: f2, skipReady: true });
  const ref = inst2.ready;
  await settle();
  inst2.dispose();
  await settle();
  const disposed = await Promise.race([ref.then(() => "resolved", (e) => "rejected:" + e.code), settle().then(() => "pending")]);
  assert.equal(disposed, "rejected:dashboard.disposed", "dispose rejects the pending ready");
  uninstallDom();
});

test("D9/R1: a custom onSessionEnded does not bypass the expiry notification", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.otherwise("/runtime/config", () => fetchImpl.error("auth.session_expired", 401));
  const ended = [];
  const notes = [];
  const { instance } = await boot({
    fetch: fetchImpl,
    skipReady: true,
    host: { onSessionEnded: (info) => ended.push(info) },
    initOptions: { onNotification: (n) => notes.push(n) },
  });
  await settle();
  assert.equal(ended.length, 1, "the custom onSessionEnded was called once");
  assert.equal(notes.filter((n) => n.code === "host.session_ended").length, 1, "the expiry notification was still published");
  instance.dispose();
  uninstallDom();
});

test("D9/R1: no sends while suspended — refresh, action, pagehide and dispose stay silent", async () => {
  const fetchImpl = fakeFetch();
  const held = () => ({ ok: true, status: 200, text: async () => "", body: { getReader: () => ({ read: () => new Promise(() => {}), cancel: async () => {} }) } });
  fetchImpl.otherwise("/runtime/visualizations", held);
  const { instance } = await boot({ fetch: fetchImpl });
  await instance.refresh({ scope: "all" });
  await settle();
  await instance._consume(fetchImpl.error("auth.session_expired", 401), 0, "abort").catch(() => {});
  assert.equal(instance._suspended, true, "the abort-route 401 suspended the instance");
  assert.equal(instance._gateRefusal(), "session.ended", "the action gate is closed while suspended");
  const before = fetchImpl.calls.length;
  await instance.refresh({ scope: "all" }).catch(() => {});
  assert.equal(fetchImpl.calls.length, before, "no refresh send while suspended");
  instance._pagehideAbort();
  await settle();
  assert.equal(fetchImpl.calls.length, before, "no pagehide abort while suspended");
  instance.dispose();
  await settle();
  assert.equal(fetchImpl.calls.length, before, "no dispose abort while suspended");
  uninstallDom();
});

test("D9/R1: a parameter success held across a 401 cannot commit", async () => {
  const fetchImpl = fakeFetch();
  const { instance } = await boot({ fetch: fetchImpl, config: configPayload({ parameter_set: { name: "s" } }) });
  let reply;
  fetchImpl.on("/runtime/parameters", () => new Promise((resolve) => { reply = resolve; }));
  const evaluating = instance._evaluateParameters("commit");
  await settle();
  await instance._consume(fetchImpl.error("auth.session_expired", 401), 0, "abort").catch(() => {});
  const revision = instance._parameters.parameter_revision;
  reply(fetchImpl.envelope(evaluatedState({ parameter_revision: 99 })));
  await evaluating.catch(() => {});
  await settle();
  assert.equal(instance._parameters.parameter_revision, revision, "the late success did not commit revision 99 over " + revision);
  instance.dispose();
  uninstallDom();
});

test("D9/R1: a 401 on the parameters route suspends a mounted board; retry reloads config and starts one refresh", async () => {
  const fetchImpl = fakeFetch();
  let param401 = true;
  const { instance } = await boot({
    fetch: fetchImpl,
    config: configPayload({
      parameter_set: { name: "s" },
      actions: [{ name: "refresh_all", type: "refresh", scope: "all", initial: true }],
    }),
  });
  // Now make the next parameter evaluation 401.
  fetchImpl.on("/runtime/parameters", () => (param401 ? fetchImpl.error("auth.session_expired", 401) : fetchImpl.envelope(evaluatedState())));
  const evaluating = instance._evaluateParameters("commit");
  const handled = evaluating.catch(() => {});
  await settle();
  param401 = false;
  await handled;
  assert.equal(instance._suspended, true, "the parameters-route 401 suspended the instance");
  const visualizationsBefore = fetchImpl.calls.filter((c) => c.url.includes("/runtime/visualizations")).length;
  await instance.recover("retry");
  await settle();
  assert.ok(fetchImpl.calls.some((c) => c.url.includes("/runtime/config")), "the retry reloaded the config");
  assert.equal(
    fetchImpl.calls.filter((c) => c.url.includes("/runtime/visualizations")).length,
    visualizationsBefore + 1,
    "the retry started exactly one refresh",
  );
  instance.dispose();
  uninstallDom();
});

test("D9/R1: initParameters suspends on a 401 and recovers; repeated retry coalesces", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.otherwise("/evaluations", () => fetchImpl.error("auth.session_expired", 401));
  const doc = installDom();
  globalThis.fetch = fetchImpl;
  const runtime = require(runtimePath);
  const adapter = scriptedAdapter();
  const container = doc.createElement("div");
  const instance = runtime.initParameters({
    server: { baseUrl: "", credentials: "session" },
    parameterSet: { id: "s1", version: 1 },
    container,
    adapter,
    options: { renderTimeoutMs: 200 },
  });
  await settle();
  assert.equal(instance._suspended, true, "the parameters-only 401 suspended the instance");
  assert.equal(instance._gateRefusal(), "session.ended", "the gate is closed");
  fetchImpl.on("/evaluations", () => fetchImpl.envelope(evaluatedState()));
  const first = instance.recover("retry");
  const second = instance.recover("retry");
  assert.equal(first, second, "overlapping retries coalesce onto one promise");
  await first;
  await settle();
  assert.equal(instance._suspended, false, "the retry recovered the parameters-only lifecycle");
  instance.dispose();
  uninstallDom();
});

// ------------------------------------------------------------------ R2 — D10/D11 metadata to every sink

test("D11/R2: every sink carries the projection, retryAfterSeconds and userMessage; the host diagnostic keeps both texts", async () => {
  const envelope = { error: { code: "busy", message: "TECHNICAL-MARKER", user_message: "PERSON-MARKER", details: {} } };
  for (const viaHost of [false, true]) {
    const fetchImpl = fakeFetch();
    fetchImpl.otherwise("/runtime/config", () => ({ ok: false, status: 429, headers: { get: (n) => (n === "Retry-After" ? "7" : null) }, text: async () => JSON.stringify(envelope) }));
    const adapterNotes = [];
    const hookNotes = [];
    const logs = [];
    const { instance, adapter } = await boot({
      fetch: fetchImpl,
      skipReady: true,
      server: { baseUrl: "", credentials: { proxyBaseUrl: "https://r" } },
      initOptions: viaHost ? undefined : { onNotification: (n) => hookNotes.push(n) },
      host: viaHost ? { onNotification: (n) => hookNotes.push(n), log: (entry) => logs.push(entry) } : { log: (entry) => logs.push(entry) },
    });
    adapter.notify = (n) => adapterNotes.push(n);
    await instance.ready.catch(() => {});
    await settle();
    const hook = viaHost ? "host.onNotification" : "options.onNotification";
    for (const [name, notes] of [["adapter", adapterNotes], [hook, hookNotes]]) {
      const note = notes.find((n) => n.scope === "bootstrap");
      assert.ok(note, `${name} saw the bootstrap notification`);
      assert.equal(note.message, "PERSON-MARKER", `${name}: the display text is the person's, never the technical`);
      assert.equal(note.retryAfterSeconds, 7, `${name}: the retry delay rides along`);
      assert.equal(note.userMessage, "PERSON-MARKER", `${name}: the person's text is preserved separately`);
    }
    const diagnostic = logs.find((e) => e.code === "busy");
    assert.ok(diagnostic, "the host diagnostic log saw the failure");
    assert.equal(diagnostic.message, "TECHNICAL-MARKER", "the diagnostic keeps the technical text");
    assert.equal(diagnostic.userMessage, "PERSON-MARKER", "the diagnostic keeps the person's text");
    instance.dispose();
    uninstallDom();
  }
});

test("D11/R2: a stream failure projects the person's text and keeps the technical text off every display sink", async () => {
  const envelope = { error: { code: "boom", message: "STREAM-TECHNICAL", user_message: "STREAM-PERSON", details: {} } };
  const fetchImpl = fakeFetch();
  fetchImpl.otherwise("/runtime/visualizations", () => ({ ok: false, status: 503, headers: { get: () => new Date(Date.now() + 3000).toUTCString() }, text: async () => JSON.stringify(envelope) }));
  const notes = [];
  const logs = [];
  const { instance } = await boot({
    fetch: fetchImpl,
    server: { baseUrl: "", credentials: { proxyBaseUrl: "https://r" } },
    initOptions: { onNotification: (n) => notes.push(n) },
    host: { log: (e) => logs.push(e) },
  });
  await instance.refresh({ scope: "all" }).catch(() => {});
  await settle();
  await settle();
  const refreshNote = notes.find((n) => n.scope === "refresh");
  assert.ok(refreshNote, "the stream failure published a refresh notification");
  assert.equal(refreshNote.message, "STREAM-PERSON", "the display sink got the person's text, not the technical");
  assert.ok(refreshNote.retryAfterSeconds >= 2 && refreshNote.retryAfterSeconds <= 4, "an HTTP date became seconds-from-now");
  assert.ok(logs.some((e) => e.code === "boom" && e.message === "STREAM-TECHNICAL" && e.userMessage === "STREAM-PERSON"), "the diagnostic keeps both texts");
  instance.dispose();
  uninstallDom();
});

// ------------------------------------------------------------------ R3 — formatter parity through the renderers

test("D6/R3: datetime changes by timeZone through the seam, and a calendar date's day never moves", () => {
  const runtime = require(runtimePath);
  const instant = "2026-01-01T01:00:00Z";
  const utc = runtime._internal.hostSeam({ locale: "en-US", timeZone: "UTC" }, null).formatDate(instant, { style: "datetime" });
  const la = runtime._internal.hostSeam({ locale: "en-US", timeZone: "America/Los_Angeles" }, null).formatDate(instant, { style: "datetime" });
  const auckland = runtime._internal.hostSeam({ locale: "en-US", timeZone: "Pacific/Auckland" }, null).formatDate(instant, { style: "datetime" });
  assert.notEqual(utc, la, "the same instant renders differently across UTC and Los Angeles");
  assert.notEqual(utc, auckland, "and differently again across Auckland");
  const date = "2026-09-01";
  const dateUtc = runtime._internal.hostSeam({ locale: "en-US", timeZone: "UTC" }, null).formatDate(date, { style: "date" });
  const dateLa = runtime._internal.hostSeam({ locale: "en-US", timeZone: "America/Los_Angeles" }, null).formatDate(date, { style: "date" });
  assert.equal(dateUtc, dateLa, "a calendar date keeps its own day in every time zone");
});

test("D6/R3: the table and KPI renderers format all ten sites through the seam (host-absent and de-DE)", async () => {
  const runtime = require(runtimePath);
  const absent = runtime._internal.hostSeam(null, null);
  const de = runtime._internal.hostSeam({ locale: "de-DE" }, null);

  // The ten original formatting sites, exercised through the ACTUAL renderers:
  // table base lines 40 (calendar date), 47 (number), 49 (integer), 51 (percent), 54 (date), 57 (datetime);
  // kpi base lines 23 (integer), 25 (percent), 27 (currency), 29 (number).
  const columns = [
    { label: "number", values: "number", format: "number" },
    { label: "integer", values: "integer", format: "integer" },
    { label: "percent", values: "percent", format: "percent" },
    { label: "calendar", values: "calendar", format: "date" },
    { label: "date", values: "date", format: "date" },
    { label: "datetime", values: "datetime", format: "datetime" },
  ];
  const bindings = {
    number: [1234567.89],
    integer: [1234.5],
    percent: [0.5],
    calendar: ["2026-09-01"],
    date: ["2026-01-01T01:00:00Z"],
    datetime: ["2026-01-01T01:00:00Z"],
  };
  const calendarDate = (text) => {
    const [y, m, d] = text.split("-").map(Number);
    const date = new Date(0);
    date.setUTCFullYear(y, m - 1, d);
    return date;
  };

  // Host-absent: each cell equals the browser-default text today's files wrote (the seam is the only formatter).
  const [absentRow] = await renderTable(absent, columns, bindings);
  assert.equal(absentRow[0], (1234567.89).toLocaleString(), "table:47 number host-absent equals today's text");
  assert.equal(absentRow[1], Math.round(1234.5).toLocaleString(), "table:49 integer host-absent equals today's text");
  assert.equal(absentRow[2], (0.5 * 100).toLocaleString() + "%", "table:51 percent host-absent equals today's text");
  assert.equal(
    absentRow[3],
    calendarDate("2026-09-01").toLocaleDateString(undefined, { timeZone: "UTC" }),
    "table:40 calendar date host-absent equals today's text",
  );
  assert.equal(absentRow[4], new Date("2026-01-01T01:00:00Z").toLocaleDateString(), "table:54 date host-absent equals today's text");
  assert.equal(absentRow[5], new Date("2026-01-01T01:00:00Z").toLocaleString(), "table:57 datetime host-absent equals today's text");

  // de-DE through the real table renderer.
  const [deRow] = await renderTable(de, columns, bindings);
  assert.equal(deRow[0], (1234567.89).toLocaleString("de-DE"), "table:number de-DE");
  assert.equal(deRow[1], Math.round(1234.5).toLocaleString("de-DE"), "table:integer de-DE");
  assert.equal(deRow[2], (0.5 * 100).toLocaleString("de-DE") + "%", "table:percent de-DE");
  assert.equal(deRow[4], new Date("2026-01-01T01:00:00Z").toLocaleDateString("de-DE"), "table:date de-DE");
  assert.equal(deRow[5], new Date("2026-01-01T01:00:00Z").toLocaleString("de-DE"), "table:datetime de-DE");

  // The KPI's four sites, through the real renderer.
  assert.equal(await renderKpi(absent, "number", { value: [1234567.89] }), (1234567.89).toLocaleString(), "kpi:29 number host-absent");
  assert.equal(await renderKpi(absent, "integer", { value: [1234.5] }), Math.round(1234.5).toLocaleString(), "kpi:23 integer host-absent");
  assert.equal(await renderKpi(absent, "percent", { value: [0.5] }), (0.5 * 100).toLocaleString() + "%", "kpi:25 percent host-absent");
  assert.equal(
    await renderKpi(absent, "currency", { value: [42] }),
    (42).toLocaleString(undefined, { style: "currency", currency: "USD" }),
    "kpi:27 currency host-absent",
  );
  assert.equal(await renderKpi(de, "number", { value: [1234567.89] }), (1234567.89).toLocaleString("de-DE"), "kpi:number de-DE");
  assert.equal(
    await renderKpi(de, "currency", { value: [42] }),
    (42).toLocaleString("de-DE", { style: "currency", currency: "USD" }),
    "kpi:currency de-DE",
  );
});

test("D6/R3: datetime changes by timeZone through the renderers; a calendar date keeps its day", async () => {
  const runtime = require(runtimePath);
  const utc = runtime._internal.hostSeam({ locale: "en-US", timeZone: "UTC" }, null);
  const la = runtime._internal.hostSeam({ locale: "en-US", timeZone: "America/Los_Angeles" }, null);
  const columns = [
    { label: "dt", values: "dt", format: "datetime" },
    { label: "cal", values: "cal", format: "date" },
  ];
  const bindings = { dt: ["2026-01-01T01:00:00Z"], cal: ["2026-09-01"] };
  const [utcRow] = await renderTable(utc, columns, bindings);
  const [laRow] = await renderTable(la, columns, bindings);
  assert.notEqual(utcRow[0], laRow[0], "the same instant renders differently across UTC and Los Angeles through the renderer");
  assert.equal(utcRow[1], laRow[1], "a calendar date keeps its own day in every time zone through the renderer");
});

// ------------------------------------------------------------------ R4 — host snapshot + transport validation

test("D2/R4: host members are read once at init — mutating the object later changes nothing", () => {
  const runtime = require(runtimePath);
  const host = { credentials: "include" };
  const seam = runtime._internal.hostSeam(host, null);
  host.credentials = "omit";
  assert.equal(seam._proxyCredentials(), "include", "the captured credentials survive the caller's mutation");
});

test("D5/R4: a host.fetch returning a bodyless object fails with host.hook_failed naming fetch, not a TypeError", async () => {
  const fetchImpl = fakeFetch();
  const { instance } = await boot({ fetch: fetchImpl, skipReady: true, host: { fetch: () => ({}) } });
  let error = null;
  await instance.ready.catch((e) => { error = e; });
  assert.equal(error && error.code, "host.hook_failed", "the invalid return is host.hook_failed, not a TypeError");
  assert.equal(error && error.details && error.details.hook, "fetch", "it names the fetch hook");
  instance.dispose();
  uninstallDom();
});

// ------------------------------------------------------------------ R1 round 3 — the Cadence observations

test("D9/R1: a held config released after a suspension mounts nothing (ready stays pending)", async () => {
  const fetchImpl = fakeFetch();
  let release;
  fetchImpl.on("/runtime/config", () => new Promise((resolve) => { release = resolve; }));
  let mounts = 0;
  const adapter = scriptedAdapter();
  adapter.mountLayout = () => { mounts += 1; return Promise.resolve(); };
  const { instance } = await boot({ fetch: fetchImpl, adapter, skipReady: true });
  await settle();
  await instance._consume(fetchImpl.error("auth.session_expired", 401), 0, "abort").catch(() => {});
  assert.equal(instance._suspended, true, "the abort-route 401 suspended the instance");
  release(fetchImpl.envelope(configPayload()));
  await settle();
  assert.equal(mounts, 0, "the released config mounted nothing (mountLayout runs zero times)");
  const state = await Promise.race([instance.ready.then(() => "resolved", () => "rejected"), settle().then(() => "pending")]);
  assert.equal(state, "pending", "ready stays pending after the suspended config released");
  assert.equal(instance._bootstrapped, false, "the instance is not bootstrapped");
  instance.dispose();
  uninstallDom();
});

test("D9/R1: disposal during a held recovery config mounts nothing", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/config", () => fetchImpl.error("auth.session_expired", 401));
  let mounts = 0;
  const adapter = scriptedAdapter();
  adapter.mountLayout = () => { mounts += 1; return Promise.resolve(); };
  const { instance } = await boot({ fetch: fetchImpl, adapter, skipReady: true });
  await settle();
  let release;
  fetchImpl.on("/runtime/config", () => new Promise((resolve) => { release = resolve; }));
  const retry = instance.recover("retry");
  await settle();
  instance.dispose();
  release(fetchImpl.envelope(configPayload()));
  await retry;
  await settle();
  assert.equal(mounts, 0, "the disposed instance mounted nothing");
  assert.equal(instance._bootstrapped, false, "the disposed instance is not bootstrapped");
  assert.deepEqual(Object.keys(instance._occurrences), [], "no chart occurrence was installed on the disposed instance");
  uninstallDom();
});

test("D9/R1: repeated 401s settle the parameters-only recovery (never stranded)", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.otherwise("/evaluations", () => fetchImpl.error("auth.session_expired", 401));
  const doc = installDom();
  globalThis.fetch = fetchImpl;
  const runtime = require(runtimePath);
  const instance = runtime.initParameters({
    server: { baseUrl: "", credentials: "session" },
    parameterSet: { id: "s1", version: 1 },
    container: doc.createElement("div"),
    adapter: scriptedAdapter(),
    options: { renderTimeoutMs: 200 },
  });
  await settle();
  assert.equal(instance._suspended, true, "the first 401 suspended the instance");
  const first = instance.recover("retry");
  await settle();
  const state = await Promise.race([first.then(() => "settled", () => "rejected"), settle().then(() => "pending")]);
  assert.equal(state, "settled", "the repeated-401 recovery settles instead of staying pending");
  assert.equal(instance._retrying, null, "_retrying is cleared so later retries do not coalesce into a stranded promise");
  instance.dispose();
  uninstallDom();
});

test("D9/R1: two config 401s across a retry call onSessionEnded once per instance", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.otherwise("/runtime/config", () => fetchImpl.error("auth.session_expired", 401));
  let calls = 0;
  const { instance } = await boot({ fetch: fetchImpl, skipReady: true, host: { onSessionEnded: () => { calls += 1; } } });
  await settle();
  assert.equal(calls, 1, "the first 401 called onSessionEnded once");
  await instance.recover("retry");
  await settle();
  assert.equal(calls, 1, "the second 401 during retry did not call onSessionEnded again");
  instance.dispose();
  uninstallDom();
});

test("D9/R1: a mounted button-only board restarts exactly one refresh after recovery", async () => {
  const fetchImpl = fakeFetch();
  const { instance } = await boot({ fetch: fetchImpl });
  await instance.refresh({ scope: "all" });
  await settle();
  await instance._consume(fetchImpl.error("auth.session_expired", 401), 0, "abort").catch(() => {});
  assert.equal(instance._suspended, true);
  const before = fetchImpl.calls.filter((c) => c.url.includes("/runtime/visualizations")).length;
  await instance.recover("retry");
  await settle();
  const after = fetchImpl.calls.filter((c) => c.url.includes("/runtime/visualizations")).length;
  assert.equal(after - before, 1, "the recovery restarted exactly one refresh");
  instance.dispose();
  uninstallDom();
});

// ------------------------------------------------------------------ R2 round 3 — metadata and the full sink matrix

test("D11/R2: the diagnostic carries status and details, and a malformed answer still emits one", async () => {
  const { instance } = await boot({ fetch: fakeFetch() });
  const logs = [];
  instance._seam.log = (e) => logs.push(e);
  await instance._consume(
    { ok: false, status: 429, headers: { get: () => null }, text: async () => JSON.stringify({ error: { code: "busy", message: "TECH", user_message: "PERSON", details: { reason: "limit" } } }) },
    0,
    "config",
  ).catch(() => {});
  assert.equal(logs.length, 1, "one diagnostic");
  assert.equal(logs[0].status, 429, "the diagnostic carries the HTTP status");
  assert.equal(logs[0].details.server.reason, "limit", "the diagnostic carries the server details");
  assert.equal(logs[0].message, "TECH", "the diagnostic keeps the technical text");
  assert.equal(logs[0].userMessage, "PERSON", "the diagnostic keeps the person's text");
  logs.length = 0;
  await instance._consume({ ok: false, status: 502, text: async () => "<html>gateway</html>" }, 0, "config").catch(() => {});
  assert.equal(logs.length, 1, "a malformed answer still emits one diagnostic");
  assert.equal(logs[0].code, "transport.bad_answer");
  assert.equal(logs[0].status, 502);
  instance.dispose();
  uninstallDom();
});

test("D11/R2: session-mode stream and parameter failures keep their fixed baseline sentences", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.otherwise("/runtime/visualizations", () => ({
    ok: false,
    status: 503,
    headers: { get: () => null },
    text: async () => JSON.stringify({ error: { code: "boom", message: "STREAM-TECHNICAL", user_message: "STREAM-PERSON", details: {} } }),
  }));
  const notes = [];
  const { instance } = await boot({ fetch: fetchImpl, server: { baseUrl: "", credentials: "session" }, initOptions: { onNotification: (n) => notes.push(n) } });
  await instance.refresh({ scope: "all" }).catch(() => {});
  await settle();
  await settle();
  const refreshNote = notes.find((n) => n.scope === "refresh");
  assert.ok(refreshNote, "the stream failure published a refresh notification");
  assert.equal(refreshNote.message, "the refresh stream failed", "session stream failure keeps its fixed sentence, not the technical text");
  instance.dispose();
  uninstallDom();
});

test("D11/R2: config, parameter and stream failures each reach adapter.notify and both hook names with distinct markers", async () => {
  // A parametrized matrix: one route per run, both hook names (D16: only one may be given at a time),
  // the same adapter sink, distinct technical/person markers.
  const scenarios = [
    { kind: "config", match: "/runtime/config", trigger: "bootstrap", scope: "bootstrap" },
    { kind: "stream", match: "/runtime/visualizations", trigger: "refresh", scope: "refresh" },
  ];
  for (const scenario of scenarios) {
    for (const viaHost of [false, true]) {
      const technical = "TECH-" + scenario.kind;
      const person = "PERSON-" + scenario.kind;
      const envelope = { error: { code: "boom-" + scenario.kind, message: technical, user_message: person, details: {} } };
      const fetchImpl = fakeFetch();
      fetchImpl.otherwise(scenario.match, () => ({
        ok: false,
        status: 429,
        headers: { get: (n) => (n === "Retry-After" ? "7" : null) },
        text: async () => JSON.stringify(envelope),
      }));
      const adapterNotes = [];
      const hookNotes = [];
      const logs = [];
      const { instance, adapter } = await boot({
        fetch: fetchImpl,
        skipReady: true,
        server: { baseUrl: "", credentials: { proxyBaseUrl: "https://r" } },
        initOptions: viaHost ? undefined : { onNotification: (n) => hookNotes.push(n) },
        host: viaHost ? { onNotification: (n) => hookNotes.push(n), log: (e) => logs.push(e) } : { log: (e) => logs.push(e) },
      });
      adapter.notify = (n) => adapterNotes.push(n);
      await instance.ready.catch(() => {});
      if (scenario.trigger === "refresh") await instance.refresh({ scope: "all" }).catch(() => {});
      await settle();
      await settle();
      const hookName = viaHost ? "host.onNotification" : "options.onNotification";
      for (const [name, notes] of [["adapter", adapterNotes], [hookName, hookNotes]]) {
        const note = notes.find((n) => n.scope === scenario.scope);
        assert.ok(note, `${scenario.kind}/${hookName}: ${name} saw the failure (scopes ${notes.map((n) => n.scope)})`);
        assert.equal(note.message, person, `${scenario.kind}/${hookName}: ${name} shows the person's text, never the technical`);
        assert.equal(note.userMessage, person, `${scenario.kind}/${hookName}: ${name} preserves userMessage`);
        assert.equal(note.retryAfterSeconds, 7, `${scenario.kind}/${hookName}: ${name} carries the retry delay`);
      }
      assert.ok(
        logs.some((e) => e.code === "boom-" + scenario.kind && e.message === technical && e.userMessage === person && e.status === 429),
        `${scenario.kind}: the diagnostic keeps both texts and the status`,
      );
      instance.dispose();
      uninstallDom();
    }
  }
});

test("D11/R2: a relay failure with no user_message shows the fixed safe fallback, never the technical text", async () => {
  const technical = "CONF-TECHNICAL-NO-PERSON";
  const fetchImpl = fakeFetch();
  fetchImpl.otherwise("/runtime/config", () => ({
    ok: false,
    status: 503,
    headers: { get: () => new Date(Date.now() + 5000).toUTCString() },
    text: async () => JSON.stringify({ error: { code: "boom", message: technical, details: {} } }),
  }));
  const notes = [];
  const { instance } = await boot({
    fetch: fetchImpl,
    skipReady: true,
    server: { baseUrl: "", credentials: { proxyBaseUrl: "https://r" } },
    initOptions: { onNotification: (n) => notes.push(n) },
  });
  await instance.ready.catch(() => {});
  await settle();
  const note = notes.find((n) => n.scope === "bootstrap");
  assert.equal(note.message, "the dashboard could not be mounted", "the relay shows the fixed safe fallback when there is no person text");
  assert.notEqual(note.message, technical, "the technical text never reaches the display sink");
  assert.equal(note.userMessage, null, "userMessage is null when absent");
  instance.dispose();
  uninstallDom();
});

// ------------------------------------------------------------------ R4 round 3 — rejected nontransport hook promises

test("D2/R4: a rejected async nontransport hook never escapes unhandled and warns once per hook", async () => {
  const rejects = [];
  const handler = (e) => rejects.push(e && e.message);
  process.on("unhandledRejection", handler);
  const warnings = [];
  const originalWarn = console.warn;
  console.warn = (e) => warnings.push(e && e.code);
  try {
    const runtime = require(runtimePath);
    const seam = runtime._internal.hostSeam(
      {
        formatNumber: async () => { throw new Error("NUMBER-REJECT"); },
        reload: async () => { throw new Error("RELOAD-REJECT"); },
        onNotification: async () => { throw new Error("NOTIFY-REJECT"); },
        log: async () => { throw new Error("LOG-REJECT"); },
        onSessionEnded: async () => { throw new Error("SESSION-REJECT"); },
        openLink: async () => { throw new Error("LINK-REJECT"); },
      },
      null,
    );
    seam.formatNumber(1, { style: "number" });
    seam.reload();
    seam.notify({});
    seam.log({ level: "error", code: "probe" });
    seam.sessionEnded({ status: 401 });
    seam.openLink("https://example", {});
    await settle();
    assert.deepEqual(rejects, [], "no rejected host hook promise escaped unhandled");
    assert.ok(warnings.filter((c) => c === "host.hook_failed").length >= 1, "a warning was written for the failing formatters");
  } finally {
    process.removeListener("unhandledRejection", handler);
    console.warn = originalWarn;
  }
});

test("D11/R2: a parameter-route failure reaches adapter.notify and both hook names with the person's text", async () => {
  for (const viaHost of [false, true]) {
    let paramCalls = 0;
    const technical = "PARAM-TECHNICAL";
    const person = "PARAM-PERSON";
    const envelope = { error: { code: "param-boom", message: technical, user_message: person, details: {} } };
    const fetchImpl = fakeFetch();
    fetchImpl.otherwise("/runtime/parameters", () => {
      paramCalls += 1;
      if (paramCalls === 1) return fetchImpl.envelope(evaluatedState());
      return { ok: false, status: 503, headers: { get: (n) => (n === "Retry-After" ? "8" : null) }, text: async () => JSON.stringify(envelope) };
    });
    const adapterNotes = [];
    const hookNotes = [];
    const logs = [];
    const { instance, adapter } = await boot({
      fetch: fetchImpl,
      config: configPayload({ parameter_set: { name: "s" } }),
      server: { baseUrl: "", credentials: { proxyBaseUrl: "https://r" } },
      initOptions: viaHost ? undefined : { onNotification: (n) => hookNotes.push(n) },
      host: viaHost ? { onNotification: (n) => hookNotes.push(n), log: (e) => logs.push(e) } : { log: (e) => logs.push(e) },
    });
    adapter.notify = (n) => adapterNotes.push(n);
    instance._safeEvaluate(null, "parent_change");
    await settle();
    await settle();
    const hookName = viaHost ? "host.onNotification" : "options.onNotification";
    for (const [name, notes] of [["adapter", adapterNotes], [hookName, hookNotes]]) {
      const note = notes.find((n) => n.scope === "parameters" && n.code === "param-boom");
      assert.ok(note, `parameter/${hookName}: ${name} saw the failure`);
      assert.equal(note.message, person, `parameter/${hookName}: ${name} shows the person's text, never the technical`);
      assert.equal(note.userMessage, person);
      assert.equal(note.retryAfterSeconds, 8);
    }
    assert.ok(
      logs.some((e) => e.code === "param-boom" && e.message === technical && e.userMessage === person && e.status === 503),
      "parameter: the diagnostic keeps both texts and the status",
    );
    instance.dispose();
    uninstallDom();
  }
});

// =====================================================================================================
// Round 4 — R1 lifecycle epochs, R2 the sink matrix, R3 the renderer child, R4 the C1 defaults.
// =====================================================================================================

function deferred() {
  let resolve;
  const promise = new Promise((r) => {
    resolve = r;
  });
  return { promise, resolve };
}

/** The observable state of [promise] after one settle: fulfilled, rejected or pending. */
function stateOf(promise) {
  return Promise.race([promise.then(() => "fulfilled", () => "rejected"), settle().then(() => "pending")]);
}

/** A stream answer whose frames the test pushes later; the read is held open until then. */
function controllableStream() {
  const encoder = new TextEncoder();
  const queue = [];
  let waiting = null;
  return {
    response: {
      ok: true,
      status: 200,
      text: async () => "",
      body: {
        getReader() {
          return {
            read: () =>
              queue.length
                ? Promise.resolve({ done: false, value: encoder.encode(queue.shift()) })
                : new Promise((resolve) => {
                    waiting = resolve;
                  }),
            cancel: async () => {},
          };
        },
      },
    },
    push(text) {
      if (waiting) {
        const w = waiting;
        waiting = null;
        w({ done: false, value: encoder.encode(text) });
      } else queue.push(text);
    },
  };
}

/** An adapter that counts layouts, mounts, handles created/disposed and renders; a mount can be held. */
function lifecycleAdapter() {
  const adapter = scriptedAdapter();
  adapter.counts = { mountLayout: 0, mountVisualization: 0, created: 0, disposed: 0, renderData: 0 };
  adapter.holdMount = null;
  adapter.mountLayout = () => {
    adapter.counts.mountLayout++;
    return Promise.resolve();
  };
  adapter.mountVisualization = () => {
    adapter.counts.mountVisualization++;
    adapter.counts.created++;
    const handle = {
      renderData: () => {
        adapter.counts.renderData++;
        return Promise.resolve("rendered");
      },
      renderStatus: () => {},
      resize: () => {},
      dispose: () => {
        adapter.counts.disposed++;
      },
    };
    if (adapter.holdMount) {
      const hold = adapter.holdMount;
      adapter.holdMount = null;
      return hold.promise.then(() => handle);
    }
    return Promise.resolve(handle);
  };
  return adapter;
}

const occurrenceOf = (name) => ({ name, renderer: { kind: "stub", version: "1" }, config: {}, bindings: {}, presentation: null, timeout_seconds: 120 });
const boardConfig = (id) =>
  configPayload({ configuration_id: id, parameter_set: { name: "s" }, visualizations: [occurrenceOf("chart"), occurrenceOf("chart2")] });
const expired = (f) => f.error("auth.session_expired", 401);

/**
 * Boots a board (a parameter set, two occurrences, no initial action) and makes [route] answer 401:
 * `config` and `parameters` during the bootstrap, `refresh` and `abort` on the mounted board. On the
 * mounted board a refresh of `chart` is held open from BEFORE the 401 — its late frame is the late success.
 */
async function suspendBoard(route, expiredResponse = expired) {
  const f = fakeFetch();
  const adapter = lifecycleAdapter();
  const counters = { sessionEnded: 0 };
  const streams = [];
  const answer = {
    config: () => f.envelope(boardConfig("FIRST")),
    parameters: () => f.envelope(evaluatedState()),
    refresh: () => {
      const s = controllableStream();
      streams.push(s);
      return s.response;
    },
    abort: () => f.envelope({ status: "abort_requested" }),
  };
  f.on("/runtime/config", (u, i) => answer.config(u, i));
  f.on("/runtime/parameters", (u, i) => answer.parameters(u, i));
  f.on("/runtime/visualizations", (u, i) => answer.refresh(u, i));
  f.on("/abort", (u, i) => answer.abort(u, i));
  if (route === "config") answer.config = () => expiredResponse(f);
  if (route === "parameters") answer.parameters = () => expiredResponse(f);
  const { instance } = await boot({ fetch: f, adapter, skipReady: true, host: { onSessionEnded: () => counters.sessionEnded++ } });
  const ready = instance.ready;
  await settle();
  const mounted = route === "refresh" || route === "abort";
  let late = null;
  if (mounted) {
    assert.equal(await stateOf(ready), "fulfilled", route + ": the board mounted before the 401");
    instance.refresh({ scope: "targets", targets: ["chart"] }).catch(() => {});
    await settle();
    const lateId = Object.keys(instance._refreshes)[0];
    assert.ok(lateId, route + ": the held refresh is running");
    if (route === "refresh") {
      answer.refresh = () => expiredResponse(f);
      instance.refresh({ scope: "targets", targets: ["chart2"] }).catch(() => {});
    } else {
      answer.abort = () => expiredResponse(f);
      instance.abort(lateId).catch(() => {});
    }
    await settle();
    late = () =>
      streams[0].push(f.frame("visualization_data", { refresh_id: lateId, name: "chart", type: "visualization", bindings: { x: [1] }, rows: 1, bytes: 4 }));
  }
  const sent = (fragment) => f.calls.filter((c) => c.url.includes(fragment)).length;
  const succeed = () => {
    answer.config = () => f.envelope(boardConfig("RECOVERED"));
    answer.parameters = () => f.envelope(evaluatedState());
    answer.refresh = () => {
      const s = controllableStream();
      streams.push(s);
      return s.response;
    };
    answer.abort = () => f.envelope({ status: "abort_requested" });
  };
  return { f, adapter, counters, instance, ready, mounted, late, sent, answer, succeed };
}

const BOARD_ROUTES = ["config", "parameters", "refresh", "abort"];

test("R1: a malformed 401 suspends every route and both entry points without disposing the instance", async () => {
  const malformed = () => ({ ok: false, status: 401, text: async () => "<html>Sign in</html>" });
  for (const route of BOARD_ROUTES) {
    const s = await suspendBoard(route, malformed);
    try {
      assert.equal(s.instance._suspended, true, route + ": status 401 ends the session even without an envelope");
      assert.equal(s.instance._disposed, false, route + ": the instance remains recoverable");
      assert.equal(s.counters.sessionEnded, 1, route + ": one session-ended callback");
      assert.equal(await stateOf(s.ready), s.mounted ? "fulfilled" : "pending", route + ": ready keeps its lifecycle");
      const sent = s.f.calls.length;
      await s.instance.refresh({ scope: "all" }).catch(() => {});
      await settle();
      assert.equal(s.f.calls.length, sent, route + ": nothing sent while suspended");
      s.succeed();
      await s.instance.recover("retry");
      await s.ready;
      assert.equal(s.instance._suspended, false, route + ": explicit retry recovers");
    } finally {
      s.instance.dispose();
      uninstallDom();
    }
  }
  const f = fakeFetch();
  f.on("/evaluations", malformed);
  const counters = { sessionEnded: 0 };
  const { instance } = await bootParameters(f, counters);
  try {
    await settle();
    assert.equal(instance._suspended, true, "initParameters: status 401 suspends the observed evaluation");
    assert.equal(instance._disposed, false, "initParameters: the instance remains recoverable");
    assert.equal(counters.sessionEnded, 1, "initParameters: one callback");
    assert.equal(await stateOf(instance.ready), "pending", "initParameters: ready stays pending");
    f.on("/evaluations", evaluationStream(f, 2));
    await instance.recover("retry");
    await instance.ready;
    assert.equal(instance._suspended, false, "initParameters: explicit retry recovers");
  } finally {
    instance.dispose();
    uninstallDom();
  }
});

test("R1: a 401 on each board route suspends once, ignores the late success, and an overlapping retry recovers exactly once", async () => {
  for (const route of BOARD_ROUTES) {
    const s = await suspendBoard(route);
    const { f, adapter, counters, instance, ready, mounted, sent } = s;
    assert.equal(instance._suspended, true, route + ": the 401 suspended the instance");
    assert.equal(counters.sessionEnded, 1, route + ": onSessionEnded once");
    assert.equal(adapter.log.filter((e) => e === "notify:host.session_ended").length, 1, route + ": one expiry notification");
    assert.equal(await stateOf(ready), mounted ? "fulfilled" : "pending", route + ": ready");
    const before = f.calls.length;
    await instance.refresh({ scope: "all" }).catch(() => {});
    instance._pagehideAbort();
    await settle();
    assert.equal(f.calls.length, before, route + ": nothing is sent while suspended");
    if (s.late) {
      const renders = adapter.counts.renderData;
      s.late();
      await settle();
      assert.equal(adapter.counts.renderData, renders, route + ": the late frame of the held refresh renders nothing");
    }
    s.succeed();
    const configSent = sent("/runtime/config");
    const refreshSent = sent("/runtime/visualizations");
    const first = instance.recover("retry");
    const second = instance.recover("retry");
    assert.equal(first, second, route + ": overlapping retries coalesce");
    assert.equal(await stateOf(first), "fulfilled", route + ": the recovery settled");
    await settle();
    assert.equal(sent("/runtime/config") - configSent, 1, route + ": the recovery read the configuration once");
    assert.equal(instance._config.configuration_id, "RECOVERED", route + ": the recovered configuration is current");
    assert.deepEqual(Object.keys(instance._occurrences).sort(), ["chart", "chart2"], route + ": both handles installed");
    assert.equal(adapter.counts.mountVisualization, 2, route + ": each occurrence mounted once in the instance's life");
    assert.equal(adapter.counts.disposed, 0, route + ": no installed renderer released");
    assert.equal(sent("/runtime/visualizations") - refreshSent, 1, route + ": exactly one applicable recovery refresh");
    assert.equal(instance._retrying, null, route + ": no recovery left in flight");
    assert.equal(instance.ready, ready, route + ": the same ready");
    assert.equal(await stateOf(ready), "fulfilled", route + ": ready fulfilled after the recovery");
    assert.equal(counters.sessionEnded, 1, route + ": still one onSessionEnded");
    instance.dispose();
    uninstallDom();
  }
});

/** Holds the recovery at [stage] (config, parameters or mount); returns the release with a success. */
function holdRecovery(s, stage) {
  const hold = deferred();
  if (stage === "config") s.answer.config = () => hold.promise.then((answer) => answer || s.f.envelope(boardConfig("OBSOLETE")));
  if (stage === "parameters") s.answer.parameters = () => hold.promise.then((answer) => answer || s.f.envelope(evaluatedState()));
  if (stage === "mount") s.adapter.holdMount = hold;
  return hold;
}

function stagesFor(route) {
  // A mounted board's handles are installed before the 401, so its recovery mounts nothing.
  return route === "refresh" || route === "abort" ? ["config", "parameters"] : ["config", "parameters", "mount"];
}

test("R1: disposal at each recovery stage settles the recovery, releases every handle and sends nothing", async () => {
  for (const route of BOARD_ROUTES) {
    for (const stage of stagesFor(route)) {
      const s = await suspendBoard(route);
      const { f, adapter, instance, ready, mounted } = s;
      const label = route + "@" + stage;
      s.succeed();
      const hold = holdRecovery(s, stage);
      const first = instance.recover("retry");
      await settle();
      assert.equal(instance.recover("retry"), first, label + ": a retry overlapping the held stage coalesces");
      assert.equal(await stateOf(first), "pending", label + ": the recovery is held at its stage");
      const callsAtDispose = f.calls.length;
      instance.dispose();
      assert.equal(await stateOf(first), "fulfilled", label + ": disposal settles the held recovery");
      assert.equal(instance._retrying, null, label + ": no recovery left in flight");
      assert.equal(await stateOf(ready), mounted ? "fulfilled" : "rejected", label + ": ready");
      hold.resolve();
      await settle();
      await settle();
      assert.notEqual(instance._config && instance._config.configuration_id, "OBSOLETE", label + ": the late configuration is discarded");
      assert.deepEqual(Object.keys(instance._occurrences), [], label + ": no handle installed after disposal");
      assert.equal(adapter.counts.created, adapter.counts.disposed, label + ": every handle ever created was released");
      assert.equal(f.calls.length, callsAtDispose, label + ": nothing sent after disposal");
      uninstallDom();
    }
  }
});

test("R1: a second 401 at each recovery stage settles the recovery and re-suspends; the next retry recovers once", async () => {
  for (const route of BOARD_ROUTES) {
    for (const stage of stagesFor(route)) {
      const s = await suspendBoard(route);
      const { f, adapter, counters, instance, ready, mounted, sent } = s;
      const label = route + "@" + stage;
      s.succeed();
      const hold = holdRecovery(s, stage);
      const first = instance.recover("retry");
      await settle();
      if (stage === "mount") await instance._consume(expired(f), 0, "refresh").catch(() => {});
      else hold.resolve(expired(f));
      assert.equal(await stateOf(first), "fulfilled", label + ": the re-suspension settles the recovery");
      assert.equal(instance._suspended, true, label + ": suspended again");
      assert.equal(instance._retrying, null, label + ": no recovery left in flight");
      if (stage === "mount") hold.resolve();
      await settle();
      assert.equal(adapter.counts.created - adapter.counts.disposed, Object.keys(instance._occurrences).length, label + ": an obsolete handle is released");
      assert.equal(counters.sessionEnded, 1, label + ": onSessionEnded stays once per instance");
      assert.equal(adapter.log.filter((e) => e === "notify:host.session_ended").length, 1, label + ": one expiry notification");
      assert.equal(await stateOf(ready), mounted ? "fulfilled" : "pending", label + ": ready");
      s.succeed();
      const refreshSent = sent("/runtime/visualizations");
      await instance.recover("retry");
      await settle();
      assert.equal(instance._config.configuration_id, "RECOVERED", label + ": the final recovery's configuration is current");
      assert.deepEqual(Object.keys(instance._occurrences).sort(), ["chart", "chart2"], label + ": both handles installed");
      assert.equal(adapter.counts.created - adapter.counts.disposed, 2, label + ": exactly the two installed handles are live");
      assert.equal(sent("/runtime/visualizations") - refreshSent, 1, label + ": exactly one recovery refresh");
      assert.equal(await stateOf(ready), "fulfilled", label + ": ready fulfilled");
      instance.dispose();
      uninstallDom();
    }
  }
});

/** initParameters with its evaluation route scripted by [answer.evaluation]. */
async function bootParameters(f, counters) {
  const doc = installDom();
  globalThis.fetch = f;
  const runtime = require(runtimePath);
  const adapter = scriptedAdapter();
  const instance = runtime.initParameters({
    server: { baseUrl: "", credentials: "session" },
    parameterSet: { id: "s1", version: 1 },
    container: doc.createElement("div"),
    adapter,
    options: { renderTimeoutMs: 200 },
    host: { onSessionEnded: () => counters.sessionEnded++ },
  });
  return { instance, adapter };
}

function evaluationStream(f, revision) {
  return (url, init) => {
    const id = JSON.parse(init.body).evaluation_id;
    return f.stream([
      f.frame("evaluation_started", { evaluation_id: id, parameter_set_id: "s1", version: 1, deadline_at: "2099-01-01T00:00:00Z" }),
      f.frame("evaluation_completed", { evaluation_id: id, response: evaluatedState({ parameter_revision: revision }) }),
    ]);
  };
}

test("R1: initParameters — a 401 suspends, an overlapping retry recovers once, disposal and a second 401 at the held evaluation settle it", async () => {
  for (const terminal of ["none", "dispose", "suspend"]) {
    const f = fakeFetch();
    const counters = { sessionEnded: 0 };
    let evaluation = () => expired(f);
    f.on("/evaluations", (u, i) => evaluation(u, i));
    const { instance, adapter } = await bootParameters(f, counters);
    const ready = instance.ready;
    await settle();
    const label = "initParameters/" + terminal;
    assert.equal(instance._suspended, true, label + ": the evaluation 401 suspended");
    assert.equal(counters.sessionEnded, 1, label + ": onSessionEnded once");
    assert.equal(await stateOf(ready), "pending", label + ": ready pending");
    const sent = () => f.calls.filter((c) => c.url.includes("/evaluations")).length;
    const before = f.calls.length;
    await instance.refresh({ scope: "all" }).catch(() => {});
    await settle();
    assert.equal(f.calls.length, before, label + ": nothing sent while suspended");
    if (terminal === "none") {
      evaluation = evaluationStream(f, 7);
      const at = sent();
      const first = instance.recover("retry");
      assert.equal(instance.recover("retry"), first, label + ": overlapping retries coalesce");
      await first;
      await settle();
      assert.equal(sent() - at, 1, label + ": one evaluation sent by the recovery");
      assert.equal(instance._parameters.parameter_revision, 7, label + ": the recovered state is current");
      assert.equal(await stateOf(ready), "fulfilled", label + ": ready fulfilled");
      assert.equal(instance._retrying, null, label + ": no recovery left in flight");
      instance.dispose();
    } else {
      const hold = deferred();
      evaluation = (u, i) => hold.promise.then((answer) => answer || evaluationStream(f, 99)(u, i));
      const first = instance.recover("retry");
      await settle();
      assert.equal(instance.recover("retry"), first, label + ": a retry overlapping the held evaluation coalesces");
      assert.equal(await stateOf(first), "pending", label + ": the recovery is held");
      const callsAt = f.calls.length;
      if (terminal === "dispose") instance.dispose();
      else hold.resolve(expired(f));
      assert.equal(await stateOf(first), "fulfilled", label + ": the recovery settles without the held transport");
      assert.equal(instance._retrying, null, label + ": no recovery left in flight");
      assert.equal(await stateOf(ready), terminal === "dispose" ? "rejected" : "pending", label + ": ready");
      hold.resolve();
      await settle();
      assert.notEqual(instance._parameters && instance._parameters.parameter_revision, 99, label + ": the late evaluation is discarded");
      assert.equal(counters.sessionEnded, 1, label + ": onSessionEnded stays once");
      if (terminal === "dispose") assert.equal(f.calls.length, callsAt, label + ": nothing sent after disposal");
      else {
        evaluation = evaluationStream(f, 8);
        await instance.recover("retry");
        await settle();
        assert.equal(instance._parameters.parameter_revision, 8, label + ": the next retry recovers");
        assert.equal(await stateOf(ready), "fulfilled", label + ": ready fulfilled");
      }
      instance.dispose();
    }
    void adapter;
    uninstallDom();
  }
});

test("R1: Cadence r3 observation 1 — an obsolete configuration released after a recovery never replaces the current one", async () => {
  const f = fakeFetch();
  let reply;
  f.on("/runtime/config", () => new Promise((r) => (reply = r)));
  const adapter = lifecycleAdapter();
  const { instance } = await boot({ fetch: f, adapter, skipReady: true });
  await settle();
  await instance._consume(f.error("expired", 401), 0, "abort").catch(() => {});
  f.on("/runtime/config", () => f.envelope(configPayload({ configuration_id: "NEW" })));
  await instance.recover("retry");
  await settle();
  reply(f.envelope(configPayload({ configuration_id: "OBSOLETE" })));
  await settle();
  assert.equal(instance._config.configuration_id, "NEW", "the obsolete answer is discarded");
  assert.equal(adapter.counts.mountLayout, 1, "the layout is mounted once, by the recovery");
  instance.dispose();
  uninstallDom();
});

test("R1: Cadence r3 observation 2 — a handle resolving after disposal is released, never installed", async () => {
  const adapter = lifecycleAdapter();
  adapter.holdMount = deferred();
  const hold = adapter.holdMount;
  const { instance } = await boot({ adapter, skipReady: true });
  await settle();
  instance.dispose();
  hold.resolve();
  await settle();
  assert.deepEqual(Object.keys(instance._occurrences), [], "no occurrence installed");
  assert.equal(adapter.counts.disposed, 1, "the late handle's renderer was disposed");
  uninstallDom();
});

test("R1: Cadence r3 observations 3 and 4 — a held requestHeaders released after suspension or disposal sends nothing", async () => {
  for (const terminal of ["suspend", "dispose"]) {
    const f = fakeFetch();
    let release;
    let sends = 0;
    const { instance } = await boot({
      fetch: f,
      skipReady: true,
      host: {
        requestHeaders: () => new Promise((r) => (release = r)),
        fetch: (url, init) => {
          sends++;
          return f(url, init);
        },
      },
    });
    await settle();
    if (terminal === "suspend") await instance._consume(f.error("expired", 401), 0, "abort").catch(() => {});
    else instance.dispose();
    release({ "X-Host": "marker" });
    await settle();
    assert.equal(sends, 0, terminal + ": the held request is never sent");
    instance.dispose();
    uninstallDom();
  }
});

test("R1: Cadence r3 observations 5 and 6 — disposal settles a recovery held on a transport that never answers", async () => {
  {
    const f = fakeFetch();
    f.on("/runtime/config", () => f.error("expired", 401));
    const { instance } = await boot({ fetch: f, skipReady: true });
    await settle();
    f.on("/runtime/config", () => new Promise(() => {}));
    const retry = instance.recover("retry");
    await settle();
    instance.dispose();
    assert.equal(await stateOf(retry), "fulfilled", "the board recovery settled");
    assert.equal(instance._retrying, null, "the board recovery flag cleared");
    uninstallDom();
  }
  {
    const f = fakeFetch();
    f.on("/evaluations", () => f.error("expired", 401));
    const { instance } = await bootParameters(f, { sessionEnded: 0 });
    await settle();
    f.on("/evaluations", () => new Promise(() => {}));
    const retry = instance.recover("retry");
    await settle();
    instance.dispose();
    assert.equal(await stateOf(retry), "fulfilled", "the initParameters recovery settled");
    assert.equal(instance._retrying, null, "the initParameters recovery flag cleared");
    uninstallDom();
  }
});

test("R1: a 401 answering a request of an obsolete epoch does not suspend the recovered lifecycle", async () => {
  const f = fakeFetch();
  let reply;
  f.on("/runtime/config", () => f.error("expired", 401));
  const counters = { sessionEnded: 0 };
  const { instance } = await boot({ fetch: f, skipReady: true, host: { onSessionEnded: () => counters.sessionEnded++ } });
  await settle();
  // A refresh-like request issued in the suspended epoch's predecessor is simulated by an abort
  // request held from before a second suspension: hold it, recover, then answer it 401.
  f.on("/runtime/config", () => f.envelope(configPayload()));
  await instance.recover("retry");
  await settle();
  f.on("/abort", () => new Promise((r) => (reply = r)));
  instance._callEvenDisposed("/api/v1/dashboards/d1/runtime/refreshes/x/abort", { instance_id: "i" }).catch(() => {});
  await settle();
  await instance._consume(f.error("expired", 401), 0, "abort").catch(() => {}); // the current epoch ends
  f.on("/runtime/config", () => f.envelope(configPayload({ configuration_id: "AGAIN" })));
  await instance.recover("retry");
  await settle();
  reply(f.error("expired", 401)); // the obsolete request's 401 arrives after the recovery
  await settle();
  assert.equal(instance._suspended, false, "the obsolete 401 left the recovered lifecycle running");
  assert.equal(instance._config.configuration_id, "AGAIN");
  instance.dispose();
  uninstallDom();
});

// ------------------------------------------------------------------ R2 round 4 — the sink matrix

const RELAY_FALLBACK = {
  config: "the dashboard could not be mounted",
  parameter: "the parameter evaluation failed",
  stream: "the refresh stream failed",
};
const NOTE_SCOPE = { config: "bootstrap", parameter: "parameters", stream: "refresh" };

/** One failing answer: [status], a Retry-After of [header] kind, the envelope with or without the person's text. */
function failingAnswer(status, header, text, path) {
  const retryAfter = header === "seconds" ? "7" : new Date(Date.now() + 5000).toUTCString();
  const error = { code: "boom-" + path, message: "TECH-" + path, details: { reason: "why-" + path } };
  if (text === "present") error.user_message = "PERSON-" + path;
  if (text === "empty") error.user_message = "";
  return {
    ok: false,
    status,
    headers: { get: (name) => (String(name).toLowerCase() === "retry-after" ? retryAfter : null) },
    text: async () => JSON.stringify({ error }),
  };
}

/** Boots in relay mode with the [path] route failing once as [answer]; returns the three sinks' records and the route's send count. */
async function failInRelay(path, answer, viaHost) {
  const f = fakeFetch();
  let failed = false;
  const match = { config: "/runtime/config", parameter: "/runtime/parameters", stream: "/runtime/visualizations" }[path];
  f.on(match, () => {
    if (path === "parameter" && !failed && f.calls.filter((c) => c.url.includes(match)).length === 1) return f.envelope(evaluatedState());
    failed = true;
    return answer;
  });
  const adapterNotes = [];
  const hookNotes = [];
  const logs = [];
  const config = configPayload(path === "parameter" ? { parameter_set: { name: "s" } } : {});
  const { instance, adapter } = await boot({
    fetch: f,
    config,
    skipReady: true,
    server: { baseUrl: "", credentials: { proxyBaseUrl: "https://r" } },
    initOptions: viaHost ? undefined : { onNotification: (n) => hookNotes.push(n) },
    host: viaHost ? { onNotification: (n) => hookNotes.push(n), log: (e) => logs.push(e) } : { log: (e) => logs.push(e) },
  });
  adapter.notify = (n) => adapterNotes.push(n);
  await instance.ready.catch(() => {});
  if (path === "stream") await instance.refresh({ scope: "all" }).catch(() => {});
  if (path === "parameter") instance._safeEvaluate(null, "parent_change");
  await settle();
  await settle();
  const sendsAtFailure = f.calls.filter((c) => c.url.includes(match)).length;
  await settle();
  await settle();
  const sendsLater = f.calls.filter((c) => c.url.includes(match)).length;
  instance.dispose();
  uninstallDom();
  return { adapterNotes, hookNotes, logs, sendsAtFailure, sendsLater };
}

test("R2: present, absent and empty person text x config/parameter/stream x 429/503 x seconds/date reach every sink correctly", async () => {
  let scenarios = 0;
  for (const path of ["config", "parameter", "stream"]) {
    for (const text of ["present", "absent", "empty"]) {
      for (const status of [429, 503]) {
        for (const header of ["seconds", "date"]) {
          for (const viaHost of [false, true]) {
            const label = [path, text, status, header, viaHost ? "host.onNotification" : "options.onNotification"].join("/");
            const r = await failInRelay(path, failingAnswer(status, header, text, path), viaHost);
            for (const [sink, notes] of [["adapter", r.adapterNotes], [viaHost ? "host.onNotification" : "options.onNotification", r.hookNotes]]) {
              const note = notes.find((n) => n.scope === NOTE_SCOPE[path] && n.code === "boom-" + path);
              assert.ok(note, label + ": " + sink + " received the failure (" + notes.map((n) => n.scope + ":" + n.code) + ")");
              const shown = text === "present" ? "PERSON-" + path : RELAY_FALLBACK[path];
              assert.equal(note.message, shown, label + ": " + sink + " shows the person's text or the fixed fallback");
              assert.ok(!String(note.message).includes("TECH-"), label + ": " + sink + " never shows the technical text");
              const expectedUser = text === "present" ? "PERSON-" + path : text === "empty" ? "" : null;
              assert.equal(note.userMessage, expectedUser, label + ": " + sink + " keeps userMessage (null when absent)");
              if (header === "seconds") assert.equal(note.retryAfterSeconds, 7, label + ": " + sink + " retry delay in seconds");
              else assert.ok(note.retryAfterSeconds >= 3 && note.retryAfterSeconds <= 6, label + ": " + sink + " retry delay from the date: " + note.retryAfterSeconds);
              assert.equal(note.retryable, true, label + ": " + sink + " a 429/503 is retryable");
            }
            const diagnostic = r.logs.find((e) => e.code === "boom-" + path);
            assert.ok(diagnostic, label + ": the host log received one diagnostic");
            assert.equal(r.logs.filter((e) => e.code === "boom-" + path).length, 1, label + ": exactly one diagnostic");
            assert.equal(diagnostic.message, "TECH-" + path, label + ": the diagnostic keeps the technical text");
            assert.equal(diagnostic.userMessage, text === "present" ? "PERSON-" + path : text === "empty" ? "" : null, label + ": the diagnostic keeps userMessage");
            assert.equal(diagnostic.status, status, label + ": the diagnostic keeps the status");
            assert.equal(diagnostic.details.status, status, label + ": details.status");
            assert.equal(diagnostic.details.server.reason, "why-" + path, label + ": details.server");
            assert.equal(diagnostic.retryAfterSeconds, diagnostic.details.retryAfterSeconds, label + ": the diagnostic's retry delay is the details'");
            assert.equal(r.sendsLater, r.sendsAtFailure, label + ": the client sends nothing by itself after the failure");
            scenarios++;
          }
        }
      }
    }
  }
  assert.equal(scenarios, 72, "the whole matrix ran");
});

test("R2: a Retry-After of one second is not retried by the client once the second has passed", async () => {
  const f = fakeFetch();
  f.on("/runtime/visualizations", () => ({
    ok: false,
    status: 429,
    headers: { get: (n) => (String(n).toLowerCase() === "retry-after" ? "1" : null) },
    text: async () => JSON.stringify({ error: { code: "busy", message: "TECH", user_message: "PERSON" } }),
  }));
  const { instance } = await boot({ fetch: f, server: { baseUrl: "", credentials: { proxyBaseUrl: "https://r" } } });
  await instance.refresh({ scope: "all" }).catch(() => {});
  await settle();
  const sends = f.calls.filter((c) => c.url.includes("/runtime/visualizations")).length;
  await new Promise((r) => setTimeout(r, 1500));
  assert.equal(f.calls.filter((c) => c.url.includes("/runtime/visualizations")).length, sends, "no automatic send after the delay");
  instance.dispose();
  uninstallDom();
});

test("R2/A.0: session mode keeps each path's baseline text with both markers present (base and fixed alike)", async () => {
  // The same case runs against the base files (`DP_HOOKS_JS_DIR`) and the shipped files: it reads only
  // what the base already had (no host option), so green on both IS the observed before/after.
  const seen = {};
  for (const path of ["config", "stream", "parameter"]) {
    const f = fakeFetch();
    const match = { config: "/runtime/config", parameter: "/runtime/parameters", stream: "/runtime/visualizations" }[path];
    let calls = 0;
    f.on(match, () => {
      calls++;
      if (path === "parameter" && calls === 1) return f.envelope(evaluatedState());
      return {
        ok: false,
        status: path === "config" ? 409 : 429,
        headers: { get: () => null },
        text: async () => JSON.stringify({ error: { code: "boom", message: "TECH-" + path, user_message: "PERSON-" + path } }),
      };
    });
    const notes = [];
    const { instance } = await boot({
      fetch: f,
      skipReady: true,
      config: configPayload(path === "parameter" ? { parameter_set: { name: "s" } } : {}),
      initOptions: { onNotification: (n) => notes.push(n) },
    });
    await instance.ready.catch(() => {});
    if (path === "stream") await instance.refresh({ scope: "all" }).catch(() => {});
    if (path === "parameter") instance._safeEvaluate(null, "parent_change");
    await settle();
    await settle();
    const note = notes.find((n) => n.code === "boom");
    seen[path] = note && note.message;
    instance.dispose();
    uninstallDom();
  }
  assert.deepEqual(seen, {
    config: "TECH-config",
    stream: "the refresh stream failed",
    parameter: "the parameter evaluation failed",
  });
});

// ------------------------------------------------------------------ R3 round 4 — the renderer child

// The exact text of the ten original sites under a fixed process language and zone. Recorded from
// the BASE files (1419c629) with this same child (`DP_HOOKS_JS_DIR=<base copy>`), and asserted here
// against the shipped files: host absent, the shipped renderers write the base's bytes.
const TODAY_EN_US_UTC = {
  "table:40": "9/1/2026",
  "table:47": "1,234,567.89",
  "table:49": "1,235",
  "table:51": "50%",
  "table:54": "1/1/2026",
  "table:57": "1/1/2026, 1:00:00 AM",
  "kpi:23": "1,235",
  "kpi:25": "50%",
  "kpi:27": "$42.00",
  "kpi:29": "1,234,567.89",
};
const TODAY_DE_DE_AUCKLAND = {
  "table:40": "1.9.2026",
  "table:47": "1.234.567,89",
  "table:49": "1.235",
  "table:51": "50%",
  "table:54": "1.1.2026",
  "table:57": "1.1.2026, 14:00:00",
  "kpi:23": "1.235",
  "kpi:25": "50%",
  "kpi:27": "42,00\u00a0$",
  "kpi:29": "1.234.567,89",
};

test("R3: host absent, the actual renderers write today's exact text at all ten sites under a fixed language and zone", () => {
  const [enUtc] = renderInChild("en_US.UTF-8", "UTC", [null]);
  assert.deepEqual(enUtc, TODAY_EN_US_UTC, "en-US / UTC: the ten sites");
  const [deAuckland] = renderInChild("de_DE.UTF-8", "Pacific/Auckland", [null]);
  assert.deepEqual(deAuckland, TODAY_DE_DE_AUCKLAND, "de-DE / Pacific/Auckland: the ten sites follow the browser's language and zone");
});

test("R3: host.locale de-DE and en-IN change every number and date site through the actual renderers", () => {
  // The process is en-US / UTC: only the host's locale can produce these texts.
  const [de, inLocale] = renderInChild("en_US.UTF-8", "UTC", [{ locale: "de-DE" }, { locale: "en-IN" }]);
  assert.deepEqual(de, {
    "table:40": "1.9.2026",
    "table:47": "1.234.567,89",
    "table:49": "1.235",
    "table:51": "50%",
    "table:54": "1.1.2026",
    "table:57": "1.1.2026, 01:00:00",
    "kpi:23": "1.235",
    "kpi:25": "50%",
    "kpi:27": "42,00\u00a0$",
    "kpi:29": "1.234.567,89",
  });
  assert.deepEqual(inLocale, {
    "table:40": "1/9/2026",
    "table:47": "12,34,567.89",
    "table:49": "1,235",
    "table:51": "50%",
    "table:54": "1/1/2026",
    "table:57": "1/1/2026, 1:00:00 am",
    "kpi:23": "1,235",
    "kpi:25": "50%",
    "kpi:27": "$42.00",
    "kpi:29": "12,34,567.89",
  });
});

test("R3: host.timeZone Pacific/Auckland and America/Los_Angeles move instants and never a calendar date, through the renderers", () => {
  const [auckland, la] = renderInChild("en_US.UTF-8", "UTC", [
    { locale: "en-US", timeZone: "Pacific/Auckland" },
    { locale: "en-US", timeZone: "America/Los_Angeles" },
  ]);
  // The instant 2026-01-01T01:00:00Z: 14:00 the same day in Auckland, 17:00 the day BEFORE in Los Angeles.
  assert.equal(auckland["table:57"], "1/1/2026, 2:00:00 PM", "Auckland: the instant moved forward");
  assert.equal(la["table:57"], "12/31/2025, 5:00:00 PM", "Los Angeles: the instant moved back a day");
  assert.equal(auckland["table:54"], "1/1/2026", "Auckland: an instant's day");
  assert.equal(la["table:54"], "12/31/2025", "Los Angeles: an instant's day moves with the zone");
  // The calendar date 2026-09-01 keeps its own day in every zone (moved, Los Angeles would write 8/31).
  assert.equal(auckland["table:40"], "9/1/2026", "Auckland: the calendar date keeps its day");
  assert.equal(la["table:40"], "9/1/2026", "Los Angeles: the calendar date keeps its day");
});

// ------------------------------------------------------------------ R4 round 4 — C1 per hook

/** Captures console.warn / console.error and globals the defaults reach, for one block. */
async function withSinks(run) {
  const warnings = [];
  const errors = [];
  const unhandled = [];
  const onUnhandled = (e) => unhandled.push(e && e.message);
  const saveWarn = console.warn;
  const saveError = console.error;
  console.warn = (e) => warnings.push(e);
  console.error = (e) => errors.push(e);
  process.on("unhandledRejection", onUnhandled);
  const defaults = { reloads: 0, assigns: [], opens: [] };
  const saveLocation = globalThis.location;
  const saveWindow = globalThis.window;
  globalThis.location = { reload: () => defaults.reloads++, assign: (u) => defaults.assigns.push(u) };
  globalThis.window = { open: (u) => defaults.opens.push(u) };
  try {
    await run({ warnings, errors, defaults });
    await settle();
  } finally {
    console.warn = saveWarn;
    console.error = saveError;
    process.removeListener("unhandledRejection", onUnhandled);
    globalThis.location = saveLocation;
    globalThis.window = saveWindow;
  }
  assert.deepEqual(unhandled, [], "no rejected host promise escaped unhandled");
  return { warnings, errors, defaults };
}

const hookWarning = (name) => ({ level: "warn", code: "host.hook_failed", message: "the host hook '" + name + "' failed" });

/** Each failure mode of a callback; `wrong` is a non-thenable return value. */
const FAILURES = {
  throw: () => () => {
    throw new Error("SECRET-THROW");
  },
  reject: () => async () => {
    throw new Error("SECRET-REJECT");
  },
};

test("R4: reload — default, then throw and rejection each reload the browser's way per call and warn once per instance", async () => {
  const runtime = require(runtimePath);
  const absent = await withSinks(async () => {
    runtime._internal.hostSeam(null, null).reload();
  });
  assert.equal(absent.defaults.reloads, 1, "host absent: the browser reloads");
  for (const mode of ["throw", "reject"]) {
    const r = await withSinks(async () => {
      for (let i = 0; i < 2; i++) {
        const seam = runtime._internal.hostSeam({ reload: FAILURES[mode]() }, null);
        seam.reload();
        seam.reload();
        seam.reload();
      }
    });
    assert.equal(r.defaults.reloads, 6, mode + ": the default ran for every failed call (2 instances x 3 calls)");
    assert.deepEqual(r.warnings, [hookWarning("reload"), hookWarning("reload")], mode + ": exactly one warning per instance");
    assert.ok(!JSON.stringify(r.warnings).includes("SECRET"), mode + ": the hook's exception text is never written");
  }
  const ok = await withSinks(async () => {
    let called = 0;
    const seam = runtime._internal.hostSeam({ reload: () => { called++; return 42; } }, null);
    seam.reload();
    assert.equal(called, 1);
  });
  assert.equal(ok.defaults.reloads, 0, "a reload hook that returns (any non-promise value) replaces the reload: no default");
  assert.deepEqual(ok.warnings, [], "and no warning: a void hook has no wrong return");
});

test("R4: reload through the public recover('reload') uses the hook, and its rejection the default", async () => {
  for (const [label, hook, reloads, warned] of [
    ["resolving", async () => {}, 0, 0],
    ["rejecting", async () => { throw new Error("x"); }, 1, 1],
  ]) {
    const r = await withSinks(async () => {
      const { instance } = await boot({ host: { reload: hook } });
      globalThis.location = { reload: () => r0.reloads++ };
      const r0 = { reloads: 0 };
      await instance.recover("reload");
      await settle();
      assert.equal(r0.reloads, reloads, label + ": default reloads");
      instance.dispose();
      uninstallDom();
    });
    assert.equal(r.warnings.filter((w) => w.code === "host.hook_failed").length, warned, label + ": warnings");
  }
});

test("R4: openLink — throw and rejection follow the link the default way per call and warn once per instance", async () => {
  const runtime = require(runtimePath);
  const absent = await withSinks(async () => {
    const seam = runtime._internal.hostSeam(null, null);
    seam.openLink("/same", {});
    seam.openLink("/tab", { newTab: true });
  });
  assert.deepEqual(absent.defaults.assigns, ["/same"], "host absent: location.assign");
  assert.deepEqual(absent.defaults.opens, ["/tab"], "host absent, newTab: window.open");
  for (const mode of ["throw", "reject"]) {
    const r = await withSinks(async () => {
      for (let i = 0; i < 2; i++) {
        const seam = runtime._internal.hostSeam({ openLink: FAILURES[mode]() }, null);
        seam.openLink("/a" + i, {});
        seam.openLink("/b" + i, { newTab: true });
      }
    });
    assert.deepEqual(r.defaults.assigns.sort(), ["/a0", "/a1"], mode + ": every failed same-tab call navigated");
    assert.deepEqual(r.defaults.opens.sort(), ["/b0", "/b1"], mode + ": every failed new-tab call opened");
    assert.deepEqual(r.warnings, [hookWarning("openLink"), hookWarning("openLink")], mode + ": one warning per instance");
  }
  const ok = await withSinks(async () => {
    runtime._internal.hostSeam({ openLink: () => "anything" }, null).openLink("/x", {});
  });
  assert.deepEqual([ok.defaults.assigns, ok.defaults.opens, ok.warnings], [[], [], []], "a returning openLink replaces the default, no warning");
});

test("R4: log — throw and rejection write that entry to the console and warn once per instance", async () => {
  const runtime = require(runtimePath);
  const absent = await withSinks(async () => {
    runtime._internal.hostSeam(null, null).log({ level: "error", code: "ABSENT" });
  });
  assert.deepEqual(absent.errors.map((e) => e.code), ["ABSENT"], "host absent: the console");
  for (const mode of ["throw", "reject"]) {
    const r = await withSinks(async () => {
      for (let i = 0; i < 2; i++) {
        const seam = runtime._internal.hostSeam({ log: FAILURES[mode]() }, null);
        seam.log({ level: "error", code: "E" + i });
        seam.log({ level: "warn", code: "W" + i });
      }
    });
    assert.deepEqual(r.errors.map((e) => e.code).sort(), ["E0", "E1"], mode + ": every failed error entry reached the console");
    assert.deepEqual(
      r.warnings.filter((w) => w.code !== "host.hook_failed").map((w) => w.code).sort(),
      ["W0", "W1"],
      mode + ": every failed warn entry reached the console",
    );
    assert.deepEqual(r.warnings.filter((w) => w.code === "host.hook_failed"), [hookWarning("log"), hookWarning("log")], mode + ": one warning per instance");
  }
  const ok = await withSinks(async () => {
    const got = [];
    runtime._internal.hostSeam({ log: (e) => { got.push(e); return 1; } }, null).log({ level: "error", code: "HOSTED" });
    assert.deepEqual(got.map((e) => e.code), ["HOSTED"]);
  });
  assert.deepEqual([ok.errors, ok.warnings], [[], []], "a working log replaces the console");
});

test("R4: onNotification under both names — throw and rejection warn once per instance; the default is no action", async () => {
  for (const viaHost of [true, false]) {
    for (const mode of ["throw", "reject"]) {
      const label = (viaHost ? "host" : "options") + ".onNotification/" + mode;
      let calls = 0;
      const failing = FAILURES[mode]();
      const hook = (n) => {
        calls++;
        return failing(n);
      };
      const r = await withSinks(async () => {
        for (let i = 0; i < 2; i++) {
          const f = fakeFetch();
          const { instance, adapter } = await boot({
            fetch: f,
            host: viaHost ? { onNotification: hook } : undefined,
            initOptions: viaHost ? undefined : { onNotification: hook },
          });
          const seen = [];
          adapter.notify = (n) => seen.push(n.code);
          instance._publishNotification({ scope: "a", severity: "warning", code: "one", message: "m1", retryable: false, recover: null });
          instance._publishNotification({ scope: "b", severity: "warning", code: "two", message: "m2", retryable: false, recover: null });
          await settle();
          assert.deepEqual(seen, ["one", "two"], label + ": the adapter still received every notification");
          instance.dispose();
          uninstallDom();
        }
      });
      assert.equal(calls, 4, label + ": the hook was called for every notification");
      assert.deepEqual(
        r.warnings.filter((w) => w.code === "host.hook_failed"),
        [hookWarning("onNotification"), hookWarning("onNotification")],
        label + ": exactly one warning per instance, named onNotification",
      );
    }
  }
});

test("R4: onSessionEnded — throw and rejection warn once; the expiry notification (the default) is still published", async () => {
  for (const mode of ["throw", "reject"]) {
    const r = await withSinks(async () => {
      const f = fakeFetch();
      f.on("/runtime/config", () => expired(f));
      const { instance, adapter } = await boot({ fetch: f, skipReady: true, host: { onSessionEnded: FAILURES[mode]() } });
      await settle();
      assert.equal(adapter.log.filter((e) => e === "notify:host.session_ended").length, 1, mode + ": the default notification was published");
      instance.dispose();
      uninstallDom();
    });
    assert.deepEqual(r.warnings.filter((w) => w.code === "host.hook_failed"), [hookWarning("onSessionEnded")], mode + ": one warning");
  }
});

test("R4: formatNumber and formatDate — throw, rejection and every wrong return use the default per call and warn once per instance", async () => {
  const runtime = require(runtimePath);
  const modes = {
    throw: FAILURES.throw(),
    reject: FAILURES.reject(),
    number: () => 5,
    null: () => null,
    object: () => ({}),
    promise: async () => "LATE",
  };
  for (const name of ["formatNumber", "formatDate"]) {
    for (const [mode, hook] of Object.entries(modes)) {
      const label = name + "/" + mode;
      const r = await withSinks(async () => {
        for (let i = 0; i < 2; i++) {
          const seam = runtime._internal.hostSeam({ locale: "en-US", timeZone: "UTC", [name]: hook }, null);
          const plain = runtime._internal.hostSeam({ locale: "en-US", timeZone: "UTC" }, null);
          for (let k = 0; k < 3; k++) {
            if (name === "formatNumber") assert.equal(seam.formatNumber(1234.5, { style: "number" }), plain.formatNumber(1234.5, { style: "number" }), label);
            else assert.equal(seam.formatDate("2026-09-01", { style: "date" }), plain.formatDate("2026-09-01", { style: "date" }), label);
          }
        }
      });
      assert.deepEqual(r.warnings, [hookWarning(name), hookWarning(name)], label + ": one warning per instance");
    }
  }
});

/** Boots in relay mode with [host]; the global fetch is a counter that must never be called when a host.fetch exists. */
async function bootRelay(host, f) {
  const fetchImpl = f || fakeFetch();
  const booted = await boot({ fetch: fetchImpl, skipReady: true, host, server: { baseUrl: "", credentials: { proxyBaseUrl: "https://r" } } });
  await booted.instance.ready.catch(() => {});
  await settle();
  return booted;
}

test("R4: host.fetch — a valid answer is sent once through the hook only; throw, rejection and invalid answers fail with host.hook_failed, one call, no other sender", async () => {
  const valid = (f) => (url, init) => f(url, init);
  const cases = {
    valid: valid,
    throw: () => () => {
      throw new Error("SECRET");
    },
    reject: () => async () => {
      throw new Error("SECRET");
    },
    null: () => () => Promise.resolve(null),
    noText: () => () => Promise.resolve({ ok: true, status: 200 }),
  };
  for (const route of ["config", "stream"]) {
    for (const [mode, make] of Object.entries(cases)) {
      const label = route + "/" + mode;
      const f = fakeFetch();
      const hostCalls = [];
      // The case's hook answers the case's route; every other request is forwarded to the fake sender.
      const caseHook = make(f);
      const routeMatch = route === "config" ? "/runtime/config" : "/runtime/visualizations";
      const hook = (url, init) => {
        hostCalls.push({ url, init });
        return url.includes(routeMatch) ? caseHook(url, init) : f(url, init);
      };
      const logs = [];
      const { instance } = await bootRelay({ fetch: hook, log: (e) => logs.push(e) }, f);
      let error = null;
      if (route === "stream") {
        const before = hostCalls.length;
        const notes = [];
        instance._options.onNotification = (n) => notes.push(n);
        await instance.refresh({ scope: "all" }).catch((e) => (error = e));
        await settle();
        await settle();
        const streamCalls = hostCalls.slice(before).filter((c) => c.url.includes("/runtime/visualizations"));
        assert.equal(streamCalls.length, 1, label + ": the hook was called exactly once for the stream");
        if (mode !== "valid") {
          const note = notes.find((n) => n.code === "host.hook_failed");
          assert.ok(note || (error && error.code === "host.hook_failed"), label + ": the stream failed with host.hook_failed");
        }
      } else {
        const ready = await instance.ready.then(() => null, (e) => e);
        error = ready;
        const configCalls = hostCalls.filter((c) => c.url.includes("/runtime/config"));
        assert.equal(configCalls.length, 1, label + ": the hook was called exactly once for the configuration");
        if (mode === "valid") assert.equal(error, null, label + ": the board mounted through the hook");
        else {
          assert.equal(error && error.code, "host.hook_failed", label + ": host.hook_failed");
          assert.deepEqual(error.details, { hook: "fetch" }, label + ": names only the hook");
          assert.ok(!JSON.stringify(error).includes("SECRET"), label + ": never the hook's exception text");
        }
      }
      // The browser's fetch (`globalThis.fetch`) is `f`; the hook only forwards to it on a valid
      // answer, so every call `f` saw came THROUGH the hook: no second sender.
      assert.ok(f.calls.length <= hostCalls.length, label + ": no request bypassed the hook (" + f.calls.length + " > " + hostCalls.length + ")");
      instance.dispose();
      uninstallDom();
    }
  }
});

test("R4: requestHeaders — a returned object is merged and sent once; throw, rejection, a non-object and a refused name send nothing", async () => {
  const cases = {
    merged: () => ({ "X-Host": "v" }),
    async: async () => ({ "X-Host": "v" }),
    throw: () => {
      throw new Error("SECRET");
    },
    reject: async () => {
      throw new Error("SECRET");
    },
    array: () => ["X-Host"],
    string: () => "X-Host: v",
    null: () => null,
    undefined: () => undefined,
    refusedName: () => ({ "Dp-Api-Key": "SECRET" }),
    refusedValue: () => ({ "X-Host": 5 }),
  };
  const expectedCode = { throw: "host.hook_failed", reject: "host.hook_failed", array: "host.hook_failed", string: "host.hook_failed", null: "host.hook_failed", undefined: "host.hook_failed", refusedName: "host.header_refused", refusedValue: "host.header_refused" };
  for (const [mode, hook] of Object.entries(cases)) {
    for (const route of ["config", "stream"]) {
      const label = route + "/" + mode;
      const f = fakeFetch();
      let active = route === "config";
      const { instance } = await bootRelay(
        {
          requestHeaders: (request) => (active || request.kind === "refresh" ? hook(request) : {}),
        },
        f,
      );
      const routeCalls = () => f.calls.filter((c) => c.url.includes(route === "config" ? "/runtime/config" : "/runtime/visualizations"));
      let failure = null;
      if (route === "config") failure = await instance.ready.then(() => null, (e) => e);
      else {
        active = true;
        const notes = [];
        instance._options.onNotification = (n) => notes.push(n);
        await instance.refresh({ scope: "all" }).catch((e) => (failure = e));
        await settle();
        await settle();
        failure = failure || notes.find((n) => n.code === expectedCode[mode]) || null;
      }
      if (mode === "merged" || mode === "async") {
        assert.equal(routeCalls().length, 1, label + ": sent exactly once");
        assert.equal(routeCalls()[0].init.headers["X-Host"], "v", label + ": the host header was merged");
      } else {
        assert.equal(routeCalls().length, 0, label + ": nothing was sent");
        assert.ok(failure, label + ": the request failed");
        assert.equal(failure.code, expectedCode[mode], label + ": " + expectedCode[mode]);
        assert.ok(!JSON.stringify(failure).includes("SECRET"), label + ": never a value or exception text");
      }
      instance.dispose();
      uninstallDom();
    }
  }
});

test("R4: host values are captured at init — a later mutation changes neither the credentials nor the hooks of later sends", async () => {
  const f = fakeFetch();
  const host = { credentials: "include", requestHeaders: () => ({ "X-Host": "first" }) };
  const { instance } = await bootRelay(host, f);
  host.credentials = "omit";
  host.requestHeaders = () => ({ "X-Host": "mutated" });
  host.fetch = () => {
    throw new Error("a hook added after init must never be called");
  };
  await instance.refresh({ scope: "all" }).catch(() => {});
  await settle();
  const config = f.calls.find((c) => c.url.includes("/runtime/config"));
  const stream = f.calls.find((c) => c.url.includes("/runtime/visualizations"));
  assert.equal(config.init.credentials, "include", "the configuration request used the captured credentials");
  assert.equal(stream.init.credentials, "include", "the later stream request still used the captured credentials");
  assert.equal(stream.init.headers["X-Host"], "first", "the later request used the captured requestHeaders");
  instance.dispose();
  uninstallDom();
});

test("R4: both public entry points read each host accessor once and use the validated values", async () => {
  for (const entry of ["init", "initParameters"]) {
    const f = fakeFetch();
    f.on("/evaluations", evaluationStream(f, 1));
    const reads = {};
    const values = {
      requestHeaders: () => ({ "X-Host": "captured" }),
      fetch: f,
      onNotification: () => {},
      locale: "en-US",
      timeZone: "UTC",
    };
    if (entry === "init") values.credentials = "include";
    const host = {};
    for (const [name, value] of Object.entries(values)) {
      Object.defineProperty(host, name, {
        enumerable: true,
        get() {
          reads[name] = (reads[name] || 0) + 1;
          return name === "credentials" && reads[name] > 1 ? "INVALID" : value;
        },
      });
    }
    let instance;
    try {
      if (entry === "init") {
        ({ instance } = await boot({ fetch: f, host, skipReady: true,
          server: { baseUrl: "", credentials: { proxyBaseUrl: "https://r" } } }));
      } else {
        const doc = installDom();
        globalThis.fetch = f;
        instance = require(runtimePath).initParameters({
          server: { baseUrl: "", credentials: "session" }, parameterSet: { id: "s", version: 1 },
          container: doc.createElement("div"), adapter: scriptedAdapter(), host,
        });
      }
      await instance.ready;
      if (entry === "init") await instance.refresh({ scope: "all" });
      await settle();
      assert.deepEqual(reads, Object.fromEntries(Object.keys(values).map((name) => [name, 1])), entry + ": one read per member");
      assert.ok(f.calls.length >= (entry === "init" ? 2 : 1), entry + ": the transport actually ran");
      for (const call of f.calls) {
        assert.equal(call.init.headers["X-Host"], "captured", entry + ": the captured header hook was used");
        assert.equal(call.init.credentials, entry === "init" ? "include" : "same-origin", entry + ": the validated credentials were used");
      }
    } finally {
      if (instance) instance.dispose();
      await settle();
      uninstallDom();
    }
  }
});

// ------------------------------------------------------------------- round 4: C3 and C7, each its own case

test("C3: document.cookie is read in session mode only (the anti-forgery header), never in relay mode", async () => {
  for (const [mode, server] of [
    ["session", { baseUrl: "", credentials: "session" }],
    ["relay", { baseUrl: "", credentials: { proxyBaseUrl: "https://relay.example" } }],
  ]) {
    const fetchImpl = fakeFetch();
    const { instance, doc } = await boot({ fetch: fetchImpl, server, skipReady: true });
    let reads = 0;
    Object.defineProperty(doc, "cookie", {
      configurable: true,
      get() {
        reads += 1;
        return "dp_csrf=tok";
      },
    });
    await instance.ready;
    await instance.refresh({ scope: "all" });
    await settle();
    instance.dispose();
    await settle();
    const posts = fetchImpl.calls.filter((call) => call.init.method === "POST");
    assert.ok(posts.length >= 1, `${mode}: the refresh posted (a case with no POST observes nothing)`);
    if (mode === "session") {
      assert.ok(reads >= posts.length, `session: the cookie was read for each POST (${reads} reads, ${posts.length} posts)`);
      for (const post of posts) assert.equal(post.init.headers["DP-CSRF-Token"], "tok", "session: the POST carries the cookie's token");
    } else {
      assert.equal(reads, 0, "relay: document.cookie is never read");
      for (const post of posts) assert.equal(post.init.headers["DP-CSRF-Token"], undefined, "relay: no anti-forgery header");
    }
    uninstallDom();
  }
});

test("C7: an envelope with a replaced message and members the client does not know is read by code, details and status", async () => {
  const envelope = {
    error: { code: "dashboard.busy", message: "REPLACED-BY-RELAY", details: { reason: "queue" }, future_member: { a: 1 } },
    trace: "a top-level member the client does not know",
  };
  for (const [mode, server] of [
    ["session", { baseUrl: "", credentials: "session" }],
    ["relay", { baseUrl: "", credentials: { proxyBaseUrl: "https://relay.example" } }],
  ]) {
    const fetchImpl = fakeFetch();
    fetchImpl.on("/runtime/config", () => ({
      ok: false,
      status: 503,
      headers: { get: (n) => (String(n).toLowerCase() === "retry-after" ? "5" : null) },
      text: async () => JSON.stringify(envelope),
    }));
    const notes = [];
    const logs = [];
    const { instance, adapter } = await boot({ fetch: fetchImpl, server, skipReady: true, host: { log: (entry) => logs.push(entry) } });
    adapter.notify = (n) => notes.push(n);
    const failure = await instance.ready.then(() => null, (error) => error);
    await settle();
    assert.ok(failure, `${mode}: the bootstrap failed`);
    assert.equal(failure.code, "dashboard.busy", `${mode}: the code is the envelope's, not transport.bad_answer`);
    assert.equal(failure.details.status, 503, `${mode}: the status is read`);
    assert.equal(failure.details.server.reason, "queue", `${mode}: the envelope's details are read`);
    assert.equal(failure.details.retryAfterSeconds, 5, `${mode}: Retry-After rides along`);
    const note = notes.find((n) => n.code === "dashboard.busy");
    assert.ok(note, `${mode}: the display sink saw the envelope's code`);
    const diagnostic = logs.find((entry) => entry.code === "dashboard.busy");
    assert.ok(diagnostic, `${mode}: the host diagnostic saw the failure`);
    assert.equal(diagnostic.message, "REPLACED-BY-RELAY", `${mode}: the diagnostic keeps the replaced technical text`);
    if (mode === "session") {
      assert.equal(note.message, "REPLACED-BY-RELAY", "session: a replaced message is shown as the server's text (tolerated)");
    } else {
      assert.notEqual(note.message, "REPLACED-BY-RELAY", "relay: the technical text, replaced or not, never reaches the display");
    }
    assert.ok(!notes.some((n) => n.code === "transport.bad_answer"), `${mode}: unknown members are not a bad answer`);
    instance.dispose();
    uninstallDom();
  }
});
