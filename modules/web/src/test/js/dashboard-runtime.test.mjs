// The dashboard client runtime's state machine (#10, the implementation spec's §10.2/§10.3; the
// design record's §5.3–§5.6) on Node's built-in runner — same harness decision as the editor
// tests: no packages, no config; the runtime is an IIFE publishing window.*, so the tests
// install hand-rolled fake window/document and a scripted global fetch before requiring it.
//
// The record's acceptance scenarios at unit level where they live in the runtime:
//   1  two instances, isolated (their own ownership, callbacks, DOM)
//   3  freshness — an old refresh finishing after a newer one cannot overwrite the new view
//   4  distinct failure states (no-data, error, abort) — never an unexplained spinner
//  11  bootstrap order config → placeholders → parameters → initial action
//  13  the lock — deadline, late responses, the gate
//  14  notifications — deduplicated, structured, with recovery intents
//  17  connection loss — retain content, report pending, offer Retry
//  18  abort — local invalidation immediate, ack not required for the state

import test from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import path from "node:path";

import { loadEngine, fakeBrowser, supports } from "./support/js-rendered.mjs";

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
const runtimePath = path.resolve(here, "../../main/resources/static/js/datapipelines-dashboard.js");

// ---------------------------------------------------------------------------------------------- fake DOM

function fakeElement(tag) {
  const listeners = {};
  const attrs = {};
  const children = [];
  const el = {
    tagName: (tag || "div").toUpperCase(),
    attrs,
    children,
    style: {},
    className: "",
    textContent: "",
    parentNode: null,
    firstChild: null,
    addEventListener(type, fn) {
      (listeners[type] ||= []).push(fn);
    },
    fire(type, event) {
      (listeners[type] || []).forEach((fn) => fn.call(el, event || {}));
    },
    setAttribute(k, v) {
      attrs[k] = String(v);
    },
    getAttribute(k) {
      return k in attrs ? attrs[k] : null;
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
    remove() {
      if (el.parentNode) el.parentNode.removeChild(el);
    },
    querySelector(selector) {
      return el.querySelectorAll(selector)[0] || null;
    },
    querySelectorAll(selector) {
      const out = [];
      const classWanted = selector.startsWith(".") ? selector.slice(1) : null;
      const attrMatch = selector.startsWith("[") ? /^\[([a-z-]+)(?:=)?/.exec(selector) : null;
      const matches = (node) => {
        if (classWanted) return typeof node.className === "string" && node.className.split(/\s+/).includes(classWanted);
        if (attrMatch) return node.attrs && node.attrs[attrMatch[1]] !== undefined;
        return false;
      };
      const walk = (node) => {
        for (const child of node.children || []) {
          if (matches(child)) out.push(child);
          walk(child);
        }
      };
      walk(el);
      return out;
    },
  };
  return el;
}

function installDom(options) {
  const doc = {
    body: fakeElement("body"),
    head: fakeElement("head"),
    cookie: (options && options.cookie) || "",
  };
  const byId = {};
  doc.getElementById = (id) => byId[id] || null;
  doc.querySelectorAll = () => [];
  doc.createElement = (tag) => {
    const el = fakeElement(tag);
    el.ownerDocument = doc;
    const originalSetAttribute = el.setAttribute;
    el.setAttribute = (k, v) => {
      originalSetAttribute(k, v);
      if (k === "id") byId[v] = el;
    };
    const originalAppendChild = el.appendChild;
    el.appendChild = (child) => {
      originalAppendChild(child);
      if (child.attrs && child.attrs.id) byId[child.attrs.id] = child;
      return child;
    };
    return el;
  };
  doc.createTextNode = (text) => ({ text: String(text), nodeType: 3 });
  globalThis.document = doc;
  globalThis.window = { document: doc, getComputedStyle: () => ({ color: "rgb(10, 20, 30)" }) };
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

/** A scripted fetch: `on(match, answer)` registers handlers by URL substring; `stream` emits frames. */
function fakeFetch() {
  const calls = [];
  const handlers = [];
  const encoder = new TextEncoder();
  const impl = (url, init) => {
    calls.push({ url, init: init || {}, at: calls.length });
    const handler = handlers.find((candidate) => url.includes(candidate.match));
    if (!handler) return Promise.reject(new Error("no scripted handler for " + url));
    return Promise.resolve(handler.answer(url, init || {}));
  };
  impl.calls = calls;
  // `on` registers at the FRONT (a test's specific answer wins); `otherwise` appends a fallback.
  impl.on = (match, answer) => {
    handlers.unshift({ match, answer });
    return impl;
  };
  impl.otherwise = (match, answer) => {
    handlers.push({ match, answer });
    return impl;
  };
  impl.json = (payload, status) => ({
    ok: (status || 200) < 400,
    status: status || 200,
    text: async () => JSON.stringify(payload),
  });
  impl.envelope = (data, status) => impl.json({ data }, status);
  impl.error = (code, status) => impl.json({ error: { code, message: code } }, status);
  impl.frame = (event, payload, id) => `event: ${event}\nid: ${id}\ndata: ${JSON.stringify(payload)}\n\n`;
  impl.stream = (frames, onClosed) => ({
    ok: true,
    status: 200,
    text: async () => "",
    body: {
      getReader() {
        let index = 0;
        return {
          read: async () => {
            if (index < frames.length) {
              const value = frames[index];
              index += 1;
              return { done: false, value: encoder.encode(value) };
            }
            return { done: true, value: undefined };
          },
          cancel: async () => {
            if (onClosed) onClosed();
          },
        };
      },
    },
  });
  /** A stream whose first read returns `first`; the release resolver's argument becomes the second chunk. */
  impl.heldStream = (first, holder) => ({
    ok: true,
    status: 200,
    text: async () => "",
    body: {
      getReader() {
        let stage = 0;
        return {
          read: async () => {
            if (stage === 0) {
              stage = 1;
              if (first) return { done: false, value: encoder.encode(first) };
              return { done: false, value: encoder.encode("") };
            }
            if (stage === 1) {
              stage = 2;
              const text = await new Promise((resolve) => holder.push(resolve));
              if (!text) return { done: true, value: undefined };
              return { done: false, value: encoder.encode(text) };
            }
            return { done: true, value: undefined };
          },
          cancel: async () => {},
        };
      },
    },
  });
  return impl;
}

// ---------------------------------------------------------------------------------------------- fixtures

function scriptedAdapter(overrides) {
  const log = [];
  const adapter = {
    log,
    commitCb: null,
    editCb: null,
    actionCb: null,
    mountLayout: () => {
      log.push("mountLayout");
      return Promise.resolve();
    },
    mountVisualization: (occurrence, renderer) => {
      log.push("mountVisualization:" + occurrence.name + ":" + renderer.kind);
      return Promise.resolve({
        renderData: (ref) => {
          log.push("renderData:" + ref.name);
          return Promise.resolve("rendered");
        },
      });
    },
    renderParameters: (state) => {
      log.push("renderParameters:" + (state ? state.parameters.length : "null"));
      return Promise.resolve();
    },
    readSelections: () => {
      log.push("readSelections");
      return {};
    },
    onEdit: (callback) => {
      adapter.editCb = callback;
    },
    onCommit: (callback) => {
      adapter.commitCb = callback;
    },
    onAction: (callback) => {
      adapter.actionCb = callback;
    },
    renderData: () => Promise.resolve("rendered"),
    renderStatus: (occurrence, status) => {
      log.push("status:" + occurrence.name + ":" + status.state + (status.stale ? ":stale" : ""));
    },
    notify: (notification) => {
      log.push("notify:" + notification.code);
    },
    resize: () => {},
    dispose: () => {
      log.push("dispose");
    },
  };
  return Object.assign(adapter, overrides || {});
}

function configPayload(overrides) {
  return Object.assign(
    {
      configuration_id: "cfg-1",
      dashboard: { id: "d1", name: "dbr/board", version: 1, status: "RELEASED" },
      layout: { columns: 12, grid: [] },
      parameter_set: null,
      visualizations: [
        { name: "chart", renderer: { kind: "stub", version: "1" }, config: {}, bindings: {}, presentation: null, timeout_seconds: 120 },
        { name: "cells", renderer: { kind: "table", version: "1" }, config: {}, bindings: {}, presentation: null, timeout_seconds: 120 },
      ],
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

/**
 * The evaluate response EXACTLY as `EvaluateResponseJson` writes it (the server wire is
 * authoritative — the client consumes the writer's shape, never an invented one): flat definition
 * fields (`name`, `label`, `type`, `kind`, `cardinality`, `presentation.control`) beside
 * `dependents` and `state` (`value` in its WIRE type — a JSON number for INTEGER, a string for
 * BIGDECIMAL, an array for a MULTI, null unresolved — plus `origin`, `computed_default`, `reset`,
 * `hidden`, `disabled`, `options` with `{value, display_value, is_default}`, `errors`), the typed
 * `values` map, `valid`, `org`, and the runtime's extras (`overrides_applied`, `parents`,
 * `parameter_revision`).
 */
function evaluatedState(overrides) {
  return Object.assign(
    {
      id: "9b6f0b2e-0000-4000-8000-000000000001",
      name: "dbr/sets/reporting",
      version: 1,
      valid: true,
      org: { currency_symbol: "$", currency_name: "US Dollar" },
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
          state: {
            value: 2026,
            origin: "default",
            computed_default: 2026,
            reset: false,
            hidden: false,
            disabled: false,
            options: [
              { value: 2025, display_value: "2025", is_default: false },
              { value: 2026, display_value: "2026", is_default: true },
            ],
            errors: [],
          },
        },
      ],
      overrides_applied: {},
      parents: [],
      parameter_revision: 3,
    },
    overrides || {},
  );
}

async function boot(options) {
  const doc = installDom(options && options.dom);
  const fetchImpl = options && options.fetch ? options.fetch : fakeFetch();
  globalThis.fetch = fetchImpl;
  fetchImpl.otherwise("/runtime/visualizations", () => fetchImpl.stream([]));
  // The fixture's own route oracle is the controller's COMPLETE path: a client that builds a
  // different abort URL (the delivered /runtime/runtime defect, say) gets the 404 it would really
  // get, instead of being absorbed by a substring stub.
  fetchImpl.otherwise("/abort", (url) =>
    /\/runtime\/refreshes\/[^/]+\/abort$/.test(url)
      ? fetchImpl.envelope({ refresh_id: "x", status: "abort_requested" })
      : fetchImpl.error("dashboard.refresh.not_found", 404),
  );
  fetchImpl.otherwise("/runtime/parameters", () => fetchImpl.envelope((options && options.parameters) || evaluatedState()));
  fetchImpl.otherwise("/runtime/config", () => fetchImpl.envelope((options && options.config) || configPayload()));
  const adapter = (options && options.adapter) || scriptedAdapter();
  const runtime = require(runtimePath);
  // The browser gets its renderers from the adapter files' load-time registration; the tests
  // register stand-ins for the same kinds and majors when the real files are not loaded.
  const registered = runtime._internal.renderers();
  if (!registered.stub) runtime.registerRenderer({ kind: "stub", version: "1", create: () => ({ renderData: () => Promise.resolve("rendered") }) });
  if (!registered.table) runtime.registerRenderer({ kind: "table", version: "1", create: () => ({ renderData: () => Promise.resolve("rendered") }) });
  const container = doc.createElement("div");
  // `composite: true` boots with the FIRST-PARTY adapter (its controls, its readSelections) bound
  // to the boot's own container — the real composite under the runtime's real state machine.
  let instanceAdapter = adapter;
  if (options && options.composite) {
    instanceAdapter = runtime.adapters(container);
  }
  const instance = runtime.init({
    server: { baseUrl: (options && options.baseUrl) || "", credentials: (options && options.credentials) || "session" },
    dashboard: { id: "d1", version: "released" },
    container,
    adapter: instanceAdapter,
    options: Object.assign({ renderTimeoutMs: 200 }, options && options.initOptions),
  });
  await instance.ready;
  return { instance, adapter: instanceAdapter, fetch: fetchImpl, doc, container, runtime };
}

// ------------------------------------------------------------------------------------------------- tests

test("init refuses an adapter missing any required function, naming it", () => {
  installDom();
  try {
    const runtime = require(runtimePath);
    for (const name of runtime._internal.REQUIRED_ADAPTER_FUNCTIONS) {
      const adapter = scriptedAdapter();
      delete adapter[name];
      assert.throws(
        () =>
          runtime.init({
            server: { baseUrl: "", credentials: "session" },
            dashboard: { id: "d", version: "released" },
            container: fakeElement("div"),
            adapter,
          }),
        (error) => error.code === "adapter.missing_function" && error.details.missing === name,
        "missing " + name + " was accepted",
      );
    }
  } finally {
    uninstallDom();
  }
});

test("init refuses a numeric version, bad credentials and a twice-mounted container", () => {
  installDom();
  try {
    const runtime = require(runtimePath);
    const container = fakeElement("div");
    const base = () => ({
      server: { baseUrl: "", credentials: "session" },
      dashboard: { id: "d", version: "released" },
      container,
      adapter: scriptedAdapter(),
    });
    assert.throws(() => runtime.init({ ...base(), dashboard: { id: "d", version: "3" } }), (e) => e.code === "init.version_unsupported");
    assert.throws(() => runtime.init({ ...base(), dashboard: { id: "d", version: 0 } }), (e) => e.code === "init.version_unsupported");
    // #369: a positive INTEGER names the draft preview's version and is admitted — the number
    // the first refusal here used to refuse.
    assert.doesNotThrow(() => {
      const draft = runtime.init({ ...base(), dashboard: { id: "d", version: 3 } });
      draft.dispose();
    });
    assert.throws(() => runtime.init({ ...base(), server: { baseUrl: "", credentials: "bearer" } }), (e) => e.code === "init.invalid");
    const instance = runtime.init(base());
    assert.throws(() => runtime.init(base()), (e) => e.name === "DashboardAlreadyMounted");
    instance.dispose();
    // After disposal the container is unmarked: a fresh init is legitimate.
    assert.doesNotThrow(() => runtime.init(base()));
  } finally {
    uninstallDom();
  }
});

test("bootstrap runs in the barrier's order, and a parameter-free board skips the parameters call", async () => {
  const { adapter, fetch } = await boot({
    config: configPayload({
      parameter_set: { name: "dbr/sets/reporting", version: 1 },
    }),
  });
  const order = (marker) => adapter.log.indexOf(marker);
  assert.ok(order("mountLayout") !== -1 && order("renderParameters:1") !== -1, adapter.log.join("|"));
  assert.ok(
    order("mountLayout") < order("renderParameters:1") && order("renderParameters:1") < order("mountVisualization:chart:stub"),
    "layout → parameters → placeholders, in that order: " + adapter.log.join("|"),
  );
  assert.deepEqual(
    fetch.calls.map((call) => call.url.replace(/^.*\/api/, "/api")).slice(0, 2),
    ["/api/v1/dashboards/d1/runtime/config", "/api/v1/dashboards/d1/runtime/parameters"],
  );

  const parameterFree = fakeFetch();
  const { adapter: freeAdapter } = await boot({ fetch: parameterFree });
  assert.ok(!freeAdapter.log.some((line) => line.startsWith("renderParameters")), "a parameter-free board rendered parameters");
  assert.ok(!parameterFree.calls.some((call) => call.url.includes("/runtime/parameters")), "a parameter-free board called the parameters route");
});

test("the initial action fires once ready, with the action's own scope and targets", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", () => fetchImpl.stream([]));
  const config = configPayload({
    parameter_set: { name: "dbr/sets/reporting", version: 1 },
    actions: [{ name: "refresh_cells", type: "refresh", scope: "targets", targets: ["cells"], initial: true }],
  });
  const { instance } = await boot({ fetch: fetchImpl, config });
  await new Promise((resolve) => setTimeout(resolve, 10));
  const streamCall = fetchImpl.calls.find((call) => call.url.includes("/runtime/visualizations"));
  assert.ok(streamCall, "the initial action opened a stream");
  const body = JSON.parse(streamCall.init.body);
  assert.equal(body.scope, "targets");
  assert.deepEqual(body.targets, ["cells"]);
  assert.match(body.refresh_id, /^[0-9a-f-]{36}$/);
  assert.equal(body.parameter_revision, 3);
  assert.equal(body.configuration_id, "cfg-1");
  assert.ok(instance);
});

test("freshness: an old refresh finishing after a newer one owns only the targets nothing newer claimed", async () => {
  const fetchImpl = fakeFetch();
  const holders = [];
  fetchImpl.on("/runtime/visualizations", () => {
    const holder = [];
    holders.push(holder);
    return fetchImpl.heldStream(null, holder);
  });
  const { instance, adapter } = await boot({ fetch: fetchImpl });
  const r1 = await instance.refresh({ scope: "targets", targets: ["chart", "cells"] });
  const r2 = await instance.refresh({ scope: "targets", targets: ["cells"] });
  await new Promise((resolve) => setTimeout(resolve, 10));
  assert.equal(holders.length, 2, "two streams opened");
  // Stream 1 (R1) releases: data for chart (still owned), data for cells (superseded by R2), completion.
  holders[0][0](
    fetchImpl.frame("visualization_data", { refresh_id: r1, name: "chart", type: "visualization", bindings: {}, rows: 1, bytes: 4 }) +
      fetchImpl.frame("visualization_data", { refresh_id: r1, name: "cells", type: "visualization", bindings: {}, rows: 1, bytes: 4 }) +
      fetchImpl.frame("refresh_completed", {
        refresh_id: r1,
        status: "COMPLETED",
        targets: { chart: { outcome: "ok" }, cells: { outcome: "ok" } },
      }),
  );
  await new Promise((resolve) => setTimeout(resolve, 40));
  holders[1][0](
    fetchImpl.frame("refresh_completed", { refresh_id: r2, status: "COMPLETED", targets: { cells: { outcome: "ok" } } }),
  );
  await new Promise((resolve) => setTimeout(resolve, 40));

  const renders = adapter.log.filter((line) => line.startsWith("renderData:"));
  assert.deepEqual(renders, ["renderData:chart"], "R1's data for cells (owned by R2) must not render: " + adapter.log.join("|"));
  assert.ok(adapter.log.includes("status:chart:success"), adapter.log.join("|"));
  assert.ok(!adapter.log.includes("status:cells:success"), "R1's completion must not publish cells: " + adapter.log.join("|"));
});

test("a completed target's REAL wire outcome 'ok' never errors a rendered target; outcome 'error' still does", async () => {
  const fetchImpl = fakeFetch();
  let nextOutcome = { outcome: "ok", rows: 1, bytes: 4 };
  let withData = true;
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    const frames = withData
      ? [
          fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", bindings: { x: [1] }, rows: 1, bytes: 4 }),
          fetchImpl.frame("refresh_completed", { refresh_id: refreshId, status: "COMPLETED", targets: { chart: nextOutcome } }),
        ]
      : [fetchImpl.frame("refresh_completed", { refresh_id: refreshId, status: "PARTIAL", targets: { chart: nextOutcome } })];
    return fetchImpl.stream(frames);
  });
  const { instance, adapter } = await boot({ fetch: fetchImpl });
  // The data frame rendered; completion's "ok" — the REAL wire's delivered-data outcome
  // (RefreshJob's TargetOutcome) — must leave the success standing, never error the target.
  await instance.refresh({ scope: "targets", targets: ["chart"] });
  await new Promise((resolve) => setTimeout(resolve, 30));
  assert.ok(adapter.log.includes("status:chart:success"), adapter.log.join("|"));
  assert.ok(!adapter.log.includes("status:chart:error"), "outcome 'ok' must not error the target: " + adapter.log.join("|"));
  // The negative control: an outcome 'error' completion DOES set the error state (the reason code's
  // ride-along is pinned by the hung-render test's own renderStatus override).
  withData = false;
  nextOutcome = { outcome: "error", stage: "transform", reason: { code: "transform.failed" } };
  await instance.refresh({ scope: "targets", targets: ["chart"] });
  await new Promise((resolve) => setTimeout(resolve, 30));
  assert.ok(adapter.log.includes("status:chart:error"), adapter.log.join("|"));
});

test("a no-data status frame sets no-data and sends no renderData", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    return fetchImpl.stream([fetchImpl.frame("visualization_status", { refresh_id: refreshId, name: "chart", type: "visualization", state: "no-data" })]);
  });
  const { instance, adapter } = await boot({ fetch: fetchImpl });
  await instance.refresh({ scope: "targets", targets: ["chart"] });
  await new Promise((resolve) => setTimeout(resolve, 20));
  assert.ok(adapter.log.includes("status:chart:no-data"), adapter.log.join("|"));
  assert.ok(!adapter.log.some((line) => line.startsWith("renderData:")), "no data frame, no render: " + adapter.log.join("|"));
});

test("a data frame renders, shows success, then settles to ready without a new status event", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    return fetchImpl.stream([
      fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", bindings: { "data[0].x": [1, 2] }, rows: 2, bytes: 16 }),
    ]);
  });
  const { instance, adapter, runtime } = await boot({ fetch: fetchImpl });
  // #536 — the settle runs on an injected clock, so the case ticks the runtime's own constant
  // (never a literal or a real wait): one tick short of SUCCESS_SETTLE_MS the card is still green.
  const clock = manualClock();
  instance._env.setTimeout = clock.setTimeout;
  instance._env.clearTimeout = clock.clearTimeout;
  await instance.refresh({ scope: "targets", targets: ["chart"] });
  await new Promise((resolve) => setTimeout(resolve, 20));
  assert.ok(adapter.log.includes("renderData:chart"), adapter.log.join("|"));
  assert.ok(adapter.log.includes("status:chart:success"), adapter.log.join("|"));
  clock.tick(runtime._internal.SUCCESS_SETTLE_MS - 1);
  assert.ok(!adapter.log.includes("status:chart:ready"), "still success one tick early: " + adapter.log.join("|"));
  clock.tick(1);
  assert.ok(adapter.log.includes("status:chart:ready"), "success settles to ready: " + adapter.log.join("|"));
});

// #852 — the runtime's only data call: the mounted handle gets (occurrenceRef, rows, bindings),
// `rows` the frame's row COUNT and `bindings` its columnar {path: [values]}; nothing else.
test("#852: a data frame calls the mounted handle's renderData with exactly (occurrenceRef, rows, bindings)", async () => {
  let args = null;
  let mountedOccurrence = null;
  const adapter = scriptedAdapter({
    mountVisualization: (occurrence) => {
      if (occurrence.name === "chart") mountedOccurrence = occurrence;
      return Promise.resolve({
        renderData: function () {
          if (occurrence.name === "chart") args = Array.from(arguments);
          return Promise.resolve("rendered");
        },
      });
    },
  });
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    return fetchImpl.stream([
      fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", bindings: { x: [1, 2, 3] }, rows: 3, bytes: 24 }),
    ]);
  });
  const { instance } = await boot({ fetch: fetchImpl, adapter });
  try {
    await instance.refresh({ scope: "targets", targets: ["chart"] });
    await new Promise((resolve) => setTimeout(resolve, 20));
    assert.ok(mountedOccurrence, "the chart occurrence mounted");
    assert.deepEqual(args, [{ name: "chart", type: "visualization", occurrence: mountedOccurrence }, 3, { x: [1, 2, 3] }]);
  } finally {
    instance.dispose();
  }
});

/** A hand-driven setTimeout for the instance's `_env`: `tick(ms)` fires every timer due by then, in order. */
function manualClock() {
  let now = 0;
  let nextId = 1;
  const pending = new Map();
  return {
    setTimeout(fn, ms) {
      const id = nextId++;
      pending.set(id, { fn, at: now + (ms || 0) });
      return id;
    },
    clearTimeout(id) {
      pending.delete(id);
    },
    tick(ms) {
      const until = now + ms;
      for (;;) {
        const due = [...pending.entries()].filter(([, t]) => t.at <= until).sort((a, b) => a[1].at - b[1].at)[0];
        if (!due) break;
        pending.delete(due[0]);
        now = due[1].at;
        due[1].fn();
      }
      now = until;
    },
  };
}

test("a rejecting renderer logs one bounded diagnostic with its occurrence, code, message and stack", async (t) => {
  const calls = t.mock.method(console, "error", () => {});
  const failure = new Error("renderer could not draw");
  const adapter = scriptedAdapter({
    mountVisualization: () => Promise.resolve({ renderData: () => Promise.reject(failure) }),
  });
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    return fetchImpl.stream([fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "chart", rows: 1, bindings: {} })]);
  });
  const { instance } = await boot({ adapter, fetch: fetchImpl });
  await instance.refresh({ scope: "targets", targets: ["chart"] });
  await untilRuntime(() => adapter.log.includes("status:chart:error"));
  assert.equal(calls.mock.callCount(), 1);
  // D2b — the diagnostic is one `log` entry, `{ level, code, message }`, written through the seam's default console.
  const entry = calls.mock.calls[0].arguments[0];
  assert.equal(entry.level, "error");
  assert.equal(entry.code, "render.failed");
  assert.ok(entry.message.includes("renderer could not draw"));
  assert.ok(entry.message.includes("dashboard-runtime.test.mjs"));
  assert.ok(entry.message.split("\n").length <= 4);
  assert.ok(adapter.log.includes("notify:render.failed"));
  instance.dispose();
});

test("a hung renderer hits the render deadline and reports error with the render code", async () => {
  const hungAdapter = scriptedAdapter({
    mountVisualization: (occurrence) =>
      Promise.resolve({
        renderData: () => new Promise(() => {}), // never settles — the deadline must
      }),
  });
  hungAdapter.renderStatus = (occurrence, status) =>
    hungAdapter.log.push("status:" + occurrence.name + ":" + status.state + (status.reason ? ":" + status.reason.code : ""));
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    return fetchImpl.stream([fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", bindings: { x: [1] }, rows: 1, bytes: 4 })]);
  });
  const { instance } = await boot({ fetch: fetchImpl, adapter: hungAdapter, initOptions: { renderTimeoutMs: 30 } });
  await instance.refresh({ scope: "targets", targets: ["chart"] });
  await new Promise((resolve) => setTimeout(resolve, 80));
  assert.ok(hungAdapter.log.includes("status:chart:error:render.timeout"), hungAdapter.log.join("|"));
  assert.ok(hungAdapter.log.includes("notify:render.failed"));
});

test("the parameter lock refuses actions while pending, releases on the deadline, and a late response is superseded", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/parameters", (url, init) => {
    if (JSON.parse(init.body).intent === "bootstrap") return fetchImpl.envelope(evaluatedState());
    return new Promise(() => {}); // the attempt under test never answers — its deadline must
  });
  const { instance, adapter } = await boot({ fetch: fetchImpl });
  instance._config.timeouts.parameter_lock_seconds = 0.05;
  const attempt = instance._evaluateParameters("parent_change");
  attempt.catch(() => {});
  await new Promise((resolve) => setTimeout(resolve, 5));
  await assert.rejects(() => instance.refresh({ scope: "all" }), (error) => error.code === "actions.locked");
  await assert.rejects(() => instance.reset(), (error) => error.code === "actions.locked");
  await new Promise((resolve) => setTimeout(resolve, 90));
  assert.ok(adapter.log.includes("notify:parameters.lock_timeout"), adapter.log.join("|"));
  assert.ok(!instance._lock, "the deadline released the lock");
  const rendersBefore = adapter.log.filter((line) => line.startsWith("renderParameters")).length;
  await new Promise((resolve) => setTimeout(resolve, 20));
  assert.equal(
    adapter.log.filter((line) => line.startsWith("renderParameters")).length,
    rendersBefore,
    "a superseded attempt renders nothing (the response never even arrived here, and none is awaited)",
  );
});

test("a response arriving after its attempt expired changes nothing", async () => {
  const fetchImpl = fakeFetch();
  let answerLate;
  fetchImpl.on("/runtime/parameters", (url, init) => {
    if (JSON.parse(init.body).intent === "bootstrap") return fetchImpl.envelope(evaluatedState());
    return new Promise((resolve) => {
      answerLate = () => resolve(fetchImpl.envelope(evaluatedState({ parameter_revision: 77 })));
    });
  });
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  instance._config.timeouts.parameter_lock_seconds = 0.05;
  const doomed = instance._evaluateParameters("retry");
  doomed.catch(() => {});
  await new Promise((resolve) => setTimeout(resolve, 90)); // the deadline fires
  const rendersBefore = adapter.log.filter((line) => line.startsWith("renderParameters")).length;
  answerLate();
  await new Promise((resolve) => setTimeout(resolve, 20));
  assert.equal(adapter.log.filter((line) => line.startsWith("renderParameters")).length, rendersBefore, "the late response was superseded");
  await assert.rejects(() => doomed, (error) => error.code === "parameters.superseded");
  assert.equal(instance._parameters.parameter_revision, 3, "the applied state is unchanged");
});

test("the lock stays held while the accepted render is pending: actions refuse, then it releases on the render's resolve", async () => {
  const fetchImpl = fakeFetch();
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  // The host's render is a CONTROLLED promise: the accepted response arrives, but the host has
  // not applied it yet — the gate must stay shut through that whole window (§5.6's order).
  let releaseRender;
  const originalRender = adapter.renderParameters;
  adapter.renderParameters = (state) => {
    const pending = new Promise((resolve) => {
      releaseRender = resolve;
    });
    adapter.log.push("renderParameters:" + (state ? state.parameters.length : "null"));
    return pending;
  };
  const evaluation = instance._evaluateParameters("parent_change");
  await new Promise((resolve) => setTimeout(resolve, 10)); // the response arrived; the render is pending
  assert.ok(instance._lock, "the lock is HELD while the render is pending");
  await assert.rejects(() => instance.refresh({ scope: "all" }), (error) => error.code === "actions.locked");
  await assert.rejects(() => instance.reset(), (error) => error.code === "actions.locked");
  assert.equal(instance._parameters.parameter_revision, 3, "committed state is not installed before the render resolves");
  releaseRender();
  await evaluation;
  assert.equal(instance._lock, null, "the gate released only after the render");
  assert.equal(instance._parameters.parameter_revision, 3, "the accepted state was installed after the render");
  await instance.refresh({ scope: "all" }); // actions flow again
  adapter.renderParameters = originalRender;
});

test("a deadline firing mid-render releases the gate; the late render installs nothing and a NEWER attempt owns the lock", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/parameters", (url, init) => {
    if (JSON.parse(init.body).intent === "bootstrap") return fetchImpl.envelope(evaluatedState());
    return fetchImpl.envelope(evaluatedState({ parameter_revision: 8 }));
  });
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  instance._config.timeouts.parameter_lock_seconds = 0.05;
  let releaseDoomed;
  const originalRender = adapter.renderParameters;
  adapter.renderParameters = () => new Promise((resolve) => { releaseDoomed = resolve; });
  const doomed = instance._evaluateParameters("parent_change");
  doomed.catch(() => {});
  await new Promise((resolve) => setTimeout(resolve, 90)); // the deadline fires DURING the pending render
  assert.ok(adapter.log.includes("notify:parameters.lock_timeout"), adapter.log.join("|"));
  assert.equal(instance._lock, null, "the deadline released the gate mid-render");
  // A newer attempt acquires the freed lock and completes normally.
  adapter.renderParameters = originalRender;
  const newer = await instance._evaluateParameters("retry");
  assert.equal(newer.parameter_revision, 8, "the newer attempt applied its state");
  assert.equal(instance._parameters.parameter_revision, 8);
  // The OLD attempt's render resolves late: no runtime state changes, no newer lock released.
  const rendersBefore = adapter.log.filter((line) => line.startsWith("renderParameters")).length;
  releaseDoomed();
  await new Promise((resolve) => setTimeout(resolve, 10));
  assert.equal(adapter.log.filter((line) => line.startsWith("renderParameters")).length, rendersBefore, "the late render rendered nothing more");
  await assert.rejects(() => doomed, (error) => error.code === "parameters.superseded");
  assert.equal(instance._parameters.parameter_revision, 8, "the newer attempt's state stands");
  assert.equal(instance._lock, null, "the late render released nothing it did not own");
});

test("an overdue RESPONSE is refused by the absolute clock before its timer callback runs", async () => {
  const fetchImpl = fakeFetch();
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  // The injected clock jumps PAST the attempt's deadline (30 s lock, start 1000) inside the fetch,
  // and the timer's callback NEVER fires (the stub registers it and drops it): only the admission
  // check's absolute-clock reading can refuse this response. Timer-first acceptance is the defect.
  let clock = 1000;
  instance._env.now = () => clock;
  instance._env.setTimeout = () => 1;
  instance._env.clearTimeout = () => {};
  fetchImpl.on("/runtime/parameters", () => {
    clock = 1000 + 60 * 1000;
    return fetchImpl.envelope(evaluatedState({ parameter_revision: 77 }));
  });
  try {
    await assert.rejects(instance._evaluateParameters("retry"), (error) => error.code === "parameters.superseded");
    assert.equal(instance._parameters.parameter_revision, 3, "the overdue response installed nothing");
    assert.equal(instance._lock, null, "the overdue attempt released the gate");
    assert.ok(adapter.log.includes("notify:parameters.lock_timeout"), adapter.log.join("|"));
    assert.equal(
      adapter.log.filter((line) => line === "notify:parameters.lock_timeout").length,
      1,
      "the expiry published exactly once (the timer firing later is a no-op)",
    );
    assert.equal(
      adapter.log.filter((line) => line.startsWith("renderParameters:")).length,
      1,
      "only the bootstrap's render ran — the overdue response never reached the adapter",
    );
  } finally {
    instance.dispose();
  }
});

test("an overdue RENDER is refused by the absolute clock before it can commit, and a newer lock stands", async () => {
  const fetchImpl = fakeFetch();
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  let clock = 1000;
  instance._env.now = () => clock;
  instance._env.setTimeout = () => 1;
  instance._env.clearTimeout = () => {};
  fetchImpl.on("/runtime/parameters", () => fetchImpl.envelope(evaluatedState({ parameter_revision: 77 })));
  // The response arrives IN TIME; the held render's resolution is what jumps the clock past the
  // deadline. The commit must refuse before installing anything.
  let releaseDoomed;
  const originalRender = adapter.renderParameters;
  adapter.renderParameters = (state) => {
    adapter.log.push("renderParameters:" + (state ? state.parameters.length : "null"));
    return new Promise((resolve) => {
      releaseDoomed = () => {
        clock = 1000 + 60 * 1000;
        resolve();
      };
    });
  };
  const appliedBefore = adapter.log.filter((line) => line === "notify:parameters.applied").length;
  try {
    const doomed = instance._evaluateParameters("retry");
    doomed.catch(() => {});
    await new Promise((resolve) => setTimeout(resolve, 10)); // the response arrived; the render is held
    assert.ok(instance._lock, "the render is pending under its lock");
    releaseDoomed();
    await new Promise((resolve) => setTimeout(resolve, 10));
    await assert.rejects(() => doomed, (error) => error.code === "parameters.superseded");
    assert.equal(instance._parameters.parameter_revision, 3, "the overdue render installed nothing");
    assert.equal(instance._lock, null, "the overdue attempt freed the gate");
    assert.equal(adapter.log.filter((line) => line === "notify:parameters.lock_timeout").length, 1, "the expiry published exactly once");
    assert.equal(
      adapter.log.filter((line) => line === "notify:parameters.applied").length,
      appliedBefore,
      "no applied outcome for an overdue render",
    );
    // The freed gate serves a NEWER attempt; the old rejection changes nothing further — no newer
    // lock is cleared, no newer state clobbered.
    adapter.renderParameters = originalRender;
    const newer = await instance._evaluateParameters("parent_change");
    assert.equal(newer.parameter_revision, 77, "the newer attempt applied its state");
    assert.equal(instance._lock, null);
    await assert.rejects(() => doomed, (error) => error.code === "parameters.superseded", "the old rejection is stable");
    assert.equal(instance._parameters.parameter_revision, 77, "the newer state stands");
  } finally {
    instance.dispose();
  }
});

test("the deadline boundary is inclusive: arrivals exactly at and just before the deadline are admitted", async () => {
  const fetchImpl = fakeFetch();
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  let clock = 1000; // every attempt below starts here, so its deadline is 31000
  let arrival = null; // the clock value the fetch answers at, offset from the attempt's start
  instance._env.now = () => clock;
  instance._env.setTimeout = () => 1;
  instance._env.clearTimeout = () => {};
  fetchImpl.on("/runtime/parameters", () => {
    if (arrival !== null) clock = 1000 + arrival;
    return fetchImpl.envelope(evaluatedState({ parameter_revision: 5 }));
  });
  try {
    // JUST BEFORE the deadline: admitted, gate released.
    arrival = 30 * 1000 - 1;
    const before = await instance._evaluateParameters("parent_change");
    assert.equal(before.parameter_revision, 5);
    assert.equal(instance._lock, null);
    // EXACTLY at the deadline: still admitted — the boundary is inclusive; strictly after is not.
    clock = 1000;
    arrival = 30 * 1000;
    const exactly = await instance._evaluateParameters("parent_change");
    assert.equal(exactly.parameter_revision, 5);
    assert.equal(instance._lock, null);
    // One millisecond after: refused by the absolute clock alone.
    clock = 1000;
    arrival = 30 * 1000 + 1;
    await assert.rejects(instance._evaluateParameters("parent_change"), (error) => error.code === "parameters.superseded");
    assert.equal(instance._lock, null);
    assert.equal(instance._parameters.parameter_revision, 5, "the overdue attempt installed nothing");
    assert.ok(adapter.log.includes("notify:parameters.lock_timeout"), adapter.log.join("|"));
  } finally {
    instance.dispose();
  }
});

test("a render resolving exactly at the deadline still commits - the commit boundary is inclusive", async () => {
  const fetchImpl = fakeFetch();
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  let clock = 1000;
  instance._env.now = () => clock;
  instance._env.setTimeout = () => 1;
  instance._env.clearTimeout = () => {};
  const originalRender = adapter.renderParameters;
  adapter.renderParameters = (state) => {
    adapter.log.push("renderParameters:" + (state ? state.parameters.length : "null"));
    clock = 1000 + 30 * 1000; // exactly the attempt's deadline at the moment of resolution
    return Promise.resolve();
  };
  try {
    const applied = await instance._evaluateParameters("parent_change");
    assert.equal(applied.parameter_revision, 3, "the exactly-at-deadline render was admitted");
    assert.equal(instance._parameters.parameter_revision, 3);
    assert.equal(instance._lock, null);
    assert.ok(adapter.log.includes("notify:parameters.applied"), adapter.log.join("|"));
  } finally {
    adapter.renderParameters = originalRender;
    instance.dispose();
  }
});

test("a rejected render releases the gate and publishes a recoverable host-render failure", async () => {
  const fetchImpl = fakeFetch();
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  adapter.renderParameters = () => Promise.reject(new Error("the host's DOM exploded"));
  await assert.rejects(() => instance._evaluateParameters("parent_change"), (error) => error.code === "parameters.render_failed");
  assert.equal(instance._lock, null, "the rejected render released the lock");
  assert.ok(adapter.log.includes("notify:parameters.render_failed"), adapter.log.join("|"));
  // ...and a retry (a fresh attempt with the same host) can succeed again.
  adapter.renderParameters = (state) => {
    adapter.log.push("renderParameters:" + (state ? state.parameters.length : "null"));
    return Promise.resolve();
  };
  const applied = await instance._evaluateParameters("retry");
  assert.equal(applied.parameter_revision, 3);
});

test("a SYNCHRONOUS throw from renderParameters follows the same bounded path", async () => {
  const fetchImpl = fakeFetch();
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  adapter.renderParameters = () => {
    throw new Error("thrown, not rejected");
  };
  await assert.rejects(() => instance._evaluateParameters("parent_change"), (error) => error.code === "parameters.render_failed");
  assert.equal(instance._lock, null, "a synchronous throw released the lock");
  assert.ok(adapter.log.includes("notify:parameters.render_failed"), adapter.log.join("|"));
});

test("an invalid state refuses submission until a commit's re-evaluation restores validity", async () => {
  const fetchImpl = fakeFetch();
  let answer;
  fetchImpl.on("/runtime/parameters", (url, init) => {
    const intent = JSON.parse(init.body).intent;
    if (intent === "bootstrap") return fetchImpl.envelope(evaluatedState());
    return new Promise((resolve) => {
      answer = (payload) => resolve(fetchImpl.envelope(payload));
    });
  });
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  // The server answers an evaluation whose parameter carries an error: valid false (a 200 —
  // per-parameter errors ride state.errors).
  const broken = evaluatedState({
    valid: false,
    values: { year: null },
    parameter_revision: 5,
  });
  broken.parameters[0].state.value = null;
  broken.parameters[0].state.errors = [{ code: "parameter.evaluate.required", message: "a value is required", details: {} }];
  const firstBroken = instance._evaluateParameters("parent_change");
  firstBroken.catch(() => {});
  await new Promise((resolve) => setTimeout(resolve, 0)); // the fetch (and its answer slot) is live
  answer(broken);
  await new Promise((resolve) => setTimeout(resolve, 20));
  assert.equal(instance._parameters.valid, false);
  await assert.rejects(() => instance.refresh({ scope: "all" }), (error) => error.code === "parameters.invalid");
  await assert.rejects(() => instance.reset(), (error) => error.code === "parameters.invalid");
  // The commit gesture re-evaluates (the way back to validity) and a valid answer reopens the gate.
  const fixed = evaluatedState({ parameter_revision: 6 });
  adapter.commitCb({ name: "year", type: "parameter" });
  await new Promise((resolve) => setTimeout(resolve, 0)); // the commit's evaluation fetch is live
  answer(fixed);
  await new Promise((resolve) => setTimeout(resolve, 20));
  assert.equal(instance._parameters.valid, true, "the commit's re-evaluation restored a valid state");
  await instance.refresh({ scope: "all" });
});

test("abort invalidates locally at once, posts the COMPLETE controller path in session and proxy modes, and a 404 is idempotent", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", () => fetchImpl.stream([]));
  const { instance, adapter } = await boot({ fetch: fetchImpl, dom: { cookie: "dp_csrf=tok%20123" } });
  const refreshId = await instance.refresh({ scope: "all" });
  const outcome = await instance.abort(refreshId);
  assert.deepEqual(outcome, { abort_requested: true });
  assert.ok(adapter.log.includes("status:chart:abort"), adapter.log.join("|"));
  assert.ok(adapter.log.includes("status:cells:abort"));
  // The route oracle is the COMPLETE path — the controller's ONE runtime segment
  // (DashboardRuntimeController §8.4), the method and the body, never a substring stub.
  const abortCall = fetchImpl.calls.find((call) => call.init.method === "POST" && call.url.endsWith("/abort"));
  assert.ok(abortCall, "an abort POST happened");
  assert.equal(abortCall.url, "/api/v1/dashboards/d1/runtime/refreshes/" + refreshId + "/abort");
  assert.equal(abortCall.init.credentials, "same-origin");
  assert.ok(abortCall.init.headers["DP-CSRF-Token"], "session mode sends the csrf header");
  assert.equal(JSON.parse(abortCall.init.body).instance_id, instance._instanceId);
  // A second abort (the refresh already ended locally) is a no-op that sends nothing.
  const callsBefore = fetchImpl.calls.length;
  await instance.abort(refreshId);
  assert.equal(fetchImpl.calls.length, callsBefore);
  // A 404 from the server (already finished server-side) publishes nothing.
  fetchImpl.on("/abort", () => fetchImpl.error("dashboard.refresh.not_found", 404));
  const second = await instance.refresh({ scope: "all" });
  const notificationsBefore = adapter.log.filter((line) => line.startsWith("notify:")).length;
  await instance.abort(second);
  assert.equal(adapter.log.filter((line) => line.startsWith("notify:")).length, notificationsBefore, "a 404 abort is the finished-refresh idempotence");
});

test("a 202 abort acks with the requested reason and the ABORTED terminal frame closes the refresh honestly", async () => {
  const fetchImpl = fakeFetch();
  const holders = [];
  fetchImpl.on("/runtime/visualizations", () => {
    const holder = [];
    holders.push(holder);
    return fetchImpl.heldStream(null, holder);
  });
  const statusLog = [];
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    adapter: scriptedAdapter({
      renderStatus: (occurrence, status) => {
        statusLog.push("status:" + occurrence.name + ":" + status.state + ":reason:" + (status.reason && status.reason.code ? status.reason.code : "null"));
      },
    }),
  });
  const refreshId = await instance.refresh({ scope: "all" });
  await new Promise((resolve) => setTimeout(resolve, 10));

  const outcome = await instance.abort(refreshId);
  assert.deepEqual(outcome, { abort_requested: true });
  assert.equal(instance._refreshes[refreshId].abortAcked, true, "a 202 means explicit cancellation was recorded");
  assert.equal(instance._refreshes[refreshId].ended, false, "the click does not declare the refresh ended - the server's terminal frame does");
  // The optimistic chips carry the honest reason: REQUESTED, not confirmed-yet, never presented as done.
  assert.ok(statusLog.includes("status:chart:abort:reason:abort.requested"), statusLog.join("|"));

  // The server's own terminal frame decides: ABORTED, with the abort outcome per target.
  holders[0][0](
    fetchImpl.frame("refresh_completed", {
      refresh_id: refreshId,
      status: "ABORTED",
      targets: { chart: { outcome: "abort" }, cells: { outcome: "abort" } },
    }),
  );
  await new Promise((resolve) => setTimeout(resolve, 30));
  assert.ok(adapter.log.find((line) => line.startsWith("notify:refresh.aborted")), adapter.log.join("|"));
  assert.equal(instance._refreshes[refreshId].ended, true, "the terminal frame ended the refresh");
});

test("an abort followed by a dropped stream leaves no chip stuck on abort: the targets are pending, stale, with Retry", async () => {
  // #356 moved the end of a refresh from the click to the server's terminal frame — so a stream that drops
  // AFTER the click must treat the "abort" chips as the still-pending targets they are (merge follow-up).
  const fetchImpl = fakeFetch();
  const holders = [];
  fetchImpl.on("/runtime/visualizations", () => {
    const holder = [];
    holders.push(holder);
    return fetchImpl.heldStream(null, holder);
  });
  const { instance, adapter } = await boot({ fetch: fetchImpl });
  const refreshId = await instance.refresh({ scope: "all" });
  await new Promise((resolve) => setTimeout(resolve, 10));
  const outcome = await instance.abort(refreshId);
  assert.deepEqual(outcome, { abort_requested: true });

  holders[0][0](""); // the stream ends with no terminal frame: a connection loss
  await new Promise((resolve) => setTimeout(resolve, 40));

  const disconnected = adapter.log.find((line) => line.startsWith("notify:transport.disconnected"));
  assert.ok(disconnected, adapter.log.join("|"));
  assert.ok(adapter.log.includes("status:chart:ready:stale"), "the abort chip became a stale pending target: " + adapter.log.join("|"));
  assert.ok(adapter.log.includes("status:cells:ready:stale"), adapter.log.join("|"));
  assert.equal(instance._occurrences.chart.status, "ready", "no occurrence is left in the abort state");
  assert.equal(instance._occurrences.cells.status, "ready");
  const retry = await instance.recover("retry");
  assert.ok(retry && retry !== refreshId, "Retry is on offer and mints a fresh refresh id");
});

test("a 404 abort is not an ack: the chips say not-confirmed, nothing publishes, and the intent may be asked again", async () => {
  const fetchImpl = fakeFetch();
  const holders = [];
  fetchImpl.on("/runtime/visualizations", () => {
    const holder = [];
    holders.push(holder);
    return fetchImpl.heldStream(null, holder);
  });
  fetchImpl.on("/abort", () => fetchImpl.error("dashboard.refresh.not_found", 404));
  const statusLog = [];
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    adapter: scriptedAdapter({
      renderStatus: (occurrence, status) => {
        statusLog.push("status:" + occurrence.name + ":" + status.state + ":reason:" + (status.reason && status.reason.code ? status.reason.code : "null"));
      },
    }),
  });
  const refreshId = await instance.refresh({ scope: "all" });
  await new Promise((resolve) => setTimeout(resolve, 10));
  const notificationsBefore = adapter.log.filter((line) => line.startsWith("notify:")).length;

  const outcome = await instance.abort(refreshId);
  assert.deepEqual(outcome, { abort_requested: false });
  assert.equal(instance._refreshes[refreshId].abortAcked, false, "a 404 recorded NO cancellation");
  assert.equal(instance._refreshes[refreshId].ended, false);
  assert.ok(statusLog.includes("status:chart:abort:reason:abort.not_confirmed"), statusLog.join("|"));
  assert.equal(
    adapter.log.filter((line) => line.startsWith("notify:")).length,
    notificationsBefore,
    "the finished-refresh idempotence still publishes nothing",
  );

  // And because nothing was recorded, the abort can be asked again while the refresh is still live:
  // a second call POSTs once more (the first click rendered, the 404 un-rendered, nothing locked).
  const callsBefore = fetchImpl.calls.length;
  await instance.abort(refreshId);
  assert.equal(fetchImpl.calls.length, callsBefore + 1, "an unconfirmed abort does not lock the intent away");

  // The refresh went on server-side and its real outcome was delivered: the unconfirmed abort chip
  // yields to the terminal frame's truth — a target the server reported ok was never server-aborted.
  holders[0][0](
    fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", bindings: { x: [1] }, rows: 1, bytes: 4 }) +
      fetchImpl.frame("refresh_completed", {
        refresh_id: refreshId,
        status: "COMPLETED",
        targets: { chart: { outcome: "ok" }, cells: { outcome: "error", stage: "source", reason: { code: "source.failed" } } },
      }),
  );
  await new Promise((resolve) => setTimeout(resolve, 30));
  assert.ok(statusLog.includes("status:chart:success:reason:null"), "the ok outcome restores the delivered state: " + statusLog.join("|"));
  assert.ok(statusLog.includes("status:cells:error:reason:source.failed"), statusLog.join("|"));
  // The terminal frame ended the refresh: an abort of an ended refresh is the local no-op it always was.
  const after = fetchImpl.calls.length;
  await instance.abort(refreshId);
  assert.equal(fetchImpl.calls.length, after, "an ended refresh sends nothing");
});

test("proxy mode aborts under the proxy base ONCE, without cookie or csrf header", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", () => fetchImpl.stream([]));
  const { instance } = await boot({
    fetch: fetchImpl,
    credentials: { proxyBaseUrl: "https://proxy.example/pipeline" },
  });
  const refreshId = await instance.refresh({ scope: "all" });
  await instance.abort(refreshId);
  const abortCall = fetchImpl.calls.find((call) => call.url.endsWith("/abort"));
  assert.ok(abortCall, "the abort POST happened");
  assert.equal(abortCall.url, "https://proxy.example/pipeline/api/v1/dashboards/d1/runtime/refreshes/" + refreshId + "/abort");
  assert.equal(abortCall.url.split("https://proxy.example/pipeline").length - 1, 1, "the proxy prefix is added exactly once");
  assert.equal(abortCall.init.credentials, "same-origin", "D8: the relay's own origin gets its cookies");
  assert.equal(abortCall.init.headers["DP-CSRF-Token"], undefined, "no csrf header in proxy mode");
  assert.equal(JSON.parse(abortCall.init.body).instance_id, instance._instanceId);
});

test("dispose's best-effort abort posts the same complete controller path", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", () => fetchImpl.stream([]));
  const { instance } = await boot({ fetch: fetchImpl });
  const refreshId = await instance.refresh({ scope: "all" });
  instance.dispose();
  await new Promise((resolve) => setTimeout(resolve, 10));
  const abortCall = fetchImpl.calls.find((call) => call.url.endsWith("/abort"));
  assert.ok(abortCall, "a running refresh got its best-effort abort");
  assert.equal(abortCall.url, "/api/v1/dashboards/d1/runtime/refreshes/" + refreshId + "/abort");
  assert.equal(JSON.parse(abortCall.init.body).instance_id, instance._instanceId);
});

test("connection loss retains content, marks pending stale, offers Retry, and the retry mints a NEW refresh id", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    return fetchImpl.stream([
      fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", bindings: { x: [1] }, rows: 1, bytes: 4 }),
    ]);
  });
  const { instance, adapter } = await boot({ fetch: fetchImpl });
  const first = await instance.refresh({ scope: "all" });
  await new Promise((resolve) => setTimeout(resolve, 40));
  assert.ok(adapter.log.find((line) => line.startsWith("notify:transport.disconnected")), adapter.log.join("|"));
  assert.ok(adapter.log.includes("status:cells:ready:stale"), "pending targets are stale, content retained: " + adapter.log.join("|"));
  assert.ok(adapter.log.includes("status:chart:success"), "completed targets stay completed");
  const retry = await instance.recover("retry");
  assert.notEqual(retry, first, "the retry mints a fresh refresh id");
  assert.ok(retry, "recover(retry) started a refresh");
});

test("a never-admissible saturated 429 offers no recovery: no retry flag, no recover intent, the key named", async () => {
  const notifications = [];
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", () =>
    fetchImpl.json(
      {
        error: {
          code: "dashboard.refresh.saturated",
          message: "This dashboard needs 5 distinct executions per refresh, and this instance admits at most 2 (datapipelines.executor.max-concurrent-executions-per-instance). It is never admissible here until an operator raises that setting.",
          details: {
            retry_after_seconds: 30,
            reason: "never_admissible",
            invocations: 5,
            ceiling: 2,
            key: "datapipelines.executor.max-concurrent-executions-per-instance",
          },
        },
      },
      429,
    ),
  );
  const { instance, adapter } = await boot({ fetch: fetchImpl, initOptions: { onNotification: (n) => notifications.push(n) } });
  await instance.refresh({ scope: "all" });
  await new Promise((resolve) => setTimeout(resolve, 40));
  const refusal = notifications.find((n) => n.code === "dashboard.refresh.saturated");
  assert.ok(refusal, "the refusal was published: " + notifications.map((n) => n.code).join("|"));
  assert.equal(refusal.scope, "refresh");
  assert.equal(refusal.retryable, false, "a never-admissible refusal is not retryable");
  assert.equal(refusal.recover, null, "a never-admissible refusal offers no recovery");
  assert.ok(
    refusal.message.indexOf("datapipelines.executor.max-concurrent-executions-per-instance") !== -1,
    "the sentence names the key: " + refusal.message,
  );
  assert.ok(
    refusal.message.indexOf("the refresh stream failed") === -1,
    "the refusal is not the generic stream-failure sentence: " + refusal.message,
  );
  assert.ok(adapter.log.includes("status:chart:ready:stale"), "the interrupt still marks pending targets stale: " + adapter.log.join("|"));
});

test("a busy saturated 429 still offers Retry (the pin: only never_admissible loses its recovery)", async () => {
  const notifications = [];
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", () =>
    fetchImpl.json(
      {
        error: {
          code: "dashboard.refresh.saturated",
          message: "This instance has no room for another refresh right now. Try again shortly.",
          details: { retry_after_seconds: 30, reason: "busy" },
        },
      },
      429,
    ),
  );
  const { instance } = await boot({ fetch: fetchImpl, initOptions: { onNotification: (n) => notifications.push(n) } });
  await instance.refresh({ scope: "all" });
  await new Promise((resolve) => setTimeout(resolve, 40));
  const refusal = notifications.find((n) => n.code === "dashboard.refresh.saturated");
  assert.ok(refusal, "the refusal was published: " + notifications.map((n) => n.code).join("|"));
  assert.equal(refusal.retryable, true, "a busy refusal is retryable");
  assert.equal(refusal.recover, "retry", "a busy refusal offers Retry");
});

test("a busy refusal then a never-admissible one publish twice - neither deduplicates the other away", async () => {
  const notifications = [];
  const fetchImpl = fakeFetch();
  const answers = [
    { retry_after_seconds: 30, reason: "busy" },
    {
      retry_after_seconds: 30,
      reason: "never_admissible",
      invocations: 5,
      ceiling: 2,
      key: "datapipelines.executor.max-concurrent-executions-per-instance",
    },
  ];
  let attempt = 0;
  fetchImpl.on("/runtime/visualizations", () => {
    const details = answers[Math.min(attempt, answers.length - 1)];
    attempt += 1;
    return fetchImpl.json({ error: { code: "dashboard.refresh.saturated", message: "saturated", details } }, 429);
  });
  const { instance } = await boot({ fetch: fetchImpl, initOptions: { onNotification: (n) => notifications.push(n) } });
  await instance.refresh({ scope: "all" });
  await new Promise((resolve) => setTimeout(resolve, 40));
  await instance.refresh({ scope: "all" });
  await new Promise((resolve) => setTimeout(resolve, 40));
  const refusals = notifications.filter((n) => n.code === "dashboard.refresh.saturated");
  assert.equal(refusals.length, 2, "both refusals reached the sink: " + JSON.stringify(refusals.map((n) => [n.retryable, n.recover])));
  const busy = refusals.find((n) => n.retryable === true);
  const never = refusals.find((n) => n.retryable === false);
  assert.ok(busy && never, "one refusal of each reason: " + JSON.stringify(refusals.map((n) => [n.retryable, n.recover])));
  assert.equal(busy.recover, "retry");
  assert.equal(never.recover, null);
});

test("dispose closes the stream, aborts a running refresh, unmarks the container, and late frames change nothing", async () => {
  const fetchImpl = fakeFetch();
  let cancelled = false;
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    init.signal.onabort = () => {
      cancelled = true;
    };
    return {
      ok: true,
      status: 200,
      text: async () => "",
      body: {
        getReader() {
          return {
            read: () => new Promise(() => {}),
            cancel: async () => {
              cancelled = true;
            },
          };
        },
      },
    };
  });
  const { instance, adapter, container, runtime } = await boot({ fetch: fetchImpl });
  await instance.refresh({ scope: "all" });
  const before = adapter.log.filter((line) => line.startsWith("status:")).length;
  instance.dispose();
  await new Promise((resolve) => setTimeout(resolve, 30));
  assert.ok(cancelled, "the stream read was cancelled");
  assert.ok(fetchImpl.calls.some((call) => call.url.includes("/abort")), "a running refresh got its best-effort abort");
  assert.ok(adapter.log.includes("dispose"), "the adapter was disposed");
  assert.equal(container.getAttribute(runtime._internal.MOUNTED_ATTRIBUTE), null, "the container was unmarked");
  assert.equal(adapter.log.filter((line) => line.startsWith("status:")).length, before, "no status changed after disposal");
  instance._onFrame("visualization_data", { refresh_id: "zz", name: "chart", type: "visualization", bindings: {}, rows: 1 });
  assert.equal(adapter.log.filter((line) => line.startsWith("status:")).length, before);
});

test("two instances of one dashboard are isolated: ownership, callbacks, notifications, disposal", async () => {
  const doc = installDom();
  const runtime = require(runtimePath);
  const fetchImpl = fakeFetch();
  globalThis.fetch = fetchImpl;
  fetchImpl.on("/runtime/visualizations", () => fetchImpl.stream([]));
  fetchImpl.on("/abort", () => fetchImpl.envelope({ status: "abort_requested" }));
  fetchImpl.on("/runtime/parameters", () => fetchImpl.envelope(evaluatedState()));
  fetchImpl.on("/runtime/config", () => fetchImpl.envelope(configPayload()));
  const firstAdapter = scriptedAdapter();
  const secondAdapter = scriptedAdapter();
  const first = runtime.init({ server: { baseUrl: "", credentials: "session" }, dashboard: { id: "d1", version: "released" }, container: doc.createElement("div"), adapter: firstAdapter, options: { renderTimeoutMs: 200 } });
  const second = runtime.init({ server: { baseUrl: "", credentials: "session" }, dashboard: { id: "d1", version: "released" }, container: doc.createElement("div"), adapter: secondAdapter, options: { renderTimeoutMs: 200 } });
  await first.ready;
  await second.ready;
  assert.notEqual(first._instanceId, second._instanceId);
  const firstRefresh = await first.refresh({ scope: "targets", targets: ["chart"] });
  // A frame for the FIRST instance's refresh reaches the second instance's runtime through no path:
  // it ignores refresh ids it did not mint.
  second._onFrame("visualization_data", { refresh_id: firstRefresh, name: "chart", type: "visualization", bindings: {}, rows: 1, bytes: 2 });
  assert.ok(!secondAdapter.log.some((line) => line.startsWith("renderData:")), "another instance's frame touched nothing here");
  first.dispose();
  await new Promise((resolve) => setTimeout(resolve, 20));
  assert.ok(firstAdapter.log.includes("dispose"));
  assert.ok(!secondAdapter.log.includes("dispose"), "disposing one instance left the other mounted");
  await second.refresh({ scope: "all" });
  assert.ok(secondAdapter.log.some((line) => line.startsWith("status:")), "the surviving instance still refreshes");
  uninstallDom();
});

test("session mode sends the csrf header on POSTs; proxy mode omits cookie and header and re-bases", async () => {
  const doc = installDom({ cookie: "dp_csrf=tok%20123" });
  const runtime = require(runtimePath);
  const sessionFetch = fakeFetch();
  globalThis.fetch = sessionFetch;
  sessionFetch.on("/runtime/visualizations", () => sessionFetch.stream([]));
  sessionFetch.on("/runtime/parameters", () => sessionFetch.envelope(evaluatedState()));
  sessionFetch.on("/runtime/config", () => sessionFetch.envelope(parameterised));
  const parameterised = configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } });
  const session = runtime.init({ server: { baseUrl: "", credentials: "session" }, dashboard: { id: "d1", version: "released" }, container: doc.createElement("div"), adapter: scriptedAdapter(), options: { renderTimeoutMs: 200 } });
  await session.ready;
  await session.refresh({ scope: "all" });
  const posted = sessionFetch.calls.filter((call) => call.init.method === "POST");
  assert.ok(posted.length >= 2, "the parameters and stream POSTs happened");
  for (const call of posted) {
    assert.equal(call.init.credentials, "same-origin");
    assert.equal(call.init.headers["DP-CSRF-Token"], "tok 123", "the cookie's value, URL-decoded");
  }

  const proxyFetch = fakeFetch();
  globalThis.fetch = proxyFetch;
  proxyFetch.on("/runtime/visualizations", () => proxyFetch.stream([]));
  proxyFetch.on("/runtime/parameters", () => proxyFetch.envelope(evaluatedState()));
  proxyFetch.on("/runtime/config", () => proxyFetch.envelope(parameterised));
  const proxy = runtime.init({ server: { baseUrl: "", credentials: { proxyBaseUrl: "https://proxy.example/pipeline" } }, dashboard: { id: "d1", version: "released" }, container: doc.createElement("div"), adapter: scriptedAdapter(), options: { renderTimeoutMs: 200 } });
  await proxy.ready;
  await proxy.refresh({ scope: "all" });
  for (const call of proxyFetch.calls) {
    assert.ok(call.url.startsWith("https://proxy.example/pipeline/api/v1/dashboards/"), call.url);
    assert.equal(call.init.credentials, "same-origin", "D8: the relay's own origin gets its cookies");
    assert.equal(call.init.headers["DP-CSRF-Token"], undefined, "no csrf header in proxy mode");
  }
  uninstallDom();
});

test("a stale configuration (409) publishes the notification with recovery reload and disposes", async () => {
  const notifications = [];
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/config", () => fetchImpl.error("dashboard.runtime.configuration_stale", 409));
  const doc = installDom();
  const runtime = require(runtimePath);
  globalThis.fetch = fetchImpl;
  const adapter = scriptedAdapter();
  const container = doc.createElement("div");
  const instance = runtime.init({
    server: { baseUrl: "", credentials: "session" },
    dashboard: { id: "d1", version: "released" },
    container,
    adapter,
    options: { renderTimeoutMs: 200, onNotification: (n) => notifications.push(n) },
  });
  await assert.rejects(() => instance.ready, (error) => error.code === "dashboard.runtime.configuration_stale");
  await new Promise((resolve) => setTimeout(resolve, 20));
  const stale = notifications.find((n) => n.code === "dashboard.runtime.configuration_stale");
  assert.ok(stale, "the stale outcome was published");
  assert.ok(stale.configurationStale, "it carries the reload instruction");
  assert.ok(adapter.log.includes("dispose"), "the instance disposed itself");
  uninstallDom();
});

test("callbacks carry the identity quartet, and a commit on a parent re-evaluates the set", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/parameters", (url, init) => {
    const intent = JSON.parse(init.body).intent;
    return fetchImpl.envelope(evaluatedState(intent === "bootstrap" ? { parents: ["year"] } : { parameter_revision: 9, parents: ["year"] }));
  });
  fetchImpl.on("/runtime/visualizations", () => fetchImpl.stream([]));
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  const seen = [];
  instance.on("commit", (enriched) => seen.push(enriched));
  // Fire the wrapper the way the composite adapter's commit gesture would.
  assert.equal(typeof adapter.commitCb, "function", "the runtime registered its commit wrapper on the adapter");
  adapter.commitCb({ name: "year", type: "parameter" });
  await new Promise((resolve) => setTimeout(resolve, 30));
  assert.deepEqual(seen[0], { instanceId: instance._instanceId, name: "year", type: "parameter", refreshId: null });
  const revisionCall = fetchImpl.calls.filter((call) => call.url.includes("/runtime/parameters")).pop();
  assert.equal(JSON.parse(revisionCall.init.body).intent, "parent_change", "a parent commit re-evaluates the set");
  assert.equal(instance._parameters.parameter_revision, 9, "the new state was applied");
});

// #542: wait for the event under test, rather than timing the scripted transport.
async function untilRuntime(predicate) {
  for (let i = 0; i < 100; i++) {
    if (predicate()) return;
    await new Promise((resolve) => setImmediate(resolve));
  }
  assert.ok(predicate(), "the scripted runtime event did not arrive");
}

async function staleBoard(options = {}) {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const request = JSON.parse(init.body);
    return fetchImpl.stream([...["chart", "cells"].map((name) => fetchImpl.frame("visualization_status", {
      refresh_id: request.refresh_id, name, type: "visualization", state: "no-data",
    })), fetchImpl.frame("refresh_completed", { refresh_id: request.refresh_id, status: "COMPLETED", targets: [] })]);
  });
  const result = await boot({
    fetch: fetchImpl,
    ...options,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 }, ...options.config }),
  });
  await result.instance.refresh({ scope: "all" });
  await untilRuntime(() => result.adapter.log.includes("status:cells:no-data"));
  return result;
}

test("#542 parent commit marks every card stale only after the evaluated state applies", async () => {
  const { instance, adapter, fetch: fetchImpl } = await staleBoard({ parameters: evaluatedState({ parents: ["year"] }) });
  fetchImpl.on("/runtime/parameters", () => fetchImpl.envelope(evaluatedState({ parents: ["year"], parameter_revision: 9 })));
  adapter.renderParameters = async () => { adapter.log.push("parameters-applied"); };
  adapter.log.length = 0;
  adapter.commitCb({ name: "year", type: "parameter" });
  await untilRuntime(() => instance._parameters.parameter_revision === 9 && !instance._lock);
  assert.ok(adapter.log.includes("status:chart:no-data:stale"), adapter.log.join("|"));
  assert.ok(adapter.log.includes("status:cells:no-data:stale"), adapter.log.join("|"));
  assert.ok(adapter.log.indexOf("parameters-applied") < adapter.log.indexOf("status:chart:no-data:stale"));
});

test("#542 a leaf committed during success stays stale after the success settle", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => fetchImpl.stream([
    fetchImpl.frame("visualization_data", { refresh_id: JSON.parse(init.body).refresh_id, name: "chart", type: "visualization", bindings: {}, rows: 1, bytes: 1 }),
    fetchImpl.frame("refresh_completed", { refresh_id: JSON.parse(init.body).refresh_id, status: "COMPLETED", targets: [] }),
  ]));
  const { instance, adapter, runtime } = await boot({ fetch: fetchImpl, config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }) });
  const clock = manualClock();
  instance._env.setTimeout = clock.setTimeout;
  instance._env.clearTimeout = clock.clearTimeout;
  await instance.refresh({ scope: "targets", targets: ["chart"] });
  await untilRuntime(() => adapter.log.includes("status:chart:success"));
  adapter.commitCb({ name: "year", type: "parameter" });
  assert.ok(adapter.log.includes("status:chart:success:stale"));
  clock.tick(runtime._internal.SUCCESS_SETTLE_MS);
  assert.ok(adapter.log.includes("status:chart:ready:stale"), adapter.log.join("|"));
});

test("#542 parameter_scopes marks nested occurrences and leaves other cards current", async () => {
  const { instance, adapter } = await staleBoard({ config: {
    groups: [{ name: "outer", members: ["inner", "year"] }, { name: "inner", members: ["chart"] }],
    parameter_scopes: { year: ["outer"] },
  } });
  // Use ready here so the base's status filter cannot hide its over-marking defect.
  instance._occurrences.chart.status = "ready";
  instance._occurrences.cells.status = "ready";
  adapter.log.length = 0;
  adapter.commitCb({ name: "year", type: "parameter" });
  assert.ok(!adapter.log.some((line) => line.startsWith("status:cells:")), "outside scope: " + adapter.log.join("|"));
  assert.deepEqual(adapter.log, ["status:chart:ready:stale"]);
});

test("#542 an unscoped leaf still marks all previously refreshed ready cards (pin)", async () => {
  const { instance, adapter } = await staleBoard();
  for (const occurrence of Object.values(instance._occurrences)) occurrence.status = "ready";
  adapter.log.length = 0;
  adapter.commitCb({ name: "year", type: "parameter" });
  assert.deepEqual(adapter.log, ["status:chart:ready:stale", "status:cells:ready:stale"]);
});

test("#542 parent re-resolution unions changed dependent scopes but ignores equal array values", async () => {
  const parameter = (name, value) => ({ name, state: { value } });
  const before = evaluatedState({ parents: ["year"], parameters: [parameter("year", 2026), parameter("city", "EU"), parameter("tags", ["same"])] });
  const { instance, adapter, fetch: fetchImpl } = await staleBoard({ parameters: before, config: {
    groups: [{ name: "parent_group", members: ["year"] }, { name: "city_group", members: ["chart"] }, { name: "tags_group", members: ["cells"] }],
    parameter_scopes: { year: ["parent_group"], city: ["city_group"], tags: ["tags_group"] },
  } });
  fetchImpl.on("/runtime/parameters", () => fetchImpl.envelope(evaluatedState({
    parameter_revision: 9, parents: ["year"], parameters: [parameter("year", 2025), parameter("city", "US"), parameter("tags", ["same"])],
  })));
  adapter.log.length = 0;
  adapter.commitCb({ name: "year", type: "parameter" });
  await untilRuntime(() => instance._parameters.parameter_revision === 9 && !instance._lock);
  assert.ok(adapter.log.includes("status:chart:no-data:stale"), adapter.log.join("|"));
  assert.ok(!adapter.log.some((line) => line.startsWith("status:cells:")), "equal array is not a changed dependent");
});

test("#542 a bound targeted refresh clears its target and leaves other changed data stale", async () => {
  const { instance, adapter } = await staleBoard({ config: {
    actions: [{ name: "refresh_chart", type: "refresh", scope: "targets", targets: ["chart"] }],
    action_controls: [{ name: "year_action", parameter: "year", action: "refresh_chart" }],
  } });
  adapter.log.length = 0;
  adapter.commitCb({ name: "year", type: "parameter" });
  await untilRuntime(() => adapter.log.includes("status:chart:in-progress"));
  assert.equal(instance._occurrences.chart.stale, false);
  assert.equal(instance._occurrences.cells.stale, true);
  assert.ok(adapter.log.includes("status:cells:no-data:stale"));
});

test("#542 no-data and ownerless ready cards go stale; error and abort keep their issue state", async () => {
  const { instance, adapter } = await staleBoard();
  instance._occurrences.cells.owner = null;
  instance._occurrences.cells.status = "ready";
  adapter.log.length = 0;
  adapter.commitCb({ name: "year", type: "parameter" });
  assert.deepEqual(adapter.log, ["status:chart:no-data:stale", "status:cells:ready:stale"]);
  instance._occurrences.chart.status = "error";
  instance._occurrences.cells.status = "abort";
  adapter.log.length = 0;
  adapter.commitCb({ name: "year", type: "parameter" });
  assert.deepEqual(adapter.log, []);
});

// #550: a refresh sent for the selection BEFORE a commit keeps streaming after it. Every stream is
// held until the test releases it; `select` changes what the host reports as committed.
async function heldRefreshBoard(options = {}) {
  const fetchImpl = fakeFetch();
  const holders = [];
  const sent = [];
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    sent.push(JSON.parse(init.body));
    const holder = [];
    holders.push(holder);
    return fetchImpl.heldStream(null, holder);
  });
  const result = await boot({
    fetch: fetchImpl,
    ...options,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 }, ...options.config }),
  });
  let year = 2026;
  result.adapter.readSelections = () => ({ year });
  const clock = manualClock();
  result.instance._env.setTimeout = clock.setTimeout;
  result.instance._env.clearTimeout = clock.clearTimeout;
  const data = (refreshId, name) =>
    fetchImpl.frame("visualization_data", { refresh_id: refreshId, name, type: "visualization", bindings: {}, rows: 1, bytes: 1 });
  const completed = (refreshId, targets) => fetchImpl.frame("refresh_completed", { refresh_id: refreshId, status: "COMPLETED", targets });
  const held = (index) => untilRuntime(() => holders.length > index && holders[index].length === 1);
  return { ...result, holders, sent, clock, data, completed, held, select: (value) => { year = value; } };
}

const chartStatuses = (adapter) => adapter.log.filter((line) => line.startsWith("status:chart:"));

test("#550 an old-selection refresh renders its data after a leaf commit but never clears the stale mark", async () => {
  const { instance, adapter, runtime, holders, sent, clock, data, completed, held, select } = await heldRefreshBoard();
  const old = await instance.refresh({ scope: "targets", targets: ["chart"] });
  await held(0);
  assert.equal(sent[0].selections.year, 2026, "the old request carried the old year");
  select(2025);
  adapter.commitCb({ name: "year", type: "parameter" });
  assert.equal(chartStatuses(adapter).at(-1), "status:chart:in-progress:stale");
  adapter.log.length = 0;
  holders[0][0](data(old, "chart") + completed(old, { chart: { outcome: "ok" } }));
  await untilRuntime(() => instance._occurrences.chart.status === "success");
  assert.ok(adapter.log.includes("renderData:chart"), "the old result is still shown: " + adapter.log.join("|"));
  assert.deepEqual(chartStatuses(adapter), ["status:chart:in-progress:stale", "status:chart:success:stale"], adapter.log.join("|"));
  clock.tick(runtime._internal.SUCCESS_SETTLE_MS);
  assert.equal(chartStatuses(adapter).at(-1), "status:chart:ready:stale");
  assert.equal(instance._occurrences.chart.stale, true);
});

test("#550 a renderer acknowledgment resolving after the commit keeps the mark", async () => {
  const { instance, adapter, holders, data, completed, held, select } = await heldRefreshBoard();
  let acknowledge = null;
  instance._occurrences.chart.renderer = { renderData: () => new Promise((resolve) => { acknowledge = resolve; }) };
  const old = await instance.refresh({ scope: "targets", targets: ["chart"] });
  await held(0);
  holders[0][0](data(old, "chart") + completed(old, { chart: { outcome: "ok" } }));
  await untilRuntime(() => acknowledge !== null && instance._refreshes[old].ended);
  assert.equal(chartStatuses(adapter).at(-1), "status:chart:in-progress", "the data arrived before the commit, current then");
  select(2025);
  adapter.commitCb({ name: "year", type: "parameter" });
  adapter.log.length = 0;
  acknowledge("rendered");
  await untilRuntime(() => instance._occurrences.chart.status === "success");
  assert.deepEqual(chartStatuses(adapter), ["status:chart:success:stale"], adapter.log.join("|"));
});

test("#550 a parent re-evaluation that changes a dependent keeps the dependent's older refresh stale", async () => {
  const parameter = (name, value) => ({ name, state: { value } });
  const { instance, adapter, fetch: fetchImpl, holders, sent, data, completed, held } = await heldRefreshBoard({
    parameters: evaluatedState({ parents: ["year"], parameters: [parameter("year", 2026), parameter("city", "EU")] }),
    config: {
      groups: [{ name: "parent_group", members: ["year"] }, { name: "city_group", members: ["chart"] }],
      parameter_scopes: { year: ["parent_group"], city: ["city_group"] },
    },
  });
  const old = await instance.refresh({ scope: "targets", targets: ["chart"] });
  await held(0);
  assert.equal(sent[0].selections.city, "EU");
  fetchImpl.on("/runtime/parameters", () => fetchImpl.envelope(evaluatedState({
    parameter_revision: 9, parents: ["year"], parameters: [parameter("year", 2025), parameter("city", "US")],
  })));
  adapter.commitCb({ name: "year", type: "parameter" });
  await untilRuntime(() => instance._parameters.parameter_revision === 9 && !instance._lock && instance._occurrences.chart.stale);
  adapter.log.length = 0;
  holders[0][0](data(old, "chart") + completed(old, { chart: { outcome: "ok" } }));
  await untilRuntime(() => instance._occurrences.chart.status === "success");
  assert.deepEqual(chartStatuses(adapter), ["status:chart:in-progress:stale", "status:chart:success:stale"], adapter.log.join("|"));
});

test("#550 parameter_scopes: an unaffected occurrence keeps its owner and its old refresh still clears it", async () => {
  const { instance, adapter, runtime, holders, clock, data, completed, held, select } = await heldRefreshBoard({ config: {
    groups: [{ name: "chart_group", members: ["chart"] }],
    parameter_scopes: { year: ["chart_group"] },
  } });
  const old = await instance.refresh({ scope: "targets", targets: ["chart", "cells"] });
  await held(0);
  select(2025);
  adapter.commitCb({ name: "year", type: "parameter" });
  assert.equal(instance._occurrences.cells.owner, old, "the commit leaves ownership alone");
  assert.equal(instance._occurrences.cells.stale, false, "cells is outside year's scope");
  adapter.log.length = 0;
  holders[0][0](data(old, "chart") + data(old, "cells") + completed(old, { chart: { outcome: "ok" }, cells: { outcome: "ok" } }));
  await untilRuntime(() => instance._occurrences.chart.status === "success" && instance._occurrences.cells.status === "success");
  assert.ok(adapter.log.includes("status:cells:success"), adapter.log.join("|"));
  assert.ok(adapter.log.includes("status:chart:success:stale"), adapter.log.join("|"));
  clock.tick(runtime._internal.SUCCESS_SETTLE_MS);
  assert.ok(adapter.log.includes("status:cells:ready"), adapter.log.join("|"));
  assert.ok(adapter.log.includes("status:chart:ready:stale"), adapter.log.join("|"));
  assert.equal(instance._occurrences.cells.stale, false);
});

test("#550 a refresh started after the commit is for the new selection and clears the mark", async () => {
  const { instance, adapter, holders, sent, data, completed, held, select } = await heldRefreshBoard();
  const old = await instance.refresh({ scope: "targets", targets: ["chart"] });
  await held(0);
  select(2025);
  adapter.commitCb({ name: "year", type: "parameter" });
  assert.equal(instance._occurrences.chart.stale, true);
  const fresh = await instance.refresh({ scope: "targets", targets: ["chart"] });
  await held(1);
  assert.equal(sent[1].selections.year, 2025, "the new request carries the committed year");
  adapter.log.length = 0;
  holders[1][0](data(fresh, "chart") + completed(fresh, { chart: { outcome: "ok" } }));
  await untilRuntime(() => instance._occurrences.chart.status === "success");
  assert.deepEqual(chartStatuses(adapter), ["status:chart:in-progress", "status:chart:success"], adapter.log.join("|"));
  holders[0][0](data(old, "chart") + completed(old, { chart: { outcome: "ok" } }));
  await untilRuntime(() => instance._refreshes[old].ended);
  assert.equal(adapter.log.filter((line) => line === "renderData:chart").length, 1, "the old run detaches: " + adapter.log.join("|"));
  assert.equal(instance._occurrences.chart.stale, false);
});

test("#550 an abort chip standing at the commit: the old run's ok completion restores success still stale", async () => {
  const { instance, adapter, holders, completed, held, select } = await heldRefreshBoard();
  const old = await instance.refresh({ scope: "targets", targets: ["chart"] });
  await held(0);
  await instance.abort(old);
  assert.equal(instance._occurrences.chart.status, "abort");
  select(2025);
  adapter.commitCb({ name: "year", type: "parameter" });
  assert.equal(instance._occurrences.chart.stale, false, "the abort chip keeps its issue voice at the commit (#542)");
  adapter.log.length = 0;
  holders[0][0](completed(old, { chart: { outcome: "ok" } }));
  await untilRuntime(() => instance._occurrences.chart.status === "success");
  assert.deepEqual(chartStatuses(adapter), ["status:chart:success:stale"], adapter.log.join("|"));
});

test("#550 an old run's in-progress and no-data status frames keep the mark", async () => {
  const { instance, adapter, fetch: fetchImpl, holders, completed, held, select } = await heldRefreshBoard();
  const old = await instance.refresh({ scope: "targets", targets: ["chart"] });
  await held(0);
  select(2025);
  adapter.commitCb({ name: "year", type: "parameter" });
  adapter.log.length = 0;
  const status = (state) => fetchImpl.frame("visualization_status", { refresh_id: old, name: "chart", type: "visualization", state });
  holders[0][0](status("in-progress") + status("no-data") + completed(old, { chart: { outcome: "no-data" } }));
  await untilRuntime(() => instance._refreshes[old].ended);
  assert.deepEqual(
    chartStatuses(adapter),
    ["status:chart:in-progress:stale", "status:chart:no-data:stale", "status:chart:no-data:stale"],
    adapter.log.join("|"),
  );
});

test("the renderer check fails before execution: unknown kind, version mismatch", async () => {
  const cases = [
    { config: configPayload({ visualizations: [{ name: "x", renderer: { kind: "svg", version: "1" }, config: {} }] }), code: "renderer.unsupported" },
    { config: configPayload({ visualizations: [{ name: "x", renderer: { kind: "stub", version: "5" }, config: {} }] }), code: "renderer.version_mismatch" },
  ];
  for (const testCase of cases) {
    const fetchImpl = fakeFetch();
    let streamCalled = false;
    fetchImpl.on("/runtime/config", () => fetchImpl.envelope(testCase.config));
    fetchImpl.on("/runtime/visualizations", () => {
      streamCalled = true;
      return fetchImpl.stream([]);
    });
    const doc = installDom();
    globalThis.fetch = fetchImpl;
    const runtime = require(runtimePath);
    runtime._internal.resetRenderers();
    runtime.registerRenderer({ kind: "stub", version: "1", create: () => ({ renderData: () => Promise.resolve("rendered") }) });
    runtime.registerRenderer({ kind: "table", version: "1", create: () => ({ renderData: () => Promise.resolve("rendered") }) });
    const adapter = scriptedAdapter();
    const instance = runtime.init({ server: { baseUrl: "", credentials: "session" }, dashboard: { id: "d1", version: "released" }, container: doc.createElement("div"), adapter, options: { renderTimeoutMs: 200 } });
    await assert.rejects(() => instance.ready, (error) => error.code === testCase.code, "expected " + testCase.code);
    assert.ok(!streamCalled, "nothing executed");
    uninstallDom();
  }
});

test("reset restores the applied baseline without executing anything", async () => {
  const fetchImpl = fakeFetch();
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  const callsBefore = fetchImpl.calls.length;
  await instance.reset();
  assert.equal(fetchImpl.calls.length, callsBefore, "reset executed nothing");
  assert.ok(adapter.log.some((line) => line.startsWith("renderParameters")), "the baseline was re-rendered");
  assert.equal(instance._parameters.parameter_revision, 3, "the revision is the applied one");
});

test("a BOOLEAN control on the composite: the null baseline survives an uncommitted edit's reset, and a commit travels as a wire boolean", async () => {
  const booleanState = evaluatedState({
    values: { enabled: null },
    parents: ["enabled"],
    parameter_revision: 7,
  });
  booleanState.parameters = [
    {
      name: "enabled",
      label: "Enabled",
      type: "BOOLEAN",
      kind: "INPUT",
      cardinality: "SINGLE",
      required: false,
      depends_on: [],
      presentation: null,
      dependents: [],
      state: {
        value: null,
        origin: "none",
        computed_default: null,
        reset: false,
        hidden: false,
        disabled: false,
        options: null,
        errors: [],
      },
    },
  ];
  const fetchImpl = fakeFetch();
  let lastEvaluateBody = null;
  fetchImpl.on("/runtime/parameters", (url, init) => {
    lastEvaluateBody = JSON.parse(init.body);
    return fetchImpl.envelope(booleanState);
  });
  const { container, instance, adapter } = await boot({
    fetch: fetchImpl,
    composite: true,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  const control = () => container.querySelectorAll("[data-dp-parameter]")[0].children[1];
  assert.equal(control().tagName, "SELECT", "the composite rendered the house tri-state select");
  assert.equal(control().value, "", "the null baseline displays the unset option");
  assert.equal(adapter.readSelections().enabled, null, "the unresolved baseline reads null — never false");
  assert.equal(instance._baseline.selections.enabled, null, "the baseline itself is null");
  // An uncommitted visible edit reads its boolean; reset restores the null baseline.
  control().value = "true";
  assert.equal(adapter.readSelections().enabled, true);
  await instance.reset();
  assert.equal(adapter.readSelections().enabled, null, "reset restored the unresolved null, not false");
  assert.equal(control().value, "", "the control displays the unset option again");
  // A committed change travels as a WIRE BOOLEAN on the evaluate POST (true/false, never "true").
  lastEvaluateBody = null; // the bootstrap's evaluate is history for this assertion
  control().value = "false";
  control().fire("change");
  await new Promise((resolve) => setTimeout(resolve, 20)); // the commit's re-evaluation round trip
  assert.ok(lastEvaluateBody, "the commit re-evaluated the set");
  assert.equal(lastEvaluateBody.intent, "parent_change", "the commit's re-evaluation, not the bootstrap");
  assert.equal(lastEvaluateBody.selections.enabled, false, "the committed selection is the boolean false");
  assert.equal(typeof lastEvaluateBody.selections.enabled, "boolean", "the wire value is a JSON boolean");
});

test("selections snapshot and submissions carry the WIRE's typed values, nulls and MULTI arrays", async () => {
  const bigSet = evaluatedState({
    values: { year: 2026, amount: "1234.56", regions: ["EU", "US"], maybe: null },
    parameter_revision: 4,
  });
  const amount = JSON.parse(JSON.stringify(bigSet.parameters[0]));
  amount.name = "amount";
  amount.label = "Amount";
  amount.type = "BIGDECIMAL";
  amount.kind = "INPUT";
  delete amount.presentation;
  amount.state = {
    value: "1234.56",
    origin: "default",
    computed_default: "1234.56",
    reset: false,
    hidden: false,
    disabled: false,
    options: null,
    errors: [],
  };
  const regions = JSON.parse(JSON.stringify(bigSet.parameters[0]));
  regions.name = "regions";
  regions.label = "Regions";
  regions.cardinality = "MULTI";
  regions.presentation = { control: "checkboxes" };
  regions.state = {
    value: ["EU", "US"],
    origin: "default",
    computed_default: ["EU", "US"],
    reset: false,
    hidden: false,
    disabled: false,
    options: [
      { value: "EU", display_value: "Europe", is_default: true },
      { value: "US", display_value: "United States", is_default: false },
    ],
    errors: [],
  };
  const maybe = JSON.parse(JSON.stringify(bigSet.parameters[0]));
  maybe.name = "maybe";
  maybe.label = "Maybe";
  maybe.state = Object.assign({}, maybe.state, { value: null });
  bigSet.parameters = [bigSet.parameters[0], amount, regions, maybe];
  // The snapshot is the WRITER's shape: flat names, typed values, nulls and arrays preserved.
  const fetchImpl = fakeFetch();
  const { instance } = await boot({ fetch: fetchImpl });
  assert.deepEqual(instance._snapshotSelections(bigSet), {
    year: 2026,
    amount: "1234.56",
    regions: ["EU", "US"],
    maybe: null,
  });
  // A refresh submission sends those same typed values as the request's selections.
  instance._parameters = bigSet;
  const refreshId = await instance.refresh({ scope: "all" });
  const streamCall = fetchImpl.calls.find((call) => call.url.includes("/runtime/visualizations"));
  const body = JSON.parse(streamCall.init.body);
  assert.equal(body.parameter_revision, 4);
  assert.deepEqual(body.selections, { year: 2026, amount: "1234.56", regions: ["EU", "US"], maybe: null });
  assert.ok(refreshId);
});

test("reset's install yields to a NEWER applied state accepted during its render", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/parameters", (url, init) => {
    if (JSON.parse(init.body).intent === "bootstrap") return fetchImpl.envelope(evaluatedState());
    return fetchImpl.envelope(evaluatedState({ parameter_revision: 9 }));
  });
  const config = configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } });
  let holding = false;
  const held = [];
  const adapter = scriptedAdapter({
    renderParameters: (state) => {
      adapter.log.push("renderParameters:" + (state ? state.parameters.length : "null"));
      if (!holding) return Promise.resolve(); // the bootstrap's render flows normally
      return new Promise((resolve) => held.push(resolve));
    },
  });
  const { instance } = await boot({ fetch: fetchImpl, adapter, config });
  adapter.log.length = 0; // the bootstrap's render is history for this case
  holding = true;
  const reset = instance.reset();
  await new Promise((resolve) => setTimeout(resolve, 10)); // the reset's render is pending (held)
  const evaluation = instance._evaluateParameters("parent_change"); // the lock is free: it acquires
  await new Promise((resolve) => setTimeout(resolve, 10)); // its response arrived; its render is held too
  assert.equal(held.length, 2, "two renders pending: the reset's and the evaluation's");
  held[1](); // the evaluation's render resolves — the NEWER state (9) installs
  await evaluation;
  assert.equal(instance._parameters.parameter_revision, 9, "the newer applied state stands");
  held[0](); // the reset's render resolves LATE
  await reset;
  assert.equal(instance._parameters.parameter_revision, 9, "the reset did not clobber the newer revision");
});

// ------------------------------------------------------------------- fixture mode (the test preview, #353)

/** The preview page's init: fixtures in place of a server — no baseUrl, no credentials. */
function fixtureInit(runtime, container, adapter, results, overrides) {
  return runtime.init({
    server: { fixtures: { config: configPayload(Object.assign({ actions: [{ name: "preview", type: "refresh", scope: "all", targets: [], initial: true }] }, overrides)), results } },
    dashboard: { id: "v1", version: 1 },
    container,
    adapter,
    options: { renderTimeoutMs: 200 },
  });
}

test("fixture mode refuses a server beside it and a missing config", () => {
  installDom();
  try {
    const runtime = require(runtimePath);
    const base = () => ({ dashboard: { id: "v", version: 1 }, container: fakeElement("div"), adapter: scriptedAdapter() });
    const config = configPayload();
    assert.throws(() => runtime.init({ ...base(), server: { fixtures: { config }, baseUrl: "" } }), (e) => e.code === "init.invalid");
    assert.throws(() => runtime.init({ ...base(), server: { fixtures: { config }, credentials: "session" } }), (e) => e.code === "init.invalid");
    assert.throws(() => runtime.init({ ...base(), server: { fixtures: {} } }), (e) => e.code === "init.invalid");
    // A numeric version is a label in fixture mode — nothing is fetched for it.
    assert.doesNotThrow(() => runtime.init({ ...base(), server: { fixtures: { config } } }));
  } finally {
    uninstallDom();
  }
});

test("fixture mode renders each target from the page's results through the real lifecycle - and issues no fetch", async () => {
  const doc = installDom();
  const calls = [];
  globalThis.fetch = (url) => {
    calls.push(url);
    return Promise.reject(new Error("fixture mode must not fetch " + url));
  };
  try {
    const runtime = require(runtimePath);
    const registered = runtime._internal.renderers();
    if (!registered.stub) runtime.registerRenderer({ kind: "stub", version: "1", create: () => ({ renderData: () => Promise.resolve("rendered") }) });
    if (!registered.table) runtime.registerRenderer({ kind: "table", version: "1", create: () => ({ renderData: () => Promise.resolve("rendered") }) });
    const adapter = scriptedAdapter();
    const instance = fixtureInit(runtime, doc.createElement("div"), adapter, {
      chart: { bindings: { "data[0].x": ["Jan"], "data[0].y": [10.5] }, rows: 1 },
      cells: { rows: 0 },
    });
    await instance.ready;
    await new Promise((resolve) => setTimeout(resolve, 20));
    assert.ok(adapter.log.includes("renderData:chart"), "the data target rendered: " + adapter.log.join("|"));
    assert.ok(adapter.log.includes("status:cells:no-data"), "the empty target shows no-data: " + adapter.log.join("|"));
    assert.ok(!adapter.log.includes("renderData:cells"), "no rows, no render");

    // A second refresh mints a NEW id and the frames carry it — the freshness gate admits them.
    adapter.log.length = 0;
    await instance.refresh({ scope: "targets", targets: ["chart"] });
    await new Promise((resolve) => setTimeout(resolve, 20));
    assert.ok(adapter.log.includes("renderData:chart"), "a later refresh renders again: " + adapter.log.join("|"));
    instance.dispose();
    assert.deepEqual(calls, [], "fixture mode issued a fetch");
  } finally {
    uninstallDom();
  }
});

test("a fixture the evaluator refused shows the error state with its code, never a spinner", async () => {
  const doc = installDom();
  globalThis.fetch = () => Promise.reject(new Error("fixture mode must not fetch"));
  try {
    const runtime = require(runtimePath);
    const statuses = [];
    const adapter = scriptedAdapter({
      renderStatus: (occurrence, status) => statuses.push([occurrence.name, status.state, status.reason && status.reason.code]),
    });
    const instance = fixtureInit(runtime, doc.createElement("div"), adapter, {
      chart: { error: { code: "template.evaluate.input_invalid", message: "the fixture does not fit" } },
      cells: { rows: 0 },
    });
    await instance.ready;
    await new Promise((resolve) => setTimeout(resolve, 20));
    assert.ok(
      statuses.some(([name, state, code]) => name === "chart" && state === "error" && code === "template.evaluate.input_invalid"),
      JSON.stringify(statuses),
    );
    instance.dispose();
  } finally {
    uninstallDom();
  }
});

// ---- #497 (owner ruling 2026-10-10): a rejected typed value, the retry's bound action and the restore ----

/** The evaluated state with its one parameter reshaped as the INTEGER INPUT `limit` (1–100) at 10. */
function limitEvaluated(errors, revision) {
  const state = evaluatedState({ values: { limit: 10 }, parents: ["limit"], parameter_revision: revision });
  Object.assign(state.parameters[0], { name: "limit", label: "Limit", type: "INTEGER", kind: "INPUT", presentation: null });
  state.parameters[0].state.value = 10;
  state.parameters[0].state.options = null;
  state.parameters[0].state.errors = errors || [];
  if (errors && errors.length) state.valid = false;
  return state;
}

const LIMIT_TOO_LARGE = [
  { code: "parameter.evaluate.constraint_violation", message: "value is above the declared maximum 100", details: {} },
];

test("#497: a commit made while the state is invalid fires its bound action once its retry comes back valid", async () => {
  const fetchImpl = fakeFetch();
  const answers = [];
  const intents = [];
  fetchImpl.on("/runtime/parameters", (url, init) => {
    const intent = JSON.parse(init.body).intent;
    intents.push(intent);
    if (intent === "bootstrap") return fetchImpl.envelope(evaluatedState());
    return fetchImpl.envelope(answers.shift());
  });
  const { instance, adapter } = await boot({
    fetch: fetchImpl,
    config: configPayload({
      parameter_set: { name: "dbr/sets/reporting", version: 1 },
      actions: [{ name: "refresh_all", type: "refresh", scope: "all", targets: [] }],
      action_controls: [{ parameter: "year", action: "refresh_all" }],
    }),
  });
  const refreshes = () => fetchImpl.calls.filter((call) => call.url.includes("/runtime/visualizations")).length;
  const settle = () => new Promise((resolve) => setTimeout(resolve, 20));
  const broken = () => {
    const state = evaluatedState({ valid: false, parameter_revision: 4 });
    state.parameters[0].state.errors = [{ code: "parameter.evaluate.required", message: "a value is required", details: {} }];
    return state;
  };
  // The first commit's evaluation comes back invalid: the bound refresh is refused at the gate.
  answers.push(broken());
  adapter.commitCb({ name: "year", type: "parameter" });
  await settle();
  assert.equal(instance._parameters.valid, false);
  const afterRejected = refreshes();
  // A retry that is still invalid fires nothing — no refresh, no refused-action notice.
  answers.push(broken());
  const noticesBefore = adapter.log.filter((line) => line === "notify:parameters.invalid").length;
  adapter.commitCb({ name: "year", type: "parameter" });
  await settle();
  assert.equal(refreshes(), afterRejected, "an invalid retry starts no refresh");
  assert.equal(adapter.log.filter((line) => line === "notify:parameters.invalid").length, noticesBefore, "and refuses nothing aloud");
  // A retry that comes back valid fires the control's bound action: one refresh.
  answers.push(evaluatedState({ parameter_revision: 6 }));
  adapter.commitCb({ name: "year", type: "parameter" });
  await settle();
  console.log("497-runtime intents=" + JSON.stringify(intents) + " refreshes=" + afterRejected + "->" + refreshes());
  assert.deepEqual(intents.slice(-2), ["retry", "retry"], "the commits on the invalid state re-evaluated as retries");
  assert.equal(instance._parameters.valid, true);
  assert.equal(refreshes(), afterRejected + 1, "the valid retry's bound action started its refresh");
});

test("#497: reset's restore render drops a rejected INPUT text on the composite", async () => {
  const fetchImpl = fakeFetch();
  const answers = [];
  fetchImpl.on("/runtime/parameters", (url, init) => {
    const intent = JSON.parse(init.body).intent;
    if (intent === "bootstrap") return fetchImpl.envelope(limitEvaluated([], 3));
    return fetchImpl.envelope(answers.shift());
  });
  const { container, instance, adapter } = await boot({
    fetch: fetchImpl,
    composite: true,
    config: configPayload({ parameter_set: { name: "dbr/sets/reporting", version: 1 } }),
  });
  const input = () => container.querySelectorAll("[data-dp-parameter]")[0].children.filter((c) => c.tagName === "INPUT")[0];
  const alertText = () => {
    const alert = container.querySelectorAll("[data-dp-parameter]")[0].children.filter((c) => c.getAttribute && c.getAttribute("role") === "alert")[0];
    return alert ? alert.textContent : null;
  };
  const settle = () => new Promise((resolve) => setTimeout(resolve, 20));
  // 500 typed and committed (limit is a parent, so the commit re-evaluates): the server refuses it.
  answers.push(limitEvaluated(LIMIT_TOO_LARGE, 4));
  input().value = "500";
  input().fire("change");
  await settle();
  // Another evaluation judges the last valid value: valid again, the rejected text still shown.
  answers.push(limitEvaluated([], 5));
  await instance._evaluateParameters("parent_change");
  assert.equal(input().value, "500", "the rejected text is held across the other evaluation");
  assert.equal(adapter.readSelections().limit, 10);
  await instance.reset();
  console.log("497-runtime restore shown=" + input().value + " alert=" + alertText() + " read=" + adapter.readSelections().limit);
  assert.equal(input().value, "10", "reset restores the applied value, never the rejected text");
  assert.equal(alertText(), null);
  assert.equal(adapter.readSelections().limit, 10);
});

// ------------------------------------------------------------------------------------- the chart kind

// Design record 2026-11-14 §4.11, §5.2: the runtime's side of the chart kind — init without `charts`, a board with a
// chart that needs nothing from the host, the refusal's fixed sentence on the card, render warnings and the zero-row
// empty state — driven through the REAL chart adapter over the REAL engine (loaded from the engine module's resources)
// in support/js-rendered.mjs's fake browser. Each draw is counted at the engine's DOM writer.
const chartPath = path.resolve(here, "../../main/resources/static/js/datapipelines-dashboard-chart.js");
const interactionsPath = path.resolve(here, "../../main/resources/static/js/datapipelines-chart-interactions.js");

const BAR = {
  name: "chart",
  display_name: "Sales",
  description: "Sales by region",
  renderer: { kind: "chart", version: "1" },
  config: {
    mark: { type: "bar" },
    encoding: { x: { field: "region", type: "nominal", sort: null }, y: { field: "amount", type: "quantitative", aggregate: "sum" } },
  },
  bindings: { region: "region", amount: "amount" },
  columns: { region: "STRING", amount: "DECIMAL" },
  presentation: null,
  timeout_seconds: 120,
};

/** The engine on this realm and the chart kind registered on the runtime the boot requires (one module cache). */
function chartKind() {
  const engine = loadEngine();
  globalThis.JsRendered = engine;
  globalThis.CSS = { supports };
  globalThis.DatapipelinesChartInteractions = require(interactionsPath); // loaded before the adapter (brief 990 D1)
  const runtime = require(runtimePath);
  const chart = require(chartPath);
  chart.register(runtime);
  return { runtime, chart, engine };
}

/** Every writeDom call of the engine: the number of mark groups each draw wrote. */
function countDraws(engine) {
  const draws = [];
  const writeDom = engine.writeDom;
  engine.writeDom = (primitives, svg, theme, about) => {
    draws.push(primitives.filter((p) => p.role === "mark").length);
    return writeDom(primitives, svg, theme, about);
  };
  return draws;
}

/** A scripted adapter that mounts every occurrence through its kind's REAL create, each on its own fake page. */
function chartAdapter(runtime) {
  return scriptedAdapter({
    mountVisualization: (occurrence, renderer) => {
      const { host } = fakeBrowser();
      return Promise.resolve(runtime._internal.renderers()[renderer.kind].create({ host, occurrence, notify: () => {}, signal: () => {} }));
    },
  });
}

const chartConfig = (visualizations) => configPayload({ visualizations: visualizations || [BAR] });
const settle = (ms) => new Promise((resolve) => setTimeout(resolve, ms || 30));

test("init with charts is init.invalid, whatever it holds, and the message never echoes the host's value (record §4.11)", () => {
  installDom();
  try {
    const { runtime } = chartKind();
    const init = (charts) =>
      runtime.init({
        server: { baseUrl: "", credentials: "session" },
        dashboard: { id: "d1", version: "released" },
        container: fakeElement("div"),
        adapter: scriptedAdapter(),
        charts,
      });
    for (const charts of ["a-library", [], null, { library: "a-library", instance: {} }, { library: "<img src=x>", instance: {} }, 0, false]) {
      assert.throws(
        () => init(charts),
        (error) => error.code === "init.invalid" && error.message === "charts is no longer an option: charts are drawn by the datapipelines client library",
        JSON.stringify(charts),
      );
    }
    // Absent is the only accepted form: the same init without the member mounts.
    assert.doesNotThrow(() => init(undefined).dispose());
  } finally {
    uninstallDom();
  }
});

test("a board with a chart mounts with no declaration from the host, and so does one without", async () => {
  chartKind();
  const plain = await boot({});
  assert.ok(plain.instance, "a board without a chart");
  plain.instance.dispose();
  uninstallDom();
  const { runtime } = chartKind();
  const charted = await boot({ config: chartConfig(), adapter: chartAdapter(runtime) });
  assert.ok(charted.instance, "a board with a chart: the engine is the client library's own");
  charted.instance.dispose();
  uninstallDom();
});

/** Two refreshes of the chart, each answering the frames [script] builds for its refresh id. */
async function chartRefreshes(script) {
  const fetchImpl = fakeFetch();
  const ids = [];
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    ids.push(refreshId);
    return fetchImpl.stream(script(ids.length, refreshId, fetchImpl));
  });
  const { runtime, engine } = chartKind();
  const draws = countDraws(engine);
  const booted = await boot({ fetch: fetchImpl, config: chartConfig(), adapter: chartAdapter(runtime) });
  return Object.assign(booted, { draws, ids, fetchImpl });
}

const renderNotices = (instance) => Object.keys(instance._notifications).filter((key) => key.startsWith("render:"));

test("a chart's render warnings publish once per occurrence per refresh - scope render, the occurrence's name, its refresh - and the next refresh's data frame supersedes them", async () => {
  const published = [];
  const board = await chartRefreshes((n, refreshId, f) => [
    f.frame("visualization_data", {
      refresh_id: refreshId,
      name: "chart",
      type: "visualization",
      // Refresh 1 carries two null categories (ONE warning code); refresh 2 none.
      bindings: n === 1 ? { region: ["North", null, null], amount: [1, 2, 3] } : { region: ["North"], amount: [4] },
      rows: n === 1 ? 3 : 1,
      bytes: 8,
    }),
    f.frame("refresh_completed", { refresh_id: refreshId, status: "COMPLETED", targets: { chart: { outcome: "ok" } } }),
  ]);
  try {
    board.instance._options.onNotification = (notification) => published.push(notification);
    await board.instance.refresh({ scope: "targets", targets: ["chart"] });
    await settle();
    const first = published.filter((notification) => notification.scope === "render");
    assert.equal(first.length, 1, "one code, published once: " + JSON.stringify(first));
    assert.deepEqual(
      { code: first[0].code, severity: first[0].severity, name: first[0].name, refreshId: first[0].refreshId },
      { code: "chart.rule.null-category", severity: "warning", name: "chart", refreshId: board.ids[0] },
    );
    assert.ok(!first[0].message.includes("North") && !/\d/.test(first[0].message), "a fixed sentence, no data and no count: " + first[0].message);
    assert.deepEqual(renderNotices(board.instance), ["render:chart:" + board.ids[0] + ":chart.rule.null-category"]);
    await board.instance.refresh({ scope: "targets", targets: ["chart"] });
    await settle();
    assert.deepEqual(renderNotices(board.instance), [], "the second refresh's data frame retired the first refresh's warning");
    assert.equal(published.filter((notification) => notification.scope === "render").length, 1, "and published nothing of its own");
    assert.equal(board.draws.length, 2, "both refreshes drew");
    assert.ok(board.adapter.log.includes("status:chart:success"), board.adapter.log.join("|"));
  } finally {
    board.instance.dispose();
    uninstallDom();
  }
});

test("a refused token is one warning per token, each naming it: two refused tokens are two notices of one refresh", async () => {
  const published = [];
  const fetchImpl = fakeFetch();
  const ids = [];
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    ids.push(refreshId);
    return fetchImpl.stream([
      fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", bindings: { region: ["North"], amount: [4] }, rows: 1, bytes: 4 }),
      fetchImpl.frame("refresh_completed", { refresh_id: refreshId, status: "COMPLETED", targets: { chart: { outcome: "ok" } } }),
    ]);
  });
  const { runtime } = chartKind();
  const adapter = scriptedAdapter({
    mountVisualization: (occurrence, renderer) => {
      const { host } = fakeBrowser({ declared: { "--chart-grid": "12px", "--chart-dim": "1.4" } });
      return Promise.resolve(runtime._internal.renderers()[renderer.kind].create({ host, occurrence, notify: () => {}, signal: () => {} }));
    },
  });
  const board = await boot({ fetch: fetchImpl, config: chartConfig(), adapter });
  try {
    board.instance._options.onNotification = (notification) => published.push(notification);
    await board.instance.refresh({ scope: "targets", targets: ["chart"] });
    await settle();
    const refused = published.filter((notification) => notification.code === "chart.token-refused");
    assert.equal(refused.length, 2, JSON.stringify(published));
    assert.deepEqual(refused.map((n) => n.message.match(/--chart-[a-z]+/)[0]).sort(), ["--chart-dim", "--chart-grid"]);
    assert.ok(board.adapter.log.includes("status:chart:success"), "the chart drew with the defaults: " + board.adapter.log.join("|"));
  } finally {
    board.instance.dispose();
    uninstallDom();
  }
});

test("no-data (a): refresh 1's data then refresh 2's no-data draws the engine's empty state ONCE, and shows no error and no warning", async () => {
  const published = [];
  const board = await chartRefreshes((n, refreshId, f) =>
    n === 1
      ? [
          f.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", bindings: { region: ["North"], amount: [4] }, rows: 1, bytes: 4 }),
          f.frame("refresh_completed", { refresh_id: refreshId, status: "COMPLETED", targets: { chart: { outcome: "ok" } } }),
        ]
      : [
          // The server's zero-row answer: a no-data status, then the completion naming the same outcome.
          f.frame("visualization_status", { refresh_id: refreshId, name: "chart", type: "visualization", state: "no-data" }),
          f.frame("refresh_completed", { refresh_id: refreshId, status: "COMPLETED", targets: { chart: { outcome: "no-data" } } }),
        ],
  );
  try {
    board.instance._options.onNotification = (notification) => published.push(notification);
    await board.instance.refresh({ scope: "targets", targets: ["chart"] });
    await settle();
    assert.equal(board.draws.length, 1);
    assert.ok(board.draws[0] > 0, "refresh 1 drew marks");
    await board.instance.refresh({ scope: "targets", targets: ["chart"] });
    await settle();
    assert.deepEqual(board.draws, [board.draws[0], 0], "the status frame and the completion drew the empty state ONCE, with no mark");
    // Record §4.3, the no-data row: the draw resolves `no-data` and carries no warning; the card's state says it.
    assert.deepEqual(published.filter((notification) => notification.scope === "render"), [], JSON.stringify(published));
    assert.ok(board.adapter.log.includes("status:chart:no-data"), board.adapter.log.join("|"));
    assert.ok(!board.adapter.log.includes("status:chart:error"), "no error card: " + board.adapter.log.join("|"));
    assert.ok(!published.some((notification) => notification.severity === "error"), JSON.stringify(published));
  } finally {
    board.instance.dispose();
    uninstallDom();
  }
});

test("no-data (b): a no-data carrying refresh 1's id after refresh 2's data leaves the marks untouched and publishes nothing", async () => {
  const published = [];
  const board = await chartRefreshes((n, refreshId, f) => [
    f.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", bindings: { region: ["North"], amount: [n] }, rows: 1, bytes: 4 }),
    f.frame("refresh_completed", { refresh_id: refreshId, status: "COMPLETED", targets: { chart: { outcome: "ok" } } }),
  ]);
  try {
    board.instance._options.onNotification = (notification) => published.push(notification);
    await board.instance.refresh({ scope: "targets", targets: ["chart"] });
    await settle();
    await board.instance.refresh({ scope: "targets", targets: ["chart"] });
    await settle();
    assert.equal(board.draws.length, 2);
    const before = published.length;
    // A late frame of refresh 1 (re-registered so the runtime knows the id): the ownership check runs FIRST.
    board.instance._refreshes[board.ids[0]] = board.instance._refreshes[board.ids[0]] || { id: board.ids[0], targets: ["chart"], ended: false };
    board.instance._onFrame("visualization_status", { refresh_id: board.ids[0], name: "chart", type: "visualization", state: "no-data" });
    await settle();
    assert.equal(board.draws.length, 2, "the marks are untouched");
    assert.equal(published.length, before, "nothing published: " + JSON.stringify(published.slice(before)));
    assert.ok(!board.adapter.log.slice(-3).includes("status:chart:no-data"), board.adapter.log.join("|"));
  } finally {
    board.instance.dispose();
    uninstallDom();
  }
});

/** One refresh of the stub occurrence "chart" whose renderer rejects with [failure], on the first-party composite. */
async function rejectedCard(failure) {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    return fetchImpl.stream([fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", rows: 1, bindings: {} })]);
  });
  const runtime = require(runtimePath);
  runtime._internal.resetRenderers();
  runtime.registerRenderer({ kind: "stub", version: "1", create: () => ({ renderData: () => Promise.reject(failure), resize() {}, dispose() {} }) });
  runtime.registerRenderer({ kind: "table", version: "1", create: () => ({ renderData: () => Promise.resolve("rendered"), resize() {}, dispose() {} }) });
  const published = [];
  const booted = await boot({ fetch: fetchImpl, composite: true, initOptions: { onNotification: (n) => published.push(n) } });
  await booted.instance.refresh({ scope: "targets", targets: ["chart"] });
  // The chart's card is the first: configPayload lists "chart" before "cells".
  const message = () => booted.container.querySelectorAll(".dp-dashboard-card-message")[0].textContent;
  await untilRuntime(() => published.some((n) => n.code === "render.failed"));
  return Object.assign(booted, { message, published });
}

test("D4: an engine refusal's fixed sentence is the card's text; the code reported stays render.failed and no console line is written", async (t) => {
  const calls = t.mock.method(console, "error", () => {});
  const sentence = "Too many series to draw (9, the limit is 8). Group the smaller ones in the query.";
  const refusal = Object.assign(new Error(sentence), { refusal: { code: "chart.too_many_series", sentence } });
  const board = await rejectedCard(refusal);
  try {
    assert.equal(board.message(), sentence, "set as the card's text");
    const failed = board.published.filter((n) => n.code === "render.failed");
    assert.equal(failed.length, 1);
    assert.equal(failed[0].message, "the visualization could not be rendered", "the notification keeps its generic sentence");
    assert.equal(calls.mock.callCount(), 0, "a refusal is the chart's answer, not a fault");
  } finally {
    board.instance.dispose();
    uninstallDom();
  }
});

test("D4: any other rejection keeps today's generic card sentence, its notification and its bounded console line", async (t) => {
  for (const failure of [
    new Error("renderer could not draw"),
    // Not an engine refusal: a code outside chart., a sentence that is not text, an empty one, an over-long one.
    Object.assign(new Error("x"), { refusal: { code: "render.failed", sentence: "Shown?" } }),
    Object.assign(new Error("x"), { refusal: { code: "chart.too_many_rows", sentence: { toString: () => "Shown?" } } }),
    Object.assign(new Error("x"), { refusal: { code: "chart.too_many_rows", sentence: "" } }),
    Object.assign(new Error("x"), { refusal: { code: "chart.too_many_rows", sentence: "y".repeat(301) } }),
  ]) {
    const calls = t.mock.method(console, "error", () => {});
    const board = await rejectedCard(failure);
    try {
      assert.equal(board.message(), "render.failed.", "the code's dictionary text: " + JSON.stringify(failure.refusal || null));
      assert.equal(calls.mock.callCount(), 1, "the bounded console line");
      assert.equal(board.published.filter((n) => n.code === "render.failed").length, 1);
    } finally {
      calls.mock.restore();
      board.instance.dispose();
      uninstallDom();
    }
  }
});

test("D4: a reason that did not come from an engine refusal never puts its own sentence on the card", async () => {
  installDom();
  try {
    const runtime = require(runtimePath);
    runtime._internal.resetRenderers();
    runtime.registerRenderer({ kind: "stub", version: "1", create: () => ({ renderData: () => Promise.resolve("rendered"), resize() {}, dispose() {} }) });
    const container = fakeElement("div");
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: [{ name: "chart", x: 0, y: 0, w: 6, h: 4 }] });
    const occurrence = { name: "chart", renderer: { kind: "stub", version: "1" }, display_name: "Sales", config: {} };
    await adapter.mountVisualization(occurrence, occurrence.renderer);
    // The wire's reason object, or a host's, carrying a sentence of its own.
    adapter.renderStatus(occurrence, { state: "error", reason: { code: "render.failed", refusal: "chart.too_many_rows", sentence: "<b>a sentence from the wire</b>" } });
    const message = container.querySelector(".dp-dashboard-card-message").textContent;
    assert.equal(message, "render.failed.", "the code's dictionary text, never the reason's own words");
  } finally {
    uninstallDom();
  }
});

test("a renderer that THROWS from renderData instead of rejecting is render.failed, and the frame loop keeps going", async () => {
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    return fetchImpl.stream([
      fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", bindings: {}, rows: 1, bytes: 4 }),
      fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "cells", type: "visualization", bindings: {}, rows: 1, bytes: 4 }),
    ]);
  });
  const adapter = scriptedAdapter({
    mountVisualization: (occurrence) =>
      Promise.resolve({
        renderData: (ref) => {
          adapter.log.push("renderData:" + ref.name);
          if (occurrence.name === "chart") throw new Error("a synchronous renderer failure");
          return Promise.resolve("rendered");
        },
      }),
  });
  const { instance } = await boot({ fetch: fetchImpl, adapter });
  try {
    await instance.refresh({ scope: "targets", targets: ["chart", "cells"] });
    await settle();
    assert.ok(adapter.log.includes("status:chart:error"), adapter.log.join("|"));
    assert.ok(adapter.log.includes("notify:render.failed"), adapter.log.join("|"));
    assert.ok(adapter.log.includes("status:cells:success"), "the next frame still rendered: " + adapter.log.join("|"));
  } finally {
    instance.dispose();
    uninstallDom();
  }
});

// #860 R3 — the empty draw is bounded by the same render deadline as a data draw: a renderEmpty that
// never acknowledges drives the SAME error status + notification, and a deadline that fires after the
// empty draw's refresh was superseded publishes nothing (the ownership guard).

test("a hung renderEmpty hits the render deadline and reports error with the render code, drawn once per refresh", async () => {
  const calls = [];
  const hungAdapter = scriptedAdapter({
    mountVisualization: () =>
      Promise.resolve({
        renderData: () => {
          calls.push("renderData");
          return Promise.resolve("rendered");
        },
        renderEmpty: () => {
          calls.push("renderEmpty");
          return new Promise(() => {}); // never settles — the deadline must
        },
      }),
  });
  hungAdapter.renderStatus = (occurrence, status) =>
    hungAdapter.log.push("status:" + occurrence.name + ":" + status.state + (status.reason ? ":" + status.reason.code : ""));
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    return fetchImpl.stream(
      calls.includes("renderData")
        ? [
            fetchImpl.frame("visualization_status", { refresh_id: refreshId, name: "chart", type: "visualization", state: "no-data" }),
            fetchImpl.frame("refresh_completed", { refresh_id: refreshId, status: "COMPLETED", targets: { chart: { outcome: "no-data" } } }),
          ]
        : [
            fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", bindings: { x: [1] }, rows: 1, bytes: 4 }),
          ],
    );
  });
  const { instance } = await boot({ fetch: fetchImpl, adapter: hungAdapter, initOptions: { renderTimeoutMs: 30 } });
  try {
    await instance.refresh({ scope: "targets", targets: ["chart"] });
    await settle();
    assert.deepEqual(calls, ["renderData"], "refresh 1 drew data");
    await instance.refresh({ scope: "targets", targets: ["chart"] });
    await new Promise((resolve) => setTimeout(resolve, 80));
    assert.deepEqual(calls.filter((c) => c === "renderEmpty"), ["renderEmpty"], "the status frame drew the empty state once; the completion did not repeat it");
    assert.ok(hungAdapter.log.includes("status:chart:no-data"), hungAdapter.log.join("|"));
    assert.ok(hungAdapter.log.includes("status:chart:error:render.timeout"), "the deadline drove the render error: " + hungAdapter.log.join("|"));
    assert.ok(hungAdapter.log.includes("notify:render.failed"), hungAdapter.log.join("|"));
  } finally {
    instance.dispose();
  }
});

test("an empty draw whose deadline fires after its refresh was superseded publishes nothing", async () => {
  const calls = [];
  const hungAdapter = scriptedAdapter({
    mountVisualization: () =>
      Promise.resolve({
        renderData: (ref, rows) => {
          calls.push("renderData:" + rows);
          return Promise.resolve("rendered");
        },
        renderEmpty: () => {
          calls.push("renderEmpty");
          return new Promise(() => {}); // refresh 1's empty draw never settles
        },
      }),
  });
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    return fetchImpl.stream(
      calls.length === 0
        ? [
            fetchImpl.frame("visualization_status", { refresh_id: refreshId, name: "chart", type: "visualization", state: "no-data" }),
            fetchImpl.frame("refresh_completed", { refresh_id: refreshId, status: "COMPLETED", targets: { chart: { outcome: "no-data" } } }),
          ]
        : [
            fetchImpl.frame("visualization_data", { refresh_id: refreshId, name: "chart", type: "visualization", bindings: { x: [2] }, rows: 1, bytes: 4 }),
          ],
    );
  });
  const { instance, adapter } = await boot({ fetch: fetchImpl, adapter: hungAdapter, initOptions: { renderTimeoutMs: 30 } });
  try {
    await instance.refresh({ scope: "targets", targets: ["chart"] });
    await settle();
    await instance.refresh({ scope: "targets", targets: ["chart"] });
    await settle();
    assert.ok(adapter.log.includes("status:chart:success"), "refresh 2 drew: " + adapter.log.join("|"));
    await new Promise((resolve) => setTimeout(resolve, 80));
    assert.ok(!adapter.log.includes("status:chart:error"), "the late deadline published nothing: " + adapter.log.join("|"));
    assert.ok(!adapter.log.includes("notify:render.failed"), adapter.log.join("|"));
    assert.ok(!adapter.log.includes("status:chart:no-data") || adapter.log.indexOf("status:chart:success") > adapter.log.indexOf("status:chart:no-data"), "success stands: " + adapter.log.join("|"));
  } finally {
    instance.dispose();
  }
});

test("a failed empty draw stays failed through later no-data frames of the same refresh, and a new refresh can recover", async () => {
  let releaseCompletion;
  const completionGate = new Promise((resolve) => { releaseCompletion = resolve; });
  let emptyStarted;
  const clearStarted = new Promise((resolve) => { emptyStarted = resolve; });
  let refreshId;
  let clears = 0;
  const adapter = scriptedAdapter({
    mountVisualization: () => Promise.resolve({
      renderData: () => Promise.resolve("rendered"),
      renderEmpty: () => {
        clears++;
        emptyStarted();
        return new Promise(() => {});
      },
    }),
  });
  adapter.renderStatus = (occurrence, status) =>
    adapter.log.push("status:" + occurrence.name + ":" + status.state + (status.reason ? ":" + status.reason.code : ""));
  const fetchImpl = fakeFetch();
  fetchImpl.on("/runtime/visualizations", (url, init) => {
    refreshId = JSON.parse(init.body).refresh_id;
    const response = fetchImpl.stream([
      fetchImpl.frame("visualization_status", { refresh_id: refreshId, name: "chart", state: "no-data" }),
      fetchImpl.frame("refresh_completed", { refresh_id: refreshId, status: "COMPLETED", targets: { chart: { outcome: "no-data" } } }),
    ]);
    const originalReader = response.body.getReader;
    response.body.getReader = () => {
      const reader = originalReader();
      let reads = 0;
      return {
        read: async () => {
          if (reads++ === 1) await completionGate;
          return reader.read();
        },
        cancel: reader.cancel,
      };
    };
    return response;
  });
  const { instance } = await boot({ fetch: fetchImpl, adapter, initOptions: { renderTimeoutMs: 30 } });
  const lastStatus = () => adapter.log.filter((line) => line.startsWith("status:chart:")).at(-1);
  try {
    await instance.refresh({ scope: "targets", targets: ["chart"] });
    await clearStarted;
    await new Promise((resolve) => setTimeout(resolve, 80));
    assert.equal(lastStatus(), "status:chart:error:render.timeout", "positive control: the clear actually timed out");
    instance._onFrame("visualization_status", { refresh_id: refreshId, name: "chart", state: "no-data" });
    assert.equal(lastStatus(), "status:chart:error:render.timeout", "a repeated no-data status cannot hide the failed clear");
    releaseCompletion();
    await settle();
    assert.equal(lastStatus(), "status:chart:error:render.timeout", "the later terminal frame cannot hide the failed clear");
    assert.equal(clears, 1);
    assert.equal(adapter.log.filter((line) => line === "notify:render.failed").length, 1);
    fetchImpl.on("/runtime/visualizations", (url, init) => {
      const newerId = JSON.parse(init.body).refresh_id;
      return fetchImpl.stream([
        fetchImpl.frame("visualization_data", { refresh_id: newerId, name: "chart", bindings: { x: [2] }, rows: 1, bytes: 4 }),
        fetchImpl.frame("refresh_completed", { refresh_id: newerId, status: "COMPLETED", targets: { chart: { outcome: "ok" } } }),
      ]);
    });
    await instance.refresh({ scope: "targets", targets: ["chart"] });
    await settle();
    assert.equal(lastStatus(), "status:chart:success", "the failure belongs only to the old refresh");
  } finally {
    releaseCompletion();
    instance.dispose();
  }
});

function viewAsHarness(t, config = { requires_end_user_id: true }, sharedHost = false) {
  const doc = installDom();
  const runtime = require(runtimePath);
  if (!runtime._internal.renderers().stub) {
    runtime.registerRenderer({ kind: "stub", version: 1, create: () => ({ renderData: () => "rendered" }) });
  }
  const chart = doc.createElement("div");
  const filters = sharedHost ? chart : doc.createElement("div");
  const notifications = [];
  const kinds = [];
  const fetcher = fakeFetch();
  const oldStream = [];
  fetcher.otherwise("/runtime/config", () => fetcher.envelope(configPayload({
    parameter_set: { name: "filters" },
    visualizations: [{ name: "chart", renderer: { kind: "stub", version: "1" } }],
    ...config,
  })));
  fetcher.otherwise("/runtime/parameters", (_url, init) => fetcher.envelope(evaluatedState({
    values: { marker: "filters-" + (init.headers["DP-End-User-Id"] || "ordinary") },
    parents: ["year"],
  })));
  fetcher.otherwise("/runtime/visualizations", (_url, init) => {
    const refreshId = JSON.parse(init.body).refresh_id;
    const marker = "chart-" + (init.headers["DP-End-User-Id"] || "ordinary");
    const frames = [
      fetcher.frame("refresh_started", { refresh_id: refreshId }),
      fetcher.frame("visualization_data", { refresh_id: refreshId, name: "chart", rows: 1, bindings: { marker: [marker] } }),
    ];
    if (marker === "chart-PERSON-A") return fetcher.heldStream(frames.join(""), oldStream);
    return fetcher.stream(frames);
  });
  fetcher.otherwise("/abort", () => fetcher.envelope({}));
  const options = {
    server: { credentials: "session" },
    dashboard: { id: "board", version: 7 },
    container: chart,
    parametersContainer: filters,
    host: {
      fetch: fetcher,
      requestHeaders: ({ kind }) => { kinds.push(kind); return {}; },
      onNotification: (value) => notifications.push(value),
      log: () => {},
    },
  };
  const instances = [];
  t.after(() => {
    instances.forEach((instance) => instance.dispose());
    oldStream.forEach((release) => release(""));
    uninstallDom();
  });
  return {
    chart, filters, options, fetcher, notifications, kinds, runtime,
    init(extra) {
      const instance = runtime.init({ ...options, ...extra });
      instances.push(instance);
      return instance;
    },
  };
}

function barrier() {
  let release;
  const promise = new Promise((resolve) => { release = resolve; });
  return { promise, release };
}

async function assertViewAsLatePaints(t, sharedHost) {
  const h = viewAsHarness(t, undefined, sharedHost);
  const paintedA = barrier();
  const paintA = barrier();
  const filtersA = barrier();
  const renderFiltersA = barrier();
  const chartControl = h.chart.appendChild(h.chart.ownerDocument.createElement("button"));
  const filterControl = h.filters.appendChild(h.filters.ownerDocument.createElement("button"));
  const mounts = [];
  const detached = [];
  const instance = h.init({
    endUserId: "PERSON-A",
    ...(sharedHost ? { parametersContainer: undefined } : {}),
    adapterFactory(roots) {
      assert.deepEqual(Object.keys(roots).sort(), ["container", "parametersContainer"]);
      const first = mounts.length === 0;
      const adapter = scriptedAdapter({
        async renderParameters({ values }) {
          if (values.marker === "filters-PERSON-A-HELD") {
            renderFiltersA.release();
            await filtersA.promise;
          }
          roots.parametersContainer.textContent = values.marker;
        },
        mountVisualization() {
          return {
            async renderData(_ref, _rows, bindings) {
              if (first) {
                paintedA.release();
                await paintA.promise;
              }
              roots.container.textContent = bindings.marker[0];
              return "rendered";
            },
            dispose() {
              detached.push([roots.container.parentNode, roots.parametersContainer.parentNode]);
              if (first) throw new Error("failed teardown");
            },
          };
        },
        dispose() {
          detached.push([roots.container.parentNode, roots.parametersContainer.parentNode]);
        },
      });
      mounts.push({ ...roots, adapter });
      return adapter;
    },
  });
  const ready = instance.ready;
  await ready;
  await paintedA.promise;
  h.fetcher.on("/runtime/parameters", (_url, init) => h.fetcher.envelope(evaluatedState({
    values: { marker: "filters-" + (init.headers["DP-End-User-Id"] === "PERSON-A" ? "PERSON-A-HELD" : "PERSON-B") },
  })));
  // Start a parent re-evaluation independently of the already held chart paint.
  mounts[0].adapter.commitCb({ name: "year", type: "parameter" });
  await renderFiltersA.promise;

  const pick = instance.setEndUserId("PERSON-B");
  assert.deepEqual(detached, [[null, null], [null, null]]);
  assert.equal(chartControl.parentNode, h.chart);
  assert.equal(filterControl.parentNode, h.filters);
  await pick;
  assert.equal(instance.ready, ready);
  await settle();
  assert.equal(mounts[1].container.parentNode, h.chart);
  assert.equal(mounts[1].parametersContainer.parentNode, h.filters);
  assert.equal(mounts[1].container.textContent, "chart-PERSON-B");
  assert.equal(mounts[1].parametersContainer.textContent, "filters-PERSON-B");

  const eventCount = h.notifications.length;
  paintA.release();
  filtersA.release();
  mounts[0].adapter.actionCb({ action: "unknown" });
  await settle();
  assert.equal(mounts[1].container.textContent, "chart-PERSON-B");
  assert.equal(mounts[1].parametersContainer.textContent, "filters-PERSON-B");
  assert.equal(h.notifications.length, eventCount);
  assert.doesNotMatch(JSON.stringify(h.notifications), /PERSON-[AB]/);

  const before = h.fetcher.calls.length;
  await instance.setEndUserId("PERSON-B");
  assert.equal(h.fetcher.calls.length, before);
  const stop = instance.setEndUserId(null);
  assert.deepEqual(h.chart.children, sharedHost ? [chartControl, filterControl] : [chartControl]);
  if (!sharedHost) assert.deepEqual(h.filters.children, [filterControl]);
  await stop;
  await instance.setEndUserId(null);
  assert.equal(h.fetcher.calls.filter(({ url }) => url.includes("/visualizations")).length, 2);
  assert.deepEqual(new Set(h.kinds), new Set(["config", "parameters", "refresh", "abort"]));
  for (const { url, init } of h.fetcher.calls) {
    assert.ok(url.endsWith("?version=7"), url);
    if (url.includes("/config") || url.includes("/abort")) assert.equal(init.headers["DP-End-User-Id"], undefined);
    else assert.match(init.headers["DP-End-User-Id"], /^PERSON-[AB]$/);
  }
}

test("View as detaches both old roots before teardown and isolates late paints on separate hosts", async (t) => {
  await assertViewAsLatePaints(t, false);
});

test("View as keeps host controls and isolates late paints when both roots share one host", async (t) => {
  await assertViewAsLatePaints(t, true);
});

test("View as rejects invalid modes and adapter forms before claiming the mount or sending", async (t) => {
  const h = viewAsHarness(t, { requires_end_user_id: false });
  const invalid = { code: "init.invalid" };
  const adapter = scriptedAdapter();
  assert.throws(() => h.init({}), invalid);
  assert.throws(() => h.init({ adapter, adapterFactory: () => adapter }), invalid);
  assert.throws(() => h.init({ adapterFactory: () => ({}) }), invalid);
  for (const value of [null, "", "ends-in-newline\n", "has space", "ñ", "a".repeat(257)]) {
    assert.throws(() => h.init({ adapterFactory: () => adapter, endUserId: value }), invalid);
  }
  assert.throws(() => h.init({ adapter, endUserId: "PERSON-A" }), invalid);
  assert.throws(() => h.init({ adapterFactory: () => adapter, endUserId: "PERSON-A", server: { credentials: { proxyBaseUrl: "" } } }), invalid);
  assert.throws(() => h.init({ adapter, endUserId: "PERSON-A", server: { fixtures: { config: {} } } }), invalid);
  assert.equal(h.chart.getAttribute(h.runtime._internal.MOUNTED_ATTRIBUTE), null);
  assert.equal(h.chart.children.length + h.filters.children.length, 0);
  assert.equal(h.fetcher.calls.length, 0);

  const instance = h.init({ adapter });
  await instance.ready;
  const requests = h.fetcher.calls.length;
  const rendered = adapter.log.slice();
  assert.throws(() => instance.setEndUserId("PERSON-A"), invalid);
  assert.throws(() => instance.setEndUserId(null), invalid);
  assert.deepEqual(adapter.log, rendered);
  assert.equal(h.fetcher.calls.length, requests);
});

for (const [fact, restarts] of [[false, true], [true, false], [undefined, false], ["false", false]]) {
  test("Stop during pending config uses only the active Boolean fact " + fact, async (t) => {
    const h = viewAsHarness(t);
    const first = barrier();
    const second = barrier();
    let loads = 0;
    h.fetcher.on("/runtime/config", async () => {
      const pending = ++loads === 1 ? first : second;
      const requiresIdentity = await pending.promise;
      return h.fetcher.envelope(configPayload({
        parameter_set: { name: "filters" },
        visualizations: [],
        requires_end_user_id: requiresIdentity,
      }));
    });
    const instance = h.init({ adapterFactory: () => scriptedAdapter(), endUserId: "PERSON-A" });
    await settle();
    assert.equal(loads, 1);
    await instance.setEndUserId(null);
    assert.equal(h.chart.children.length + h.filters.children.length, 0);
    await settle();
    assert.equal(loads, 2);
    first.release(false);
    await settle();
    assert.equal(h.fetcher.calls.filter(({ url }) => url.includes("/parameters")).length, 0);

    second.release(fact);
    await settle();
    const evaluations = h.fetcher.calls.filter(({ url }) => url.includes("/parameters"));
    assert.equal(evaluations.length, restarts ? 1 : 0);
    if (restarts) assert.equal(evaluations[0].init.headers["DP-End-User-Id"], undefined);
  });
}

test("View as keeps the bootstrap ready barrier through a superseded pick and cleans up a failed mount", async (t) => {
  const h = viewAsHarness(t);
  const first = barrier();
  h.fetcher.on("/runtime/config", () => first.promise);
  const previousMounts = [];
  let failMount = false;
  const instance = h.init({
    parametersContainer: undefined,
    adapterFactory(roots) {
      previousMounts.push(roots);
      return scriptedAdapter({
        mountLayout() {
          if (failMount) throw new Error("private renderer text");
        },
      });
    },
  });
  const ready = instance.ready;
  await settle();
  const picked = instance.setEndUserId("PERSON-B");
  await settle();
  const replacement = h.fetcher.envelope(configPayload({ visualizations: [], requires_end_user_id: true }));
  first.release(replacement);
  await picked;
  await ready;
  assert.equal(instance.ready, ready);
  assert.equal(h.chart.children.length, 2);

  failMount = true;
  await assert.rejects(instance.setEndUserId("PERSON-C"), { code: "bootstrap.failed", message: "the dashboard could not be mounted" });
  assert.equal(instance.ready, ready);
  assert.equal(h.chart.children.length, 0);
  for (const { container, parametersContainer } of previousMounts) {
    assert.equal(container.parentNode, null);
    assert.equal(parametersContainer.parentNode, null);
  }
  assert.equal(h.fetcher.calls.filter(({ url }) => url.includes("/visualizations")).length, 1);
});

test("View as detaches the shipped composite's roots on suspension, local Stop and disposal", async (t) => {
  const h = viewAsHarness(t);
  const mounts = [];
  const instance = h.init({
    endUserId: "PERSON-B",
    adapterFactory(roots) {
      mounts.push(roots);
      return h.runtime.adapters(roots.container, { parametersContainer: roots.parametersContainer });
    },
  });
  await instance.ready;
  assert.ok(h.chart.querySelector(".dp-dashboard-card"));
  assert.ok(h.filters.querySelector(".dp-dashboard-parameter"));

  h.fetcher.on("/abort", () => h.fetcher.error("auth.session_expired", 401));
  // A fresh stream remains active until the hit to its headerless abort suspends the dashboard.
  const streams = [];
  h.fetcher.on("/runtime/visualizations", () => h.fetcher.heldStream("", streams));
  const refreshId = await instance.refresh({ scope: "all" });
  await settle();
  await instance.abort(refreshId);
  assert.equal(mounts[0].container.parentNode, null);
  assert.equal(mounts[0].parametersContainer.parentNode, null);
  assert.equal(h.chart.children.length + h.filters.children.length, 0);

  assert.throws(() => instance.setEndUserId("PERSON-C"), { code: "session.ended" });
  const beforeStop = h.fetcher.calls.length;
  await instance.setEndUserId(null);
  assert.equal(h.fetcher.calls.length, beforeStop);

  await instance.recover("retry");
  assert.equal(h.chart.children.length + h.filters.children.length, 0);
  h.fetcher.on("/abort", () => h.fetcher.envelope({}));
  await instance.setEndUserId("PERSON-C");
  assert.ok(h.chart.querySelector(".dp-dashboard-card"));
  assert.ok(h.filters.querySelector(".dp-dashboard-parameter"));
  instance.dispose();
  assert.equal(h.chart.children.length + h.filters.children.length, 0);
  assert.throws(() => instance.setEndUserId(null), { code: "dashboard.disposed" });
  streams.forEach((release) => release(""));
});

test("View as retry after a draft edit only restarts ordinary work with the new false config", async (t) => {
  const h = viewAsHarness(t);
  let requiresIdentity = true;
  h.fetcher.on("/runtime/config", () => h.fetcher.envelope(configPayload({
    parameter_set: { name: "filters" },
    visualizations: [{ name: "chart", renderer: { kind: "stub", version: "1" } }],
    requires_end_user_id: requiresIdentity,
  })));
  const instance = h.init({ endUserId: "PERSON-B", adapterFactory: () => scriptedAdapter() });
  const ready = instance.ready;
  await ready;
  const sends = () => h.fetcher.calls.filter(({ url }) => /\/(parameters|visualizations)\?/.test(url));
  await untilRuntime(() => sends().length === 2);
  await instance.setEndUserId(null);
  await settle();
  assert.equal(h.chart.children.length + h.filters.children.length, 0);
  const original = sends().slice();
  assert.deepEqual(original.map(({ init }) => init.headers["DP-End-User-Id"]), ["PERSON-B", "PERSON-B"]);

  await instance.recover("retry");
  assert.deepEqual(sends(), original);
  requiresIdentity = false;
  await instance.recover("retry");
  await untilRuntime(() => sends().length === original.length + 2);
  assert.equal(instance.ready, ready);
  const ordinary = sends().slice(original.length);
  assert.deepEqual(ordinary.map(({ url }) => url.split("/").at(-1)), ["parameters?version=7", "visualizations?version=7"]);
  assert.ok(ordinary.every(({ init }) => init.headers["DP-End-User-Id"] === undefined));
});

async function assertRetiredWrites(t, action, composite, sharedHost) {
  const h = viewAsHarness(t, undefined, sharedHost);
  const startChart = barrier();
  const startFilters = barrier();
  const paintChart = barrier();
  const paintFilters = barrier();
  const writes = [];
  t.after(() => {
    paintChart.release();
    paintFilters.release();
  });
  const mounts = [];
  const instance = h.init({
    endUserId: "PERSON-A",
    parametersContainer: sharedHost ? undefined : h.filters,
    adapterFactory(roots) {
      const adapter = composite
        ? h.runtime.adapters(roots.container, { parametersContainer: roots.parametersContainer })
        : scriptedAdapter();
      const entry = { roots, commit: null, detachedAtDispose: null };
      const first = mounts.length === 0;
      mounts.push(entry);
      const registerCommit = adapter.onCommit.bind(adapter);
      const renderParameters = adapter.renderParameters.bind(adapter);
      const mountVisualization = adapter.mountVisualization.bind(adapter);
      const dispose = adapter.dispose.bind(adapter);
      adapter.onCommit = (commit) => {
        entry.commit = commit;
        return registerCommit(commit);
      };
      adapter.renderParameters = async (data, options) => {
        if (first && data.values.marker === "late-filter") {
          startFilters.release();
          await paintFilters.promise;
          roots.parametersContainer.textContent = "retired filter output";
          writes.push("filters");
        }
        return renderParameters(data, options);
      };
      adapter.mountVisualization = async (...args) => {
        const renderer = await mountVisualization(...args);
        if (!first) return renderer;
        const renderData = renderer.renderData.bind(renderer);
        renderer.renderData = async (...frame) => {
          startChart.release();
          await paintChart.promise;
          roots.container.textContent = "retired chart output";
          writes.push("chart");
          return renderData(...frame);
        };
        return renderer;
      };
      adapter.dispose = () => {
        entry.detachedAtDispose = [roots.container.parentNode, roots.parametersContainer.parentNode];
        return dispose();
      };
      return adapter;
    },
  });
  await instance.ready;
  await startChart.promise;
  h.fetcher.on("/runtime/parameters", (_url, init) => h.fetcher.envelope(evaluatedState({
    values: { marker: init.headers["DP-End-User-Id"] === "PERSON-A" ? "late-filter" : "replacement-filter" },
    parents: ["year"],
  })));
  mounts[0].commit({ name: "year", type: "parameter" });
  await startFilters.promise;

  if (action === "switch") await instance.setEndUserId("PERSON-B");
  if (action === "stop") await instance.setEndUserId(null);
  if (action === "dispose") instance.dispose();
  if (action === "suspend") {
    h.fetcher.on("/abort", () => h.fetcher.error("auth.session_expired", 401));
    const started = h.fetcher.calls.find(({ url }) => url.includes("/runtime/visualizations"));
    await instance.abort(JSON.parse(started.init.body).refresh_id);
  }
  const activeCharts = [...h.chart.children];
  const activeFilters = [...h.filters.children];
  assert.deepEqual(mounts[0].detachedAtDispose, [null, null]);
  assert.equal(activeCharts.length, action === "switch" ? (sharedHost ? 2 : 1) : 0);
  assert.equal(activeFilters.length, activeCharts.length);

  paintChart.release();
  paintFilters.release();
  await untilRuntime(() => writes.length === 2);
  assert.deepEqual(h.chart.children, activeCharts);
  assert.deepEqual(h.filters.children, activeFilters);
  assert.equal(mounts[0].roots.container.parentNode, null);
  assert.equal(mounts[0].roots.parametersContainer.parentNode, null);
  assert.doesNotMatch(JSON.stringify(h.notifications), /retired (chart|filter) output/);
}

for (const action of ["switch", "stop", "suspend", "dispose"]) {
  for (const composite of [false, true]) {
    for (const sharedHost of [false, true]) {
      const adapter = composite ? "composite" : "custom adapter";
      const layout = sharedHost ? "shared host" : "separate hosts";
      test(`View as leaves late chart and filter writes detached across ${action}, ${adapter}, ${layout}`, async (t) => {
        await assertRetiredWrites(t, action, composite, sharedHost);
      });
    }
  }
}
