// #465 — static/js/persistent-navigation.mjs, the prepared in-shell navigation: which clicks it
// takes over, the busy signal it raises for the shell while the destination prepares (the bar
// is otherwise driven only by htmx's own request pair, so a slow preparation looked like a dead
// click), that every start is paired with an end on success, failure and supersession, and that
// the event names match the ones shell.js listens for. A minimal DOM stand-in: one EventTarget
// body, a parser stub and a scripted fetch.

import test from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import path from "node:path";

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
const shell = require(path.resolve(here, "../../main/resources/static/js/shell.js"));

const body = new EventTarget();
const elements = new Map();
const main = { prepend(element) { elements.set(element.id, element); }, querySelector: () => null, querySelectorAll: () => [] };
elements.set("app-main", main);
globalThis.window = globalThis;
// #1146: the real session.js — the module calls window.DpSession on the preparation's answer.
window.DpSession = require(path.resolve(here, "../../main/resources/static/js/session.js"));
globalThis.location = new URL("http://app.test/pipelines");
globalThis.document = {
  body,
  documentElement: { dataset: { dpWorkspaceId: "ws-1" } },
  getElementById: id => elements.get(id) || null,
  createElement: () => ({ setAttribute() {}, remove() { elements.delete(this.id); } }),
};
globalThis.DOMParser = class {
  parseFromString(text) {
    const destination = { querySelector: () => null, querySelectorAll: () => [] };
    return { getElementById: id => (id === "app-main" ? destination : null), documentElement: { dataset: { dpWorkspaceId: text } } };
  }
};
const replies = [];
globalThis.fetch = (url, options) => new Promise((resolve, reject) => {
  const reply = { url, resolve, reject, signal: options.signal };
  options.signal?.addEventListener("abort", () => reject(new DOMException("aborted", "AbortError")));
  replies.push(reply);
});
const html = (workspace = "ws-1", status = 200) =>
  ({ ok: status < 400, status, headers: { get: () => "text/html;charset=UTF-8" }, text: async () => workspace });

const log = [];
body.addEventListener(shell.NAVIGATION_PREPARE_START, event => log.push(["start", event.detail?.elt?.id]));
body.addEventListener(shell.NAVIGATION_PREPARE_END, event => log.push(["end", event.detail?.elt?.id]));

await import("../../main/resources/static/js/persistent-navigation.mjs");

function anchor(id, boostOff = false) {
  return { id, tagName: "A", closest: selector => (boostOff && selector === '[hx-boost="false"]' ? {} : null) };
}
function confirm(elt, pathname, verb = "get") {
  const event = new CustomEvent("htmx:confirm", { cancelable: true,
    detail: { verb, elt, path: pathname, issueRequest() { log.push(["issue", elt.id]); } } });
  body.dispatchEvent(event);
  return event;
}
const flush = () => new Promise(resolve => setTimeout(resolve, 0));

test("the event names are the ones shell.js listens for", () => {
  assert.equal(shell.NAVIGATION_PREPARE_START, "dp:navigation-prepare-start");
  assert.equal(shell.NAVIGATION_PREPARE_END, "dp:navigation-prepare-end");
});

test("a held preparation raises the shell's busy signal at once and ends it only after the final request is issued", async () => {
  log.length = 0; replies.length = 0;
  const event = confirm(anchor("leaf"), "/pipelines/42");
  assert.equal(event.defaultPrevented, true);
  assert.deepEqual(log, [["start", undefined]], "busy before the preparation GET answers");
  replies[0].resolve(html()); await flush();
  assert.deepEqual(log, [["start", undefined], ["issue", "leaf"], ["end", undefined]],
    "the end follows issueRequest, so htmx's own request holds the bar without a gap");
});

test("a failed preparation ends the busy signal and leaves a notice instead of issuing the request", async () => {
  log.length = 0; replies.length = 0;
  confirm(anchor("leaf"), "/dashboards/7");
  replies[0].resolve(html("ws-1", 503)); await flush();
  assert.deepEqual(log, [["start", undefined], ["end", undefined]]);
  assert.equal(elements.get("dp-navigation-notice")?.textContent, "Could not open destination");
});

test("a superseded preparation ends its own busy signal and never issues", async () => {
  log.length = 0; replies.length = 0;
  confirm(anchor("first"), "/visualizations/1");
  confirm(anchor("second"), "/visualizations/2");
  await flush();
  assert.equal(replies[0].signal.aborted, true);
  replies[1].resolve(html()); await flush();
  assert.deepEqual(log.filter(entry => entry[0] === "issue"), [["issue", "second"]]);
  assert.equal(log.filter(entry => entry[0] === "start").length, 2);
  assert.equal(log.filter(entry => entry[0] === "end").length, 2, "every start is paired");
});

test("a workspace change refuses the destination and still ends the busy signal", async () => {
  log.length = 0; replies.length = 0;
  confirm(anchor("leaf"), "/templates/t");
  replies[0].resolve(html("ws-2")); await flush();
  assert.deepEqual(log, [["start", undefined], ["end", undefined]]);
  assert.equal(elements.get("dp-navigation-notice")?.textContent, "Session or workspace changed. Reload to continue.");
});

test("a family's overview is prepared like the family, so a held overview response cannot replace a newer page", async () => {
  // #556/#579–#582: the menu links /overview/<family>; an unticketed boosted response swapped over a newer page.
  for (const family of ["pipelines", "templates", "dashboards", "visualizations", "parameter-sets"]) {
    log.length = 0; replies.length = 0;
    assert.equal(confirm(anchor(family), `/overview/${family}`).defaultPrevented, true, `/overview/${family}`);
    replies[0].resolve(html()); await flush();
    assert.deepEqual(log, [["start", undefined], ["issue", family], ["end", undefined]], `/overview/${family}`);
  }
  log.length = 0; replies.length = 0;
  for (const pathname of ["/overview", "/overview/settings", "/overviews/pipelines"]) {
    assert.equal(confirm(anchor("x"), pathname).defaultPrevented, false, pathname);
  }
  assert.deepEqual(log, []); assert.equal(replies.length, 0);
});

test("non-family, non-GET, foreign and unboosted links pass through untouched", () => {
  log.length = 0; replies.length = 0;
  for (const [elt, pathname, verb] of [[anchor("a"), "/settings", "get"], [anchor("b"), "/pipelines/1", "post"],
    [anchor("c"), "https://elsewhere.test/pipelines/1", "get"], [anchor("d", true), "/pipelines/1", "get"],
    [{ id: "e", tagName: "BUTTON", closest: () => null }, "/pipelines/1", "get"]]) {
    assert.equal(confirm(elt, pathname, verb).defaultPrevented, false, `${elt.id} ${pathname}`);
  }
  assert.deepEqual(log, []); assert.equal(replies.length, 0);
});

// #1146 D8 — a preparation whose answer says the session has ended leaves for the login page through
// session.js's helper: no notice, no htmx request, and the start/end pair still completes.
const assigned = [];
location.assign = address => assigned.push(address);
const redirected = (pathname, status = 200) =>
  ({ ...html("ws-1", status), redirected: true, url: location.origin + pathname });

for (const [answer, landing, label] of [
  [redirected("/login"), "/login?error=expired", "redirected to /login"],
  [redirected("/login?error=inactive"), "/login?error=inactive", "redirected to /login?error=inactive"],
  [html("ws-1", 401), "/login?error=expired", "answered 401"],
]) {
  test(`a preparation ${label} leaves for ${landing} without a notice or an htmx request`, async () => {
    log.length = 0; replies.length = 0; assigned.length = 0; elements.delete("dp-navigation-notice");
    confirm(anchor("leaf"), "/overview/pipelines");
    replies[0].resolve(answer); await flush();
    assert.deepEqual(assigned, [landing]);
    assert.deepEqual(log, [["start", undefined], ["end", undefined]], "no issue entry; the start/end pair is complete");
    assert.equal(elements.get("dp-navigation-notice"), undefined, "no notice was created");
  });
}

test("a preparation redirected to another page of the app behaves exactly as an unredirected one", async () => {
  log.length = 0; replies.length = 0; assigned.length = 0;
  confirm(anchor("leaf"), "/pipelines/42");
  replies[0].resolve(redirected("/pipelines/42/")); await flush();
  assert.deepEqual(assigned, []);
  assert.deepEqual(log, [["start", undefined], ["issue", "leaf"], ["end", undefined]]);
});

test("a held Pages read cannot mount or swap after another selection, and a failed final GET clears the pane", async () => {
  const workspace = "123e4567-e89b-12d3-a456-426614174000";
  const destination = "/pages-admin/" + workspace + "/pages/323e4567-e89b-12d3-a456-426614174000";
  document.documentElement.dataset.dpWorkspaceId = workspace;
  document.documentElement.dataset.pagesFailure = "This page could not be opened.";
  location.pathname = destination;
  const original = main.querySelector;
  const clear = [];
  let source = null;
  const frame = {
    isConnected: true, dataset: { savedSample: destination + "/sample?version=2&hash=" + "a".repeat(64) },
    removeAttribute() { delete this.dataset.savedSample; },
    set src(value) { assert.equal(source, null); source = value; },
  };
  const attributes = new Map();
  main.hasAttribute = name => attributes.has(name);
  main.setAttribute = (name, value) => attributes.set(name, value);
  main.removeAttribute = name => attributes.delete(name);
  main.querySelector = selector => selector.includes("iframe") && frame.dataset.savedSample ? frame : null;
  main.replaceChildren = () => clear.push("pane");
  body.addEventListener("dp:pages-clear", () => clear.push("mark"));
  function send(name, detail) {
    const event = new CustomEvent("htmx:" + name, { detail, cancelable: true });
    body.dispatchEvent(event);
    return event;
  }
  async function start(version) {
    const link = anchor("version-" + version);
    assert.ok(confirm(link, destination + "?version=" + version).defaultPrevented);
    replies.at(-1).resolve(html(workspace));
    await flush();
    assert.deepEqual(log.at(-2), ["issue", link.id]);
    const xhr = { status: 200, abort() { this.aborted = true; } };
    send("beforeRequest", { boosted: true, elt: link, xhr });
    return { boosted: true, xhr, serverResponse: workspace, shouldSwap: true };
  }
  main.querySelector = selector => selector === "[data-saved-pages]" ? {} : null;
  const held = await start(1);
  assert.equal(attributes.get("hx-history"), "false");
  main.querySelector = selector => selector.includes("iframe") && frame.dataset.savedSample ? frame : null;
  assert.deepEqual(clear, ["pane", "mark"]);
  const current = await start(2);
  assert.equal(held.xhr.aborted, true);
  assert.equal(send("beforeSwap", held).defaultPrevented, true);
  send("afterSwap", held);
  assert.equal(source, null);
  assert.equal(send("beforeSwap", current).defaultPrevented, false);
  assert.equal(source, null);
  send("afterSwap", current);
  assert.equal(attributes.has("hx-history"), false);
  send("afterSwap", current);
  assert.equal(source, location.origin + destination + "/sample?version=2&hash=" + "a".repeat(64));
  const failure = await start(3);
  failure.isError = true;
  failure.xhr.status = 503;
  assert.equal(send("beforeSwap", failure).defaultPrevented, true);
  assert.equal(failure.shouldSwap, false);
  assert.equal(elements.get("dp-navigation-notice")?.textContent, document.documentElement.dataset.pagesFailure);
  assert.equal(location.pathname, destination);
  main.querySelector = original;
  document.documentElement.dataset.dpWorkspaceId = "ws-1";
});
