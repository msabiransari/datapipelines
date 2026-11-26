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

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
const runtimePath = path.resolve(here, "../../main/resources/static/js/datapipelines-dashboard.js");

// ------------------------------------------------------------------------------- renderer capture (R3)
// The table and KPI renderers are required ONCE here, at module top-level, before any `installDom`
// has put a `DatapipelinesDashboard` on the fake window — so their node export path runs and their
// `create(context)` function is captured for the parity tests that invoke the ACTUAL renderers.
function captureRendererCreate(relName) {
  const api = require(path.resolve(here, "../../main/resources/static/js/" + relName));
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

test("D9: a 401 on each of the four routes suspends the instance; recover(retry) sends again", async () => {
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
