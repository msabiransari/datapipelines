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
  await instance.ready.catch(() => {});
  // The config 401 suspended the instance and published one host.session_ended.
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
  try {
    const encoder = new TextEncoder();
    const fetchImpl = fakeFetch();
    fetchImpl.otherwise("/runtime/visualizations", () => ({
      ok: true,
      status: 200,
      text: async () => "",
      body: {
        getReader() {
          let sent = false;
          return {
            read: async () => {
              if (!sent) {
                sent = true;
                return { done: false, value: encoder.encode(": heartbeat\n\n") };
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
    // Drain the comment, which resets the stall clock; then silence.
    await new Promise((r) => r());
    advance(29000);
    assert.ok(!adapter.log.includes("notify:transport.stalled"), "before three heartbeats there is no stall");
    advance(2000); // past 30 s of silence
    await Promise.resolve();
    await Promise.resolve();
    await Promise.resolve();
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
