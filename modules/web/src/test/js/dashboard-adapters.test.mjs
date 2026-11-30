// The dashboard adapters (#10, the implementation spec's §10.3): the composite adapter's contract
// functions and the table/KPI renderers' text-only DOM. Node's built-in runner; the fake DOM is the
// same shape the runtime tests install.

import test from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import path from "node:path";

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
const resolveStatic = (name) => path.resolve(here, "../../main/resources/static/js/" + name);

// ---------------------------------------------------------------------------------------------- fake DOM

function fakeElement(tag) {
  const attrs = {};
  const children = [];
  const el = {
    tagName: (tag || "div").toUpperCase(),
    attrs,
    children,
    style: {},
    className: "",
    // Real-DOM semantics: a direct assignment wins (the runtime sets leaf text), otherwise the
    // value composes from the children (text nodes' text, elements' own textContent) — the
    // #498 error row is appendChild-composed, so reading its textContent must see the parts.
    get textContent() {
      if (el._text !== undefined) return el._text;
      return children
        .map((c) => (c.nodeType === 3 ? c.text : c.textContent))
        .join("");
    },
    set textContent(v) {
      el._text = String(v);
    },
    innerHTML: null, // written by NOBODY under test — the rendering rule
    scope: null,
    clientWidth: 0,
    parentNode: null,
    firstChild: null,
    value: "",
    disabled: false,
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
    addEventListener(type, fn) {
      (el.listeners ||= {})[type] = (el.listeners[type] || []).concat(fn);
    },
    fire(type, event) {
      ((el.listeners || {})[type] || []).forEach((fn) => fn.call(el, event || {}));
    },
    querySelector(selector) {
      return el.querySelectorAll(selector)[0] || null;
    },
    querySelectorAll(selector) {
      const out = [];
      const classWanted = selector.startsWith(".") ? selector.slice(1) : null;
      const attrMatch = selector.startsWith("[") ? /^\[([a-z-]+)/.exec(selector) : null;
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

function installDom() {
  const doc = { body: fakeElement("body"), head: fakeElement("head"), cookie: "" };
  doc.getElementById = () => null;
  doc.createElement = (tag) => fakeElement(tag);
  doc.createTextNode = (text) => ({ text: String(text), nodeType: 3 });
  doc.querySelectorAll = () => [];
  globalThis.document = doc;
  globalThis.window = {
    document: doc,
    getComputedStyle: () => ({ color: "color(srgb 0.1 0.2 0.3)" }),
    requestAnimationFrame: (callback) => {
      callback();
      return 1;
    },
  };
  return doc;
}

function uninstallDom() {
  delete globalThis.document;
  delete globalThis.window;
}

// D6 — the table/KPI renderers format through the runtime's seam; a host-less seam is the default.
function defaultFormat(runtime) {
  const seam = runtime._internal.hostSeam(null, null);
  return { number: seam.formatNumber, date: seam.formatDate };
}

// #543 — fixture transport, but the real bootstrap, composite and action gate.
async function actionBoard({ adapter, config: overrides = {}, wrap } = {}) {
  const runtime = require(resolveStatic("datapipelines-dashboard.js"));
  if (!runtime._internal.renderers().table) {
    runtime.registerRenderer({ kind: "table", version: "1", create: () => ({ renderData: () => Promise.resolve("rendered") }) });
  }
  const container = fakeElement("div");
  const panel = fakeElement("aside");
  const config = Object.assign({
    configuration_id: "actions-config",
    layout: { columns: 12, grid: [] }, visualizations: [], parameter_set: null,
    actions: [{ name: "refresh_all", type: "refresh", scope: "all", initial: false }],
    action_controls: [{ name: "apply", label: "Apply", action: "refresh_all" }],
  }, overrides);
  const composite = adapter || runtime.adapters(container, { parametersContainer: panel });
  // #548 — `wrap` sees the adapter before init and a holder whose `instance` is set before bootstrap's first await.
  const holder = {};
  if (wrap) wrap(composite, holder);
  const instance = runtime.init({
    server: { fixtures: { config } }, dashboard: { id: "actions-board", version: "released" },
    container, adapter: composite,
  });
  holder.instance = instance;
  await instance.ready;
  return { instance, adapter: composite, container, panel };
}

// #548 — what the one gate would throw right now: the oracle is the gate itself, never the published value.
function gateRefusal(instance) {
  try {
    instance._requireActionGate();
    return null;
  } catch (error) {
    return error.code;
  }
}

// #548 — the composite's described note for a button: the element `aria-describedby` names, or null.
function describedNote(panel, button) {
  const id = button.getAttribute("aria-describedby");
  if (!id) return null;
  return panel.querySelectorAll(".dp-dashboard-actions-note").find((note) => note.getAttribute("id") === id) || null;
}

const AVAILABILITY_SENTENCES = {
  "actions.locked": "Applying is paused while the parameters are checked.",
  "actions.not_ready": "The dashboard is still loading.",
  "parameters.invalid": "Fix the parameter errors to apply.",
};

test("#543: a configured explicit control renders its authored label as text in the pane and survives every parameter render", async () => {
  installDom();
  let instance;
  try {
    const board = await actionBoard();
    instance = board.instance;
    await board.adapter.renderParameters(compositeState());
    const buttons = board.panel.querySelectorAll(".dp-dashboard-action-control");
    assert.equal(buttons.length, 1, "the explicit Apply button must render");
    const button = buttons[0];
    assert.equal(button.tagName, "BUTTON");
    assert.equal(button.getAttribute("type"), "button");
    assert.equal(button.textContent, "Apply");
    assert.equal(button.getAttribute("data-dp-action-control"), "apply");
    assert.equal(button.getAttribute("data-dp-action"), "refresh_all");
    assert.ok(button.className.includes("ds-button ds-button-primary"));
    await board.adapter.renderParameters(compositeState({ parameter_revision: 4 }));
    assert.equal(board.panel.querySelectorAll(".dp-dashboard-action-control").length, 1);
    const root = board.adapter.parametersRoot;
    assert.equal(root.children.at(-1).className, "dp-dashboard-actions", "actions follow every parameter row");
    board.adapter.renderActionControls([
      { name: "unsafe", label: '<img src=x onerror="alert(1)">', action: "refresh_all" },
      { name: "fallback", action: "refresh_all" },
    ]);
    const replaced = board.panel.querySelectorAll(".dp-dashboard-action-control");
    assert.equal(replaced.length, 2, "replacing controls never duplicates the actions row");
    assert.equal(replaced[0].textContent, '<img src=x onerror="alert(1)">');
    assert.equal(replaced[0].innerHTML, null, "authored text never reaches innerHTML");
    assert.equal(replaced[1].textContent, "fallback");
    board.adapter.renderActionControls([]);
    assert.equal(board.panel.querySelectorAll(".dp-dashboard-actions").length, 0);
  } finally {
    if (instance) instance.dispose();
    uninstallDom();
  }
});

test("#543: a press emits onAction and the runtime refresh receives the action scope and targets", async () => {
  installDom();
  let instance;
  try {
    const board = await actionBoard({ config: {
      actions: [{ name: "refresh_all", type: "refresh", scope: "targets", targets: ["chart"], initial: false }],
      visualizations: [{ name: "chart", renderer: { kind: "table", version: "1" }, config: {} }],
    } });
    instance = board.instance;
    const actions = [];
    const streamBodies = [];
    const originalRegister = board.adapter.onAction;
    board.adapter.onAction = function (callback) {
      originalRegister.call(this, (payload) => { actions.push(payload); callback(payload); });
    };
    instance._wrapCallbacks();
    // Capture at the transport boundary; do not replace refresh or the action gate.
    const originalStream = instance._fixtureStream;
    instance._fixtureStream = function (body, handlers) {
      streamBodies.push(body);
      return originalStream.call(this, body, handlers);
    };
    board.panel.querySelector(".dp-dashboard-action-control")?.fire("click");
    await new Promise((resolve) => setImmediate(resolve));
    assert.deepEqual(actions, [{ action: "refresh_all", name: "apply", type: "action_control" }], "a press must reach onAction");
    assert.equal(streamBodies.length, 1);
    assert.equal(streamBodies[0].scope, "targets");
    assert.deepEqual(streamBodies[0].targets, ["chart"]);
  } finally {
    if (instance) instance.dispose();
    uninstallDom();
  }
});

test("#543: no parameter set still mounts the parameters root with the explicit button", async () => {
  installDom();
  let instance;
  try {
    const board = await actionBoard();
    instance = board.instance;
    assert.equal(board.panel.querySelectorAll(".dp-dashboard-action-control").length, 1);
    assert.equal(board.adapter.parametersRoot.parentNode, board.panel);
    assert.equal(board.panel.querySelectorAll(".dp-dashboard-parameter").length, 0);
  } finally {
    if (instance) instance.dispose();
    uninstallDom();
  }
});

test("#543: a button press during a real pending evaluation is refused, then a valid evaluation permits it", async () => {
  installDom();
  let instance;
  try {
    const board = await actionBoard();
    instance = board.instance;
    const notices = [];
    board.adapter.notify = (notice) => { notices.push(notice); };
    let resolveEvaluation;
    instance._call = () => new Promise((resolve) => { resolveEvaluation = resolve; });
    const streamBodies = [];
    const originalStream = instance._fixtureStream;
    instance._fixtureStream = function (body, handlers) {
      streamBodies.push(body);
      return originalStream.call(this, body, handlers);
    };
    const pending = instance._evaluateParameters("parent_change");
    // #548 — the press while the gate is closed is suppressed in the composite: the button says why instead.
    const lockedButton = board.panel.querySelector(".dp-dashboard-action-control");
    assert.equal(lockedButton.getAttribute("aria-disabled"), "true", "a pending evaluation makes Apply unavailable");
    assert.equal(describedNote(board.panel, lockedButton)?.textContent, AVAILABILITY_SENTENCES["actions.locked"]);
    lockedButton.fire("click");
    await new Promise((resolve) => setImmediate(resolve));
    assert.equal(streamBodies.length, 0, "no refresh crosses a pending evaluation");
    await assert.rejects(instance.refresh({ scope: "all" }), (error) => error.code === "actions.locked",
      "the runtime gate stays authoritative for a programmatic press");
    assert.equal(streamBodies.length, 0, "the refused programmatic press sends nothing");
    resolveEvaluation(compositeState());
    await pending;
    board.panel.querySelector(".dp-dashboard-action-control").fire("click");
    await new Promise((resolve) => setImmediate(resolve));
    assert.equal(streamBodies.length, 1, "the accepted evaluation reopens the gate");
    assert.equal(streamBodies[0].scope, "all");
    const invalid = instance._evaluateParameters("parent_change");
    resolveEvaluation(compositeState({ valid: false }));
    await invalid;
    const invalidButton = board.panel.querySelector(".dp-dashboard-action-control");
    assert.equal(invalidButton.getAttribute("aria-disabled"), "true", "invalid parameters make Apply unavailable");
    assert.equal(describedNote(board.panel, invalidButton)?.textContent, AVAILABILITY_SENTENCES["parameters.invalid"]);
    invalidButton.fire("click");
    await new Promise((resolve) => setImmediate(resolve));
    assert.equal(streamBodies.length, 1, "invalid parameters still refuse a press");
    await assert.rejects(instance.refresh({ scope: "all" }), (error) => error.code === "parameters.invalid");
    assert.equal(streamBodies.length, 1, "the refused programmatic press sends nothing");
    assert.ok(!notices.some((notice) => notice.code === "actions.locked" || notice.code === "parameters.invalid"),
      "a suppressed press publishes no refusal: the button already said why");
  } finally {
    if (instance) instance.dispose();
    uninstallDom();
  }
});

for (const withHook of [true, false]) {
  test(`#543: bootstrap ${withHook ? "dispatches resolved explicit controls after layout through the optional hook" : "still boots an adapter without the optional hook"}`, async () => {
    installDom();
    let instance;
    try {
      const runtime = require(resolveStatic("datapipelines-dashboard.js"));
      const events = [];
      const notices = [];
      const adapter = Object.fromEntries(runtime._internal.REQUIRED_ADAPTER_FUNCTIONS.map((name) => [name, () => {}]));
      adapter.mountLayout = () => { events.push("layout"); };
      adapter.notify = (notice) => { notices.push(notice); };
      if (withHook) adapter.renderActionControls = (controls) => { events.push(controls); };
      ({ instance } = await actionBoard({ adapter, config: {
        actions: [
          { name: "refresh_all", type: "refresh", scope: "targets", targets: ["chart"] },
          { name: "unsupported", type: "other" },
        ],
        action_controls: [
          { name: "bound", parameter: "limit", action: "refresh_all" },
          { name: "apply", label: "Apply", action: "refresh_all" },
          { name: "bad", action: "missing" },
          { name: "bad_type", action: "unsupported" },
        ],
      } }));
      if (withHook) {
        assert.deepEqual(events, ["layout", [{ name: "apply", label: "Apply", action: "refresh_all", scope: "targets", targets: ["chart"] }]], "the optional hook receives resolved button controls after layout");
        assert.ok(notices.some((n) => n.code === "actions.unknown" && n.severity === "warning"));
      } else {
        assert.deepEqual(events, ["layout"]);
      }
    } finally {
      if (instance) instance.dispose();
      uninstallDom();
    }
  });
}

// ------------------------------------------------------------------------------- #548 action availability

test("#548: the published availability equals the gate's refusal at every transition", async () => {
  installDom();
  let instance;
  try {
    const published = [];
    const board = await actionBoard({
      wrap(composite, holder) {
        const original = composite.renderActionAvailability;
        composite.renderActionAvailability = function (availability) {
          published.push({ availability, gate: gateRefusal(holder.instance) });
          return original.call(this, availability);
        };
      },
    });
    instance = board.instance;
    const last = () => published.at(-1).availability;
    const agrees = (step) => {
      for (const entry of published) {
        assert.equal(entry.availability.reason, entry.gate, `${step}: a publish disagreed with the gate at its moment`);
        assert.equal(entry.availability.available, entry.gate === null, `${step}: available mirrors the reason`);
      }
      assert.equal(last().reason, gateRefusal(instance), `${step}: the last publish is the gate now`);
    };
    // Bootstrap: unavailable from the first draw of the buttons, then open once ready.
    assert.deepEqual(published.map((entry) => entry.availability.reason), ["actions.not_ready", null]);
    agrees("bootstrap");

    let resolveEvaluation;
    instance._call = () => new Promise((resolve) => { resolveEvaluation = resolve; });
    const pending = instance._evaluateParameters("parent_change");
    assert.equal(last().reason, "actions.locked");
    agrees("pending evaluation");
    resolveEvaluation(compositeState());
    await pending;
    assert.equal(last().reason, null);
    agrees("valid answer");

    const invalid = instance._evaluateParameters("parent_change");
    resolveEvaluation(compositeState({ valid: false }));
    await invalid;
    assert.equal(last().reason, "parameters.invalid");
    agrees("invalid answer");

    const retry = instance._evaluateParameters("retry");
    assert.equal(last().reason, "actions.locked");
    resolveEvaluation(compositeState());
    await retry;
    assert.equal(last().reason, null);
    agrees("valid retry");

    const expiring = instance._evaluateParameters("parent_change");
    assert.equal(last().reason, "actions.locked");
    // The timer's own path, without waiting for it: the deadline expires the attempt it was armed for.
    const expired = instance._lock;
    instance._clearLockTimer(expired);
    instance._lockExpired(expired);
    assert.equal(last().reason, null, "a lock timeout reopens the gate over the last applied (valid) state");
    agrees("lock timeout");
    resolveEvaluation(compositeState({ valid: false }));
    await assert.rejects(expiring, (error) => error.code === "parameters.superseded");
    assert.equal(last().reason, null, "the late answer after the timeout changes nothing");
    agrees("late answer");

    // The supersede path is the parameters-only form's; its transport is held, the lock handling is the runtime's.
    instance._parametersOnly = true;
    instance._init.parameterSet = { id: "ps-548", version: 1 };
    instance._streamEvaluateParameters = () => new Promise(() => {});
    const before = published.length;
    instance._evaluateParameters("commit");
    instance._evaluateParameters("commit");
    assert.deepEqual(published.slice(before).map((entry) => entry.availability.reason), ["actions.locked"],
      "a supersede never publishes the instant between releasing n and acquiring n+1");
    agrees("supersede");
    const superseding = instance._lock;
    instance._clearLockTimer(superseding);
    instance._lockExpired(superseding);
    instance._parametersOnly = false;
    assert.equal(last().reason, null);

    const quiet = published.length;
    await instance.reset();
    assert.equal(published.length, quiet, "reset keeps the applied validity, so nothing is republished");
    agrees("reset");

    instance._fixtureStream = () => ({ close() {} });
    const refreshing = instance.refresh({ scope: "all" });
    assert.equal(gateRefusal(instance), null, "an in-flight refresh does not close the gate");
    assert.equal(last().reason, null);
    agrees("in-flight refresh");
    refreshing.catch(() => {});
  } finally {
    if (instance) instance.dispose();
    uninstallDom();
  }
});

test("#548: the runtime assigns the gate's four inputs only through _setGate and the constructor", () => {
  const fs = require("node:fs");
  const source = fs.readFileSync(resolveStatic("datapipelines-dashboard.js"), "utf8");
  const span = (start, end) => {
    const from = source.indexOf(start);
    assert.notEqual(from, -1, `the scan anchor '${start}' must exist`);
    const to = source.indexOf(end, from);
    assert.notEqual(to, -1);
    return [from, to + end.length];
  };
  const constructor = span("function DashboardInstance(initOptions, env) {", "\n  }\n");
  const setter = span("DashboardInstance.prototype._setGate = function", "\n  };\n");
  const inside = (index, [from, to]) => index >= from && index < to;
  const writes = [...source.matchAll(/\b(?:this|self)\._(lock|bootstrapped|disposed|parameters)\b\s*=(?!=)/g)];
  const stray = writes.filter((m) => !inside(m.index, constructor) && !inside(m.index, setter))
    .map((m) => `${m[0]} at line ${source.slice(0, m.index).split("\n").length}`);
  assert.deepEqual(stray, [], "every gate-input write goes through _setGate");
  const initialisers = writes.filter((m) => inside(m.index, constructor)).map((m) => m[1]).sort();
  assert.deepEqual(initialisers, ["bootstrapped", "disposed", "lock", "parameters"], "non-vacuity: the constructor's four initialisers");
  const calls = (source.match(/\._setGate\(/g) || []).length;
  assert.ok(calls >= 10, `non-vacuity: at least ten _setGate( call sites, found ${calls}`);
});

test("#548: before ready the composite's button is unavailable with the loading sentence; after ready both are gone", async () => {
  installDom();
  let instance;
  try {
    let snapshot = null;
    const board = await actionBoard({
      config: { visualizations: [{ name: "chart", renderer: { kind: "table", version: "1" }, config: {} }] },
      wrap(composite, holder) {
        const mount = composite.mountVisualization;
        composite.mountVisualization = function (...args) {
          const button = composite.parametersRoot.querySelector(".dp-dashboard-action-control");
          const note = describedNote(composite.parametersRoot, button);
          snapshot = {
            disabled: button.getAttribute("aria-disabled"),
            note: note && note.textContent,
            hidden: note && note.className.includes("dp-dashboard-actions-note-visually-hidden"),
            gate: gateRefusal(holder.instance),
          };
          return mount.apply(this, args);
        };
      },
    });
    instance = board.instance;
    assert.deepEqual(snapshot, { disabled: "true", note: "The dashboard is still loading.", hidden: true, gate: "actions.not_ready" });
    const button = board.panel.querySelector(".dp-dashboard-action-control");
    assert.equal(button.getAttribute("aria-disabled"), null, "ready: available");
    assert.equal(button.getAttribute("aria-describedby"), null, "ready: no description");
    assert.equal(board.panel.querySelector(".dp-dashboard-actions-note").textContent, "", "ready: the note is empty");
    assert.equal(button.disabled, false, "never the disabled property: focus stays on the button");
  } finally {
    if (instance) instance.dispose();
    uninstallDom();
  }
});

test("#548: every parameter re-render rebuilds the buttons with the current availability; only the invalid sentence shows", async () => {
  installDom();
  let instance;
  try {
    const board = await actionBoard();
    instance = board.instance;
    board.adapter.renderActionAvailability({ available: false, reason: "parameters.invalid" });
    await board.adapter.renderParameters(compositeState({ valid: false }));
    let button = board.panel.querySelector(".dp-dashboard-action-control");
    let note = describedNote(board.panel, button);
    assert.equal(button.getAttribute("aria-disabled"), "true", "a re-render keeps the button unavailable");
    assert.equal(note.textContent, AVAILABILITY_SENTENCES["parameters.invalid"]);
    assert.equal(note.className, "dp-dashboard-actions-note", "the fixable state's sentence is visible");
    assert.equal(note.parentNode.className, "dp-dashboard-actions", "the note lives in the actions row");
    assert.equal(note.innerHTML, null, "the sentence is text, never markup");
    const firstId = note.getAttribute("id");
    assert.match(firstId, /^dp-actions-note-[0-9a-f-]+-\d+$/, "the id is the adapter token and a counter, never data");

    for (const reason of ["actions.locked", "actions.not_ready"]) {
      board.adapter.renderActionAvailability({ available: false, reason });
      await board.adapter.renderParameters(compositeState({ parameter_revision: 5 }));
      button = board.panel.querySelector(".dp-dashboard-action-control");
      note = describedNote(board.panel, button);
      assert.equal(button.getAttribute("aria-disabled"), "true");
      assert.equal(note.textContent, AVAILABILITY_SENTENCES[reason]);
      assert.ok(note.className.includes("dp-dashboard-actions-note-visually-hidden"), `${reason} is described, not shown`);
      assert.notEqual(note.getAttribute("id"), firstId, "a rebuilt note takes a fresh id");
    }

    board.adapter.renderActionAvailability({ available: true, reason: null });
    await board.adapter.renderParameters(compositeState({ parameter_revision: 6 }));
    button = board.panel.querySelector(".dp-dashboard-action-control");
    assert.equal(button.getAttribute("aria-disabled"), null);
    assert.equal(button.getAttribute("aria-describedby"), null);
    assert.equal(board.panel.querySelectorAll(".dp-dashboard-actions-note").length, 1, "one note per actions row");
    assert.equal(board.panel.querySelector(".dp-dashboard-actions-note").textContent, "");
  } finally {
    if (instance) instance.dispose();
    uninstallDom();
  }
});

test("#548: a press while unavailable calls nothing and stops the click; a press while available is forwarded", async () => {
  installDom();
  let instance;
  try {
    const board = await actionBoard();
    instance = board.instance;
    const actions = [];
    board.adapter.onAction((payload) => actions.push(payload));
    const press = () => {
      const event = { stopped: false, stopPropagation() { this.stopped = true; } };
      board.panel.querySelector(".dp-dashboard-action-control").fire("click", event);
      return event.stopped;
    };
    board.adapter.renderActionAvailability({ available: false, reason: "actions.locked" });
    assert.equal(press(), true, "an unavailable press stops before the page's filters-panel listener");
    assert.deepEqual(actions, [], "an unavailable press reaches no listener");
    board.panel.querySelector(".dp-dashboard-action-control").fire("click");
    assert.deepEqual(actions, [], "a press with no event object is suppressed as well");
    board.adapter.renderActionAvailability({ available: true, reason: null });
    assert.equal(press(), false, "an available press propagates as before");
    assert.deepEqual(actions, [{ action: "refresh_all", name: "apply", type: "action_control" }]);
  } finally {
    if (instance) instance.dispose();
    uninstallDom();
  }
});

for (const variant of ["recorded", "absent", "throwing"]) {
  test(`#548: an adapter whose renderActionAvailability is ${variant} boots and keeps the gate`, async () => {
    installDom();
    let instance;
    try {
      const runtime = require(resolveStatic("datapipelines-dashboard.js"));
      const notices = [];
      const calls = [];
      const adapter = Object.fromEntries(runtime._internal.REQUIRED_ADAPTER_FUNCTIONS.map((name) => [name, () => {}]));
      adapter.notify = (notice) => { notices.push(notice); };
      adapter.renderActionControls = () => {};
      if (variant === "recorded") adapter.renderActionAvailability = (availability) => { calls.push(availability); };
      if (variant === "throwing") adapter.renderActionAvailability = () => { throw new Error("host bug"); };
      ({ instance } = await actionBoard({ adapter }));
      assert.equal(gateRefusal(instance), null, "the board is ready and its gate open");
      let resolveEvaluation;
      instance._call = () => new Promise((resolve) => { resolveEvaluation = resolve; });
      const pending = instance._evaluateParameters("parent_change");
      await assert.rejects(instance.refresh({ scope: "all" }), (error) => error.code === "actions.locked");
      resolveEvaluation(compositeState());
      await pending;
      assert.equal(gateRefusal(instance), null);
      const failures = notices.filter((n) => n.code === "actions.availability_failed");
      if (variant === "recorded") {
        assert.deepEqual(calls, [
          { available: false, reason: "actions.not_ready" },
          { available: true, reason: null },
          { available: false, reason: "actions.locked" },
          { available: true, reason: null },
        ], "called after the controls and on every change of reason, never twice for the same one");
      }
      if (variant === "throwing") {
        assert.equal(failures.length, 1, "a throwing hook is reported once, never silently swallowed");
        assert.equal(failures[0].scope, "actions");
        assert.equal(failures[0].severity, "warning");
      } else {
        assert.equal(failures.length, 0);
      }
    } finally {
      if (instance) instance.dispose();
      uninstallDom();
    }
  });
}

// --------------------------------------------------------------------------------------------------- tests

// The chart kind's own tests (its states, hostile text as text, the resolver, rendered/no-data) are in
// dashboard-chart.test.mjs.

test("the table renderer builds text-only cells, formats, caps at page_size, and answers no-data", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    require(resolveStatic("datapipelines-dashboard-table.js")).register(runtime);
    const host = fakeElement("div");
    const handle = runtime._internal.renderers().table.create({
      host,
      format: defaultFormat(runtime),
      occurrence: {
        name: "t",
        config: {
          columns: [
            { label: "<b>Day</b>", values: "d", format: "date" },
            { label: "Amount", values: "a", format: "number", align: "right" },
          ],
          page_size: 2,
        },
      },
    });
    assert.equal(await handle.renderData({ name: "t" }, 0, {}), "no-data");
    const outcome = await handle.renderData(
      { name: "t" },
      3,
      { d: ["2026-09-01", "2026-09-02", "2026-09-03"], a: [1.5, 2, "<script>alert(1)</script>"] },
    );
    assert.equal(outcome, "rendered");
    const table = host.children[0];
    assert.equal(table.tagName, "TABLE");
    const headCells = table.children[0].children[0].children;
    assert.equal(headCells[0].textContent, "<b>Day</b>", "labels are TEXT, not markup");
    assert.ok(!headCells[0].children.length, "the label built no element children");
    const rows = table.children[1].children;
    assert.equal(rows.length, 2, "page_size caps the rows");
    assert.equal(rows[0].children[1].textContent, Number(1.5).toLocaleString());
    assert.equal(rows[0].children[1].style.textAlign, "right");
    // The third row's script is nowhere: every cell's textContent carries the escaped-or-raw TEXT.
    const cells = [];
    for (const row of rows) for (const cell of row.children) cells.push(cell.textContent);
    assert.ok(!cells.some((text) => text.includes("<script>")), "no markup in any cell: " + cells.join("|"));
  } finally {
    uninstallDom();
  }
});

test("the kpi renderer renders a zero, formats, carries the unit and the comparison", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    require(resolveStatic("datapipelines-dashboard-kpi.js")).register(runtime);
    const host = fakeElement("div");
    const handle = runtime._internal.renderers().kpi.create({
      host,
      format: defaultFormat(runtime),
      occurrence: {
        name: "k",
        config: { value: "v", format: "currency", unit: "M", comparison: { label: "vs last", value: "c" } },
      },
    });
    assert.equal(await handle.renderData({ name: "k" }, 0, {}), "no-data");
    await handle.renderData({ name: "k" }, 1, { v: [0], c: [1234.5] });
    assert.equal(host.querySelector(".dp-dashboard-kpi-number").textContent, (0).toLocaleString(undefined, { style: "currency", currency: "USD" }), "a zero KPI renders");
    assert.equal(host.querySelector(".dp-dashboard-kpi-label"), null);
    assert.equal(host.querySelector(".dp-dashboard-kpi-unit").textContent, " M");
    assert.equal(host.querySelector(".dp-dashboard-kpi-comparison-label").textContent, "vs last");
    await handle.renderData({ name: "k" }, 1, { v: [9876.54], c: [1] });
    assert.equal(host.querySelector(".dp-dashboard-kpi-number").textContent, (9876.54).toLocaleString(undefined, { style: "currency", currency: "USD" }));
    // A bound string cannot become markup.
    await handle.renderData({ name: "k" }, 1, { v: ["<img onerror=alert(1)>"], c: [1] });
    const rendered = host.querySelector(".dp-dashboard-kpi-number").textContent;
    assert.ok(!rendered.includes("<"), "the kpi value is text: " + rendered);
  } finally {
    uninstallDom();
  }
});

test("#1126: currency(XXX) writes that currency and the comparison follows it", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    require(resolveStatic("datapipelines-dashboard-kpi.js")).register(runtime);
    const host = fakeElement("div");
    const en = runtime._internal.hostSeam({ locale: "en-US" }, null);
    const handle = runtime._internal.renderers().kpi.create({
      host,
      format: { number: en.formatNumber, date: en.formatDate },
      occurrence: {
        name: "k",
        config: { value: "v", format: "currency(EUR)", comparison: { label: "vs", value: "c" } },
      },
    });
    await handle.renderData({ name: "k" }, 1, { v: [9876.54], c: [1234.5] });
    assert.equal(
      host.querySelector(".dp-dashboard-kpi-number").textContent,
      (9876.54).toLocaleString("en-US", { style: "currency", currency: "EUR" }),
      "currency(EUR) writes euros",
    );
    assert.equal(
      host.querySelector(".dp-dashboard-kpi-comparison-value").textContent,
      (1234.5).toLocaleString("en-US", { style: "currency", currency: "EUR" }),
      "the comparison follows the same currency",
    );
  } finally {
    uninstallDom();
  }
});

test("#1126: currency(JPY) writes yen, and the bare currency stays today's US dollar text byte for byte", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    require(resolveStatic("datapipelines-dashboard-kpi.js")).register(runtime);
    const en = runtime._internal.hostSeam({ locale: "en-US" }, null);

    const jpyHost = fakeElement("div");
    const jpy = runtime._internal.renderers().kpi.create({
      host: jpyHost,
      format: { number: en.formatNumber, date: en.formatDate },
      occurrence: { name: "k", config: { value: "v", format: "currency(JPY)" } },
    });
    await jpy.renderData({ name: "k" }, 1, { v: [9876] });
    assert.equal(
      jpyHost.querySelector(".dp-dashboard-kpi-number").textContent,
      (9876).toLocaleString("en-US", { style: "currency", currency: "JPY" }),
      "currency(JPY) writes yen",
    );

    const usdHost = fakeElement("div");
    const usd = runtime._internal.renderers().kpi.create({
      host: usdHost,
      format: { number: en.formatNumber, date: en.formatDate },
      occurrence: { name: "k", config: { value: "v", format: "currency" } },
    });
    await usd.renderData({ name: "k" }, 1, { v: [9876.54] });
    assert.equal(
      usdHost.querySelector(".dp-dashboard-kpi-number").textContent,
      (9876.54).toLocaleString("en-US", { style: "currency", currency: "USD" }),
      "the bare currency stays US dollars",
    );
  } finally {
    uninstallDom();
  }
});

test("#1126: the KPI passes { style: 'currency', currency } to the formatNumber hook", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    require(resolveStatic("datapipelines-dashboard-kpi.js")).register(runtime);
    const host = fakeElement("div");
    const seen = [];
    const seam = runtime._internal.hostSeam(
      { formatNumber: (value, spec) => { seen.push(spec); return "HOST"; } },
      null,
    );
    const handle = runtime._internal.renderers().kpi.create({
      host,
      format: { number: seam.formatNumber, date: seam.formatDate },
      occurrence: { name: "k", config: { value: "v", format: "currency(EUR)" } },
    });
    await handle.renderData({ name: "k" }, 1, { v: [42] });
    assert.deepEqual(seen, [{ style: "currency", currency: "EUR" }], "the card passes the code to the formatter");
    assert.equal(host.querySelector(".dp-dashboard-kpi-number").textContent, "HOST", "the host's text is used");
  } finally {
    uninstallDom();
  }
});

test("#475: a stored KPI with a legacy label renders without its own label row", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    require(resolveStatic("datapipelines-dashboard-kpi.js")).register(runtime);
    const host = fakeElement("div");
    const handle = runtime._internal.renderers().kpi.create({
      host,
      format: defaultFormat(runtime),
      occurrence: { name: "k", config: { label: "Total", value: null, format: "integer", comparison: { label: "Previous", value: null } } },
    });
    assert.equal(await handle.renderData({ name: "k" }, 1, { value: [42], "comparison.value": [10] }), "rendered");
    assert.equal(host.querySelector(".dp-dashboard-kpi-label"), null);
    assert.equal(host.querySelector(".dp-dashboard-kpi-number").textContent, "42");
    assert.equal(host.querySelector(".dp-dashboard-kpi-comparison-label").textContent, "Previous");
    assert.equal(host.querySelector(".dp-dashboard-kpi-comparison-value").textContent, "10");
  } finally {
    uninstallDom();
  }
});

test("#459: table cells use native binding paths with null configuration placeholders", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    require(resolveStatic("datapipelines-dashboard-table.js")).register(runtime);
    const host = fakeElement("div");
    const handle = runtime._internal.renderers().table.create({
      host,
      format: defaultFormat(runtime),
      occurrence: { name: "t", config: { columns: [{ label: "Country", values: null }] } },
    });
    assert.equal(await handle.renderData({ name: "t" }, 2, { "columns[0].values": ["EU", "<img onerror=alert(1)>"] }), "rendered");
    const rows = host.children[0].children[1].children;
    assert.equal(rows.length, 2);
    assert.equal(rows[0].children[0].textContent, "EU");
    assert.equal(rows[1].children[0].textContent, "<img onerror=alert(1)>");
    assert.equal(rows[1].children[0].children.length, 0);
  } finally {
    uninstallDom();
  }
});

test("#459: KPI values and comparison use native binding paths", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    require(resolveStatic("datapipelines-dashboard-kpi.js")).register(runtime);
    const host = fakeElement("div");
    const handle = runtime._internal.renderers().kpi.create({
      host,
      format: defaultFormat(runtime),
      occurrence: { name: "k", config: { label: "Total", value: null, format: "integer", comparison: { label: "Previous", value: null } } },
    });
    assert.equal(await handle.renderData({ name: "k" }, 1, { value: [0], "comparison.value": [10] }), "rendered");
    assert.equal(host.querySelector(".dp-dashboard-kpi-number").textContent, "0");
    assert.equal(host.querySelector(".dp-dashboard-kpi-comparison-value").textContent, "10");
  } finally {
    uninstallDom();
  }
});

// #852 — the composite's adapter-level renderData has the handle's three arguments and forwards
// exactly those: (occurrenceRef, rows, bindings), `rows` the frame's row count.
test("#852: the composite's renderData forwards exactly (occurrenceRef, rows, bindings) to the mounted handle", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    let recorded = null;
    runtime.registerRenderer({
      kind: "args-recorder-852",
      version: "1",
      create: () => ({
        renderData: function () {
          recorded = Array.from(arguments);
          return Promise.resolve("rendered");
        },
      }),
    });
    const container = fakeElement("div");
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: [{ name: "chart", x: 0, y: 0, w: 6, h: 4 }] });
    await adapter.mountVisualization(
      { name: "chart", renderer: { kind: "args-recorder-852", version: "1" }, config: {} },
      { kind: "args-recorder-852", version: "1" },
    );
    const ref = { name: "chart", type: "visualization", occurrence: { name: "chart" } };
    const bindings = { x: [1, 2, 3] };
    assert.equal(await adapter.renderData(ref, 3, bindings), "rendered");
    assert.deepEqual(recorded, [ref, 3, bindings], "the handle receives the three arguments, no more");
    adapter.dispose();
  } finally {
    uninstallDom();
  }
});

test("the composite adapter builds the grid, mounts renderers by kind and renders status text-only", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    runtime._internal.resetRenderers();
    const mounted = [];
    runtime.registerRenderer({
      kind: "stub",
      version: "1",
      create: (context) => {
        mounted.push(context.occurrence.name);
        return { renderData: () => Promise.resolve("rendered"), dispose: () => {} };
      },
    });
    const container = fakeElement("div");
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: [{ name: "chart", x: 0, y: 0, w: 6, h: 4 }] });
    assert.equal(container.children[0].style.gridTemplateColumns, "repeat(12, minmax(0, 1fr))");
    await adapter.mountVisualization({ name: "chart", renderer: { kind: "stub", version: "1" }, config: {} }, { kind: "stub", version: "1" });
    assert.deepEqual(mounted, ["chart"]);
    // An unknown kind refuses at mount.
    await assert.rejects(
      () => adapter.mountVisualization({ name: "x", renderer: { kind: "svg", version: "1" }, config: {} }, { kind: "svg", version: "1" }),
      (error) => error.code === "renderer.unsupported",
    );
    // Status: text only; the data flows through the per-kind handle.
    adapter.renderStatus({ name: "chart", type: "visualization" }, { state: "error", stale: false, reason: { code: "boom" } });
    const chip = container.querySelectorAll("[data-dp-state]")[0];
    assert.ok(chip, "a status chip exists");
    assert.ok(chip.textContent.includes("error") && chip.textContent.includes("boom"), chip.textContent);
    assert.ok(!chip.innerHTML, "the chip is text-built");
    // The contract's readSelections answers every rendered control's TYPED wire value.
    await adapter.renderParameters(compositeState());
    assert.deepEqual(adapter.readSelections(), { year: 2026 });
    adapter.dispose();
  } finally {
    uninstallDom();
  }
});

/** A ResizeObserver stand-in whose deliveries carry the host's content width. */
function installResizeObserver() {
  const observers = [];
  class FakeResizeObserver {
    constructor(callback) {
      this.callback = callback;
      this.targets = [];
      this.disconnectCount = 0;
      observers.push(this);
    }
    observe(target) {
      this.targets.push(target);
    }
    disconnect() {
      this.targets = [];
      this.disconnectCount += 1;
    }
    fire(width) {
      this.targets.forEach((target) => {
        target.clientWidth = width;
        this.callback([{ target, contentRect: { width } }]);
      });
    }
  }
  globalThis.window.ResizeObserver = FakeResizeObserver;
  return {
    observers,
    observed() {
      return observers.reduce((count, observer) => count + observer.targets.length, 0);
    },
    fire(width) {
      observers.forEach((observer) => observer.fire(width));
    },
  };
}

const SEEDED_GRID = [
  { name: "slowchart", x: 3, y: 4, w: 9, h: 2 },
  { name: "revenue", x: 0, y: 0, w: 6, h: 4 },
  { name: "total", x: 0, y: 4, w: 3, h: 2 },
  { name: "cells", x: 6, y: 0, w: 6, h: 4 },
];

const placement = (container, name) => {
  const slot = container.querySelectorAll("[data-dp-slot]").find((el) => el.getAttribute("data-dp-slot") === name);
  const s = slot.style;
  return [s.gridColumnStart, s.gridColumnEnd, s.gridRowStart, s.gridRowEnd].join(" / ");
};

test("#412: below breakpoint_px on the host width every item spans full width in grid order", async () => {
  installDom();
  try {
    const observer = installResizeObserver();
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    runtime._internal.resetRenderers();
    const container = fakeElement("div");
    container.clientWidth = 639;
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: SEEDED_GRID });
    assert.equal(observer.observers.length, 1, "one observer watches the host");
    assert.equal(container.children[0].style.gridTemplateColumns, "repeat(12, minmax(0, 1fr))", "the track list stands; the items span it");
    // Grid order is row, then column — NOT the configuration's array order (slowchart is listed first).
    assert.equal(placement(container, "revenue"), "1 / span 12 / 1 / span 4");
    assert.equal(placement(container, "cells"), "1 / span 12 / 5 / span 4");
    assert.equal(placement(container, "total"), "1 / span 12 / 9 / span 2");
    assert.equal(placement(container, "slowchart"), "1 / span 12 / 11 / span 2");
    const defaultSlot = container.children[0].children.find((el) => el.getAttribute("data-dp-slot") === null);
    assert.equal(defaultSlot.style.gridColumnEnd, "span 12", "the default slot is full width too");
    assert.equal(defaultSlot.style.gridRowStart, undefined, "the default slot is never placed: it auto-flows after the items");
    adapter.dispose();
  } finally {
    uninstallDom();
  }
});

test("#412: host width crossings re-place and resize once per crossing, then dispose disconnects", async () => {
  installDom();
  try {
    const observer = installResizeObserver();
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    runtime._internal.resetRenderers();
    const resized = [];
    runtime.registerRenderer({
      kind: "stub",
      version: "1",
      create: (context) => ({ renderData: () => Promise.resolve("rendered"), resize: () => resized.push(context.occurrence.name) }),
    });
    const container = fakeElement("div");
    container.clientWidth = 640;
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: SEEDED_GRID });
    await adapter.mountVisualization({ name: "revenue", renderer: { kind: "stub", version: "1" }, config: {} }, { kind: "stub", version: "1" });
    await adapter.mountVisualization({ name: "slowchart", renderer: { kind: "stub", version: "1" }, config: {} }, { kind: "stub", version: "1" });
    const stored = { revenue: "1 / span 6 / 1 / span 4", cells: "7 / span 6 / 1 / span 4", total: "1 / span 3 / 5 / span 2", slowchart: "4 / span 9 / 5 / span 2" };
    for (const [name, expected] of Object.entries(stored)) assert.equal(placement(container, name), expected, name + " at 640 host px");
    assert.equal(observer.observed(), 1, "the composite host is observed");
    observer.fire(639);
    assert.equal(placement(container, "slowchart"), "1 / span 12 / 11 / span 2", "below: collapsed by the listener");
    assert.deepEqual(resized, ["revenue", "slowchart"], "the crossing resized each mounted renderer once");
    observer.fire(600);
    assert.deepEqual(resized, ["revenue", "slowchart"], "a second observation on the same side does not resize again");
    observer.fire(640);
    for (const [name, expected] of Object.entries(stored)) assert.equal(placement(container, name), expected, name + " restored");
    assert.deepEqual(resized, ["revenue", "slowchart", "revenue", "slowchart"]);
    const defaultSlot = container.children[0].children.find((el) => el.getAttribute("data-dp-slot") === null);
    assert.equal(defaultSlot.style.gridColumnEnd, "", "the default slot's span is cleared above the breakpoint");
    // Teardown: dispose removes the listener; a later crossing touches nothing.
    const slowchartSlot = container.querySelectorAll("[data-dp-slot]").find((el) => el.getAttribute("data-dp-slot") === "slowchart");
    const placementBeforeDispose = Object.assign({}, slowchartSlot.style);
    adapter.dispose();
    assert.equal(observer.observed(), 0, "dispose disconnected the observer");
    observer.fire(500);
    assert.deepEqual(slowchartSlot.style, placementBeforeDispose, "no placement after dispose");
    assert.deepEqual(resized, ["revenue", "slowchart", "revenue", "slowchart"], "no resize after dispose");
  } finally {
    uninstallDom();
  }
});

test("#412: breakpoint_px remains a clamped number and uses host width", async () => {
  installDom();
  try {
    installResizeObserver();
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    runtime._internal.resetRenderers();
    const mountAt = async (width, layout) => {
      const container = fakeElement("div");
      container.clientWidth = width;
      const adapter = runtime.adapters(container);
      await adapter.mountLayout(Object.assign({ columns: 12, grid: SEEDED_GRID }, layout));
      const result = { revenue: placement(container, "revenue") };
      adapter.dispose();
      return result;
    };
    assert.equal((await mountAt(499, { breakpoint_px: 500 })).revenue, "1 / span 12 / 1 / span 4", "499 < 500: collapsed");
    assert.equal((await mountAt(500, { breakpoint_px: 500 })).revenue, "1 / span 6 / 1 / span 4", "500: the stored grid");
    assert.equal((await mountAt(700, { breakpoint_px: 500 })).revenue, "1 / span 6 / 1 / span 4", "the configured threshold decides");
    assert.equal((await mountAt(640, {})).revenue, "1 / span 6 / 1 / span 4", "the 640 default is exclusive");
    assert.equal((await mountAt(639, {})).revenue, "1 / span 12 / 1 / span 4", "the default is 640");
    assert.equal((await mountAt(800, { breakpoint_px: 0 })).revenue, "1 / span 6 / 1 / span 4", "zero clamps to 1");
    assert.equal((await mountAt(800, { breakpoint_px: 20000 })).revenue, "1 / span 12 / 1 / span 4", "large numbers clamp to 10000");
    assert.equal((await mountAt(639, { breakpoint_px: "500px), (min-width: 0" })).revenue, "1 / span 12 / 1 / span 4", "strings use the default");
    assert.equal((await mountAt(639, { breakpoint_px: null })).revenue, "1 / span 12 / 1 / span 4", "null uses the default");
  } finally {
    uninstallDom();
  }
});

test("#412: a zero-width host holds the stored grid until it is revealed", async () => {
  installDom();
  try {
    const observer = installResizeObserver();
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    runtime._internal.resetRenderers();
    const container = fakeElement("div");
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: SEEDED_GRID });
    assert.equal(placement(container, "slowchart"), "4 / span 9 / 5 / span 2");
    observer.fire(0);
    assert.equal(placement(container, "slowchart"), "4 / span 9 / 5 / span 2", "zero is not treated as narrow");
    observer.fire(639);
    assert.equal(placement(container, "slowchart"), "1 / span 12 / 11 / span 2", "revealing the host applies the stored breakpoint");
    adapter.dispose();
  } finally {
    uninstallDom();
  }
});

test("#412: without ResizeObserver the stored grid always holds", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    runtime._internal.resetRenderers();
    const container = fakeElement("div");
    container.clientWidth = 300;
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: SEEDED_GRID });
    assert.equal(placement(container, "slowchart"), "4 / span 9 / 5 / span 2");
    adapter.dispose();
  } finally {
    uninstallDom();
  }
});

/** One SELECT SINGLE (dropdown) parameter exactly as the writer sends it. */
function compositeState(overrides) {
  return Object.assign(
    {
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
      parents: ["year"],
      parameter_revision: 3,
    },
    overrides || {},
  );
}

test("repeated evaluations REPLACE the parameter rows: no duplicates, no stale listeners, typed round trip", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    const container = fakeElement("div");
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: [] });
    const commits = [];
    adapter.onCommit((enriched) => commits.push(enriched.name));
    await adapter.renderParameters(compositeState());
    await adapter.renderParameters(compositeState({ parameter_revision: 4 }));
    const rows = container.querySelectorAll("[data-dp-parameter]");
    assert.equal(rows.length, 1, "two renders, exactly ONE row: " + rows.length);
    // The rebuilt row's control still round-trips the TYPED value (an INTEGER stays a number).
    assert.deepEqual(adapter.readSelections(), { year: 2026 });
    // The rebuilt row's listener is LIVE: a change on the CURRENT control reports one commit.
    const select = rows[0].children[1];
    select.value = "0"; // the 2025 option (its INDEX into the wire values)
    select.fire("change");
    assert.deepEqual(commits, ["year"], "the rebuilt row's gesture is wired");
    assert.deepEqual(adapter.readSelections(), { year: 2025 }, "the typed value came back through the wire table");
    // A change on the ROW element (no listener lives there) commits nothing extra.
    rows[0].fire("change");
    assert.deepEqual(commits, ["year"], "no duplicate commit");
  } finally {
    uninstallDom();
  }
});

test("control types follow the definition: MULTI checkboxes read an array, INPUT reads typed text, radio renders radios", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    const container = fakeElement("div");
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: [] });
    const state = compositeState();
    const multi = JSON.parse(JSON.stringify(state.parameters[0]));
    multi.name = "regions";
    multi.label = "Regions";
    multi.cardinality = "MULTI";
    multi.presentation = { control: "checkboxes" };
    multi.state.value = ["EU"];
    multi.state.options = [
      { value: "EU", display_value: "Europe", is_default: true },
      { value: "US", display_value: "United States", is_default: false },
    ];
    const free = JSON.parse(JSON.stringify(state.parameters[0]));
    free.name = "limit";
    free.label = "Limit";
    free.type = "INTEGER";
    free.kind = "INPUT";
    delete free.presentation;
    free.state.value = 42;
    free.state.options = null;
    const radioParam = JSON.parse(JSON.stringify(state.parameters[0]));
    radioParam.name = "grade";
    radioParam.label = "Grade";
    radioParam.presentation = { control: "radio" };
    radioParam.state.value = "B";
    radioParam.state.options = [
      { value: "A", display_value: "Alpha", is_default: false },
      { value: "B", display_value: "Beta", is_default: true },
    ];
    state.parameters = [state.parameters[0], multi, free, radioParam];
    state.values = { year: 2026, regions: ["EU"], limit: 42, grade: "B" };
    await adapter.renderParameters(state);
    const reads = adapter.readSelections();
    assert.deepEqual(reads.year, 2026);
    assert.deepEqual(reads.regions, ["EU"], "a MULTI reads the checked TYPED values as an array");
    assert.deepEqual(reads.limit, 42, "an INPUT's text parsed to the wire's number");
    assert.deepEqual(reads.grade, "B", "the radio group reads the TYPED selected value");
    // Toggle the second region box and change the free text: the reads follow, typed.
    const rows = container.querySelectorAll("[data-dp-parameter]");
    const regionBoxes = rows[1].children.filter((child) => child.tagName === "INPUT");
    regionBoxes[1].checked = true;
    assert.deepEqual(adapter.readSelections().regions, ["EU", "US"]);
    const limitInput = rows[2].children[1];
    limitInput.value = "not-a-number";
    assert.equal(adapter.readSelections().limit, "not-a-number", "unparsable text travels AS TEXT for the server to judge");
    limitInput.value = "7";
    assert.deepEqual(adapter.readSelections().limit, 7);
    limitInput.value = "";
    assert.equal(adapter.readSelections().limit, null, "an empty INPUT reads null");
  } finally {
    uninstallDom();
  }
});

/** The composite state with its one parameter reshaped as a BOOLEAN INPUT at [value]. */
function booleanInputState(value) {
  const state = compositeState();
  Object.assign(state.parameters[0], {
    name: "enabled",
    label: "Enabled",
    type: "BOOLEAN",
    kind: "INPUT",
    cardinality: "SINGLE",
    presentation: null,
  });
  state.parameters[0].state.value = value;
  state.parameters[0].state.options = null;
  state.values = { enabled: value };
  return state;
}

/** The composite state with its one parameter presented as a radio group. */
function radioState() {
  const state = compositeState();
  state.parameters[0].presentation = { control: "radio" };
  return state;
}

test("a BOOLEAN INPUT renders the house tri-state select and preserves unresolved null", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    const container = fakeElement("div");
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: [] });
    await adapter.renderParameters(booleanInputState(null));
    const select = container.querySelectorAll("[data-dp-parameter]")[0].children[1];
    assert.equal(select.tagName, "SELECT", "the house tri-state control, not a text input");
    const optionValues = select.children.map((option) => option.getAttribute("value"));
    assert.deepEqual(optionValues, ["", "true", "false"], "exactly the three wire states: " + optionValues.join("|"));
    assert.equal(select.value, "", "an unresolved null displays as the unset option");
    assert.equal(adapter.readSelections().enabled, null, "the unresolved null reads null — never false");
    // Every one of the three displayed states reads back as its wire value.
    select.value = "true";
    const committed = adapter.readSelections().enabled;
    assert.equal(committed, true, "the visible true reads the wire boolean true");
    assert.equal(typeof committed, "boolean", "a JSON boolean, not the string \"true\"");
    select.value = "false";
    assert.equal(adapter.readSelections().enabled, false, "the visible false reads the wire boolean false");
    select.value = "";
    assert.equal(adapter.readSelections().enabled, null, "unset reads null again");
    // A re-render from a false state displays false (the control follows the server's state).
    await adapter.renderParameters(booleanInputState(false));
    const rebuilt = container.querySelectorAll("[data-dp-parameter]")[0].children[1];
    assert.equal(rebuilt.value, "false");
    assert.equal(adapter.readSelections().enabled, false);
  } finally {
    uninstallDom();
  }
});

test("a BOOLEAN INPUT keeps its disabled and hidden state semantics (D23)", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    const container = fakeElement("div");
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: [] });
    // Disabled: the control is disabled and STILL reads (D23).
    const disabled = booleanInputState(true);
    disabled.parameters[0].state.disabled = true;
    await adapter.renderParameters(disabled);
    let row = container.querySelectorAll("[data-dp-parameter]")[0];
    assert.equal(row.children[1].disabled, true, "the tri-state select is disabled");
    assert.equal(adapter.readSelections().enabled, true, "the disabled value still reads");
    // Hidden: the row is display:none and STILL reads.
    const hidden = booleanInputState(false);
    hidden.parameters[0].state.hidden = true;
    await adapter.renderParameters(hidden);
    row = container.querySelectorAll("[data-dp-parameter]")[0];
    assert.equal(row.style.display, "none", "the hidden row is not displayed");
    assert.equal(adapter.readSelections().enabled, false, "the hidden value still reads");
  } finally {
    uninstallDom();
  }
});

test("radio groups are instance-owned: one group per adapter and parameter, never across adapters", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    const groupNames = (host) =>
      host
        .querySelectorAll("[data-dp-parameter]")[0]
        .children.filter((child) => child.tagName === "INPUT")
        .map((radio) => radio.getAttribute("name"));
    const hostA = fakeElement("div");
    const a = runtime.adapters(hostA);
    await a.mountLayout({ columns: 12, grid: [] });
    await a.renderParameters(radioState());
    const groupA = groupNames(hostA);
    assert.ok(groupA.length >= 2, "the radio group rendered its options");
    assert.ok(groupA.every((name) => name === groupA[0]), "one parameter's radios share ONE name within the instance: " + groupA.join("|"));
    // A SECOND adapter in the same document: a DIFFERENT group name for the same parameter.
    const hostB = fakeElement("div");
    const b = runtime.adapters(hostB);
    await b.mountLayout({ columns: 12, grid: [] });
    await b.renderParameters(radioState());
    const groupB = groupNames(hostB);
    assert.notEqual(groupA[0], groupB[0], "two adapters never publish the same radio group name");
    // A re-render rebuilds the group under the SAME instance-owned name (grouping survives).
    await a.renderParameters(radioState());
    assert.deepEqual(groupNames(hostA), groupA, "the re-rendered group kept its name");
    // Dispose and re-mount: a fresh adapter owns a fresh name.
    a.dispose();
    const a2 = runtime.adapters(hostA);
    await a2.mountLayout({ columns: 12, grid: [] });
    await a2.renderParameters(radioState());
    assert.notEqual(groupNames(hostA)[0], groupA[0], "the re-mounted adapter publishes a fresh group name");
  } finally {
    uninstallDom();
  }
});

test("hidden and disabled parameters still render and still read (D23); overrides_applied wins; errors are text", async () => {  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    const container = fakeElement("div");
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: [] });
    const state = compositeState();
    state.parameters[0].state.hidden = false;
    state.parameters[0].state.disabled = false;
    state.overrides_applied = { year: { visible: false, enabled: false } };
    await adapter.renderParameters(state);
    const row = container.querySelectorAll("[data-dp-parameter]")[0];
    assert.equal(row.style.display, "none", "the override hid the row");
    assert.deepEqual(adapter.readSelections(), { year: 2026 }, "the hidden value is still read");
    const select = row.children[1];
    assert.equal(select.disabled, true, "the override disabled the control");
    // The engine's own flags (no override): hidden rows render and read; disabled controls too.
    const state2 = compositeState();
    state2.parameters[0].state.hidden = true;
    state2.parameters[0].state.disabled = true;
    await adapter.renderParameters(state2);
    const row2 = container.querySelectorAll("[data-dp-parameter]")[0];
    assert.equal(row2.style.display, "none");
    assert.deepEqual(adapter.readSelections(), { year: 2026 }, "a disabled control's value still reads");
    // #498 — per-parameter errors render as accessible TEXT: the sentence first, the catalogued
    // code after it in the runtime's own <code> span (data-dp-code carries the codes). The only
    // element child is that span — the old `!problem.innerHTML` pin restated structurally, so a
    // future innerHTML write cannot pass while the fake's property stays null.
    const state3 = compositeState({ valid: false });
    state3.parameters[0].state.errors = [{ code: "parameter.evaluate.required", message: "a value is required", details: {} }];
    await adapter.renderParameters(state3);
    const problem = container.querySelectorAll(".dp-dashboard-parameter-error")[0];
    assert.ok(problem, "an error element exists");
    assert.ok(problem.textContent.includes("a value is required"), problem.textContent);
    assert.ok(problem.textContent.includes("parameter.evaluate.required"), problem.textContent);
    assert.ok(
      problem.textContent.indexOf("a value is required") < problem.textContent.indexOf("parameter.evaluate.required"),
      "the sentence precedes the code",
    );
    assert.deepEqual(
      [...problem.children].filter((c) => c.nodeType !== 3).map((c) => c.tagName),
      ["CODE"],
      "the only element child is the runtime's own code span",
    );
    assert.equal(problem.getAttribute("data-dp-code"), "parameter.evaluate.required");
    // A markup-looking message stays text: it produces no element, and the raw string is preserved.
    const state4 = compositeState({ valid: false });
    state4.parameters[0].state.errors = [{ code: "parameter.evaluate.required", message: '<img src=x onerror="alert(1)">', details: {} }];
    await adapter.renderParameters(state4);
    const problem4 = container.querySelectorAll(".dp-dashboard-parameter-error")[0];
    assert.deepEqual(
      [...problem4.children].filter((c) => c.nodeType !== 3).map((c) => c.tagName),
      ["CODE"],
      "the injected-looking message produced no element",
    );
    assert.ok(problem4.textContent.includes('<img src=x onerror="alert(1)">'), problem4.textContent);
    // While the row is in error, its design-system control wears the vendored error treatment;
    // a fresh render rebuilds the row without it (#498).
    const row3 = container.querySelectorAll("[data-dp-parameter]")[0];
    const control3 = row3.querySelectorAll(".ds-input")[0];
    assert.ok(/\bds-input-error\b/.test(control3.className), control3.className);
    await adapter.renderParameters(compositeState());
    const controlClean = container.querySelectorAll("[data-dp-parameter]")[0].querySelectorAll(".ds-input")[0];
    assert.ok(!/\bds-input-error\b/.test(controlClean.className), "a fresh render rebuilds the row without the error class");
  } finally {
    uninstallDom();
  }
});

test("composite dispose removes the mounted DOM; a host sibling stands; re-mount leaves exactly one set", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    runtime._internal.resetRenderers();
    runtime.registerRenderer({ kind: "stub", version: "1", create: () => ({ renderData: () => Promise.resolve("rendered") }) });
    const container = fakeElement("div");
    const neighbour = fakeElement("div");
    neighbour.setAttribute("id", "host-owned");
    container.appendChild(neighbour);
    const adapter = runtime.adapters(container);
    await adapter.mountLayout({ columns: 12, grid: [] });
    await adapter.mountVisualization({ name: "v", renderer: { kind: "stub", version: "1" }, config: {} }, { kind: "stub", version: "1" });
    await adapter.renderParameters(compositeState());
    const mountedSets = () => container.querySelectorAll(".dp-dashboard").length;
    assert.equal(mountedSets(), 1, "one layout mounted");
    assert.ok(container.querySelectorAll(".dp-dashboard-parameters").length === 1, "one parameters pane");
    adapter.dispose();
    assert.equal(mountedSets(), 0, "the composite removed its grid");
    assert.equal(container.querySelectorAll(".dp-dashboard-parameters").length, 0, "the parameters pane went too");
    assert.ok(container.children.indexOf(neighbour) !== -1, "the host's own DOM stands");
    // A re-mount after disposal: exactly one fresh set, no leftovers.
    const second = runtime.adapters(container);
    await second.mountLayout({ columns: 12, grid: [] });
    await second.renderParameters(compositeState());
    assert.equal(mountedSets(), 1);
    assert.equal(container.querySelectorAll(".dp-dashboard-parameters").length, 1);
  } finally {
    uninstallDom();
  }
});

test("#496: a host's parametersContainer keeps its head controls first — the pane appends; the layout container still prepends", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    // The board's filters aside: its Close button is the first child BEFORE the runtime mounts anything.
    const panel = fakeElement("aside");
    const close = fakeElement("button");
    close.setAttribute("id", "dp-board-filters-close");
    panel.appendChild(close);
    const hosted = runtime.adapters(fakeElement("div"), { parametersContainer: panel });
    await hosted.mountLayout({ columns: 12, grid: [] });
    await hosted.renderParameters(compositeState());
    await hosted.renderParameters(compositeState({ parameter_revision: 4 }));
    const panelOrder = panel.children.map((c) => c.getAttribute("id") || c.className);
    console.log("496-mount parametersContainer order=" + JSON.stringify(panelOrder));
    assert.deepEqual(panelOrder, ["dp-board-filters-close", "dp-dashboard-parameters"], "Close heads the panel, the pane follows it");
    // No parametersContainer: the pane is the layout container's FIRST child, before the grid (pre-#473 order).
    const container = fakeElement("div");
    const plain = runtime.adapters(container);
    await plain.mountLayout({ columns: 12, grid: [] });
    await plain.renderParameters(compositeState());
    await plain.renderParameters(compositeState({ parameter_revision: 4 }));
    const containerOrder = container.children.map((c) => c.className);
    console.log("496-mount layout-container order=" + JSON.stringify(containerOrder));
    assert.deepEqual(containerOrder, ["dp-dashboard-parameters", "dp-dashboard"], "the pane precedes the grid");
  } finally {
    uninstallDom();
  }
});

// ---- #497 (a): a rejected typed value stays in its field; the read answers the last valid value ----------

const LIMIT_ERROR = {
  code: "parameter.evaluate.constraint_violation",
  message: "value is above the declared maximum 100",
  details: {},
};

/** The composite state with its one parameter reshaped as the INTEGER INPUT `limit` (1–100) at [value]. */
function limitState(value, errors, revision) {
  const state = compositeState({ values: { limit: value }, parents: ["limit"], parameter_revision: revision || 3 });
  Object.assign(state.parameters[0], { name: "limit", label: "Limit", type: "INTEGER", kind: "INPUT", presentation: null });
  state.parameters[0].state.value = value;
  state.parameters[0].state.options = null;
  state.parameters[0].state.errors = errors || [];
  if (errors && errors.length) state.valid = false;
  return state;
}

/** The limit row's input, its alert's text (null when none) and the adapter's read of `limit`. */
function limitView(container, adapter) {
  const row = container.querySelectorAll("[data-dp-parameter]")[0];
  const input = row.children.filter((child) => child.tagName === "INPUT")[0];
  const alert = row.children.filter((child) => child.getAttribute && child.getAttribute("role") === "alert")[0];
  return { input, shown: input.value, alert: alert ? alert.textContent : null, read: adapter.readSelections().limit };
}

/** A composite with `limit` rendered valid at 10, then `500` typed, committed and answered with the error. */
async function rejectedLimit(runtime) {
  const container = fakeElement("div");
  const adapter = runtime.adapters(container);
  await adapter.mountLayout({ columns: 12, grid: [] });
  await adapter.renderParameters(limitState(10, [], 3));
  const input = limitView(container, adapter).input;
  input.value = "500";
  input.fire("change");
  await adapter.renderParameters(limitState(10, [LIMIT_ERROR], 4));
  return { container, adapter };
}

test("#497 (1): an INPUT's rejected text stays in its field beside its error; the read answers the last valid value", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    const { container, adapter } = await rejectedLimit(runtime);
    const view = limitView(container, adapter);
    console.log("497-node rejected shown=" + view.shown + " read=" + view.read + " alert=" + view.alert);
    assert.equal(view.shown, "500", "the field keeps the text the person typed");
    assert.ok(view.alert && view.alert.includes("above the declared maximum 100"), "its error stands beside it: " + view.alert);
    assert.equal(view.read, 10, "the board keeps the last valid value, in its wire type");
  } finally {
    uninstallDom();
  }
});

test("#497 (1b): another control's re-evaluation keeps the rejected text and its error until the field changes", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    const { container, adapter } = await rejectedLimit(runtime);
    // The next response judged the last valid value (10): no error on the row, the value unmoved.
    await adapter.renderParameters(limitState(10, [], 5));
    const view = limitView(container, adapter);
    console.log("497-node other-commit shown=" + view.shown + " read=" + view.read + " alert=" + view.alert);
    assert.equal(view.shown, "500", "an unrelated re-evaluation does not take the typed text away");
    assert.ok(view.alert && view.alert.includes("above the declared maximum 100"), "the server's error for that text stays: " + view.alert);
    assert.equal(view.read, 10);
  } finally {
    uninstallDom();
  }
});

test("#497 (2): a change after the rejection reads the field again, typed", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    const { container, adapter } = await rejectedLimit(runtime);
    const input = limitView(container, adapter).input;
    input.value = "50";
    input.fire("change");
    const read = adapter.readSelections().limit;
    console.log("497-node changed read=" + JSON.stringify(read));
    assert.equal(read, 50, "the corrected text travels as the wire's number");
    // The accepted answer renders the resolved value with no alert, and a later render keeps it.
    await adapter.renderParameters(limitState(50, [], 5));
    const accepted = limitView(container, adapter);
    assert.deepEqual([accepted.shown, accepted.alert, accepted.read], ["50", null, 50]);
  } finally {
    uninstallDom();
  }
});

test("#497 (3): a server-side move of the value drops the rejected text and shows the resolved value", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    const { container, adapter } = await rejectedLimit(runtime);
    await adapter.renderParameters(limitState(25, [], 5));
    const view = limitView(container, adapter);
    console.log("497-node server-moved shown=" + view.shown + " read=" + view.read + " alert=" + view.alert);
    assert.deepEqual([view.shown, view.alert, view.read], ["25", null, 25], "the server's reset shows");
  } finally {
    uninstallDom();
  }
});

test("#497 (4): a restore render drops the rejected text", async () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    const { container, adapter } = await rejectedLimit(runtime);
    await adapter.renderParameters(limitState(10, [], 4), { restore: true });
    const view = limitView(container, adapter);
    console.log("497-node restore shown=" + view.shown + " read=" + view.read + " alert=" + view.alert);
    assert.deepEqual([view.shown, view.alert, view.read], ["10", null, 10], "the restore never resurrects the rejected text");
  } finally {
    uninstallDom();
  }
});

// #1065 D4 (A.4) — the client library's stylesheet is scoped under `dp-scope`: the composite marks the two elements it
// is handed, and its dispose takes the class back from an element only when the composite added it.
test("#1065 D4: adapters() marks the container and the parameters pane with dp-scope; dispose removes only what it added", () => {
  installDom();
  try {
    const runtime = require(resolveStatic("datapipelines-dashboard.js"));
    const classes = (el) => el.className.split(/\s+/).filter(Boolean);
    const container = fakeElement("div");
    container.className = "host-board";
    const panel = fakeElement("aside");
    const composite = runtime.adapters(container, { parametersContainer: panel });
    console.log("1065-node A4 after-adapters container=" + container.className + " panel=" + panel.className);
    assert.deepEqual(classes(container), ["host-board", "dp-scope"], "the container keeps the host's class and gains dp-scope");
    assert.deepEqual(classes(panel), ["dp-scope"], "the parameters pane gains dp-scope");
    composite.dispose();
    console.log("1065-node A4 after-dispose container=" + JSON.stringify(container.className) + " panel=" + JSON.stringify(panel.className));
    assert.deepEqual(classes(container), ["host-board"], "dispose takes dp-scope back, the host's class stays");
    assert.deepEqual(classes(panel), [], "dispose takes dp-scope back from the pane");

    const written = fakeElement("div");
    written.className = "dp-scope host-board";
    const alone = runtime.adapters(written);
    assert.deepEqual(classes(written), ["dp-scope", "host-board"], "a class the host wrote is not added twice");
    alone.dispose();
    console.log("1065-node A4 host-written after-dispose=" + JSON.stringify(written.className));
    assert.deepEqual(classes(written), ["dp-scope", "host-board"], "an element that carried dp-scope before keeps it");
  } finally {
    uninstallDom();
  }
});
