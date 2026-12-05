// #1146 — static/js/session.js, the page's one answer to "has the session ended?" (D4) and its
// listener for an htmx request answered 401 with no redirect header (D9). Every row asserts the
// return value AND the address assigned (or that none was). The address is always one of two
// constants: `response.url` is compared, never navigated to.

import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import path from "node:path";
import vm from "node:vm";

const here = path.dirname(fileURLToPath(import.meta.url));
const source = readFileSync(path.resolve(here, "../../main/resources/static/js/session.js"), "utf8");
const ORIGIN = "https://app.test";

/** Loads the real file into a fresh context; [document] is whatever the case gives it. */
function load(document) {
  const assigned = [];
  const listeners = [];
  const window = { location: { origin: ORIGIN, assign: address => assigned.push(address) } };
  const context = { window, URL };
  if (document !== undefined) context.document = document;
  vm.createContext(context);
  vm.runInContext(source, context);
  return { session: window.DpSession, assigned, listeners };
}

function page() {
  const listeners = [];
  const document = { addEventListener: (type, listener) => listeners.push([type, listener]) };
  const loaded = load(document);
  return { ...loaded, listeners };
}

const redirectedTo = url => ({ status: 200, ok: true, redirected: true, url });

test("a 401 means the session ended: returns true and assigns the expired address", () => {
  const { session, assigned } = load();
  assert.equal(session.leaveIfSignedOut({ status: 401, ok: false, redirected: false, url: ORIGIN + "/api/v1/x" }), true);
  assert.deepEqual(assigned, ["/login?error=expired"]);
});

test("a redirect that ended on the same origin's /login assigns the expired address", () => {
  const { session, assigned } = load();
  assert.equal(session.leaveIfSignedOut(redirectedTo(ORIGIN + "/login")), true);
  assert.deepEqual(assigned, ["/login?error=expired"]);
});

test("a redirect that ended on /login?error=inactive assigns the inactive address", () => {
  const { session, assigned } = load();
  assert.equal(session.leaveIfSignedOut(redirectedTo(ORIGIN + "/login?error=inactive")), true);
  assert.deepEqual(assigned, ["/login?error=inactive"]);
});

test("any other error word, a script tag included, assigns the expired constant, never the word", () => {
  for (const word of ["expired", "other", "<script>alert(1)</script>", "inactive2", "", "INACTIVE"]) {
    const { session, assigned } = load();
    const url = ORIGIN + "/login?error=" + encodeURIComponent(word);
    assert.equal(session.leaveIfSignedOut(redirectedTo(url)), true, url);
    assert.deepEqual(assigned, ["/login?error=expired"], url);
  }
});

test("a redirect that ended on another same-origin path is not a sign-out", () => {
  for (const pathname of ["/dashboard", "/login/x", "/loginx", "/pipelines/login"]) {
    const { session, assigned } = load();
    assert.equal(session.leaveIfSignedOut(redirectedTo(ORIGIN + pathname)), false, pathname);
    assert.deepEqual(assigned, [], pathname);
  }
});

test("a redirect that ended on another origin's /login is not a sign-out and is never followed", () => {
  for (const url of ["https://evil.example/login", "https://evil.example/login?error=inactive", "http://app.test/login"]) {
    const { session, assigned } = load();
    assert.equal(session.leaveIfSignedOut(redirectedTo(url)), false, url);
    assert.deepEqual(assigned, [], url);
  }
});

test("an unredirected answer that is not a 401, and a missing response, are not a sign-out", () => {
  for (const status of [200, 204, 403, 404, 409, 500]) {
    const { session, assigned } = load();
    assert.equal(session.leaveIfSignedOut({ status, ok: status < 400, redirected: false, url: ORIGIN + "/login" }), false, String(status));
    assert.deepEqual(assigned, [], String(status));
  }
  for (const response of [undefined, null]) {
    const { session, assigned } = load();
    assert.equal(session.leaveIfSignedOut(response), false);
    assert.deepEqual(assigned, []);
  }
});

test("an unredirected answer is decided without reading the page's address", () => {
  // The JS suites that load a script under test into a bare `window` (no location) call the
  // helper on every response; only a sign-out may touch the address.
  const context = { window: {}, URL };
  vm.createContext(context);
  vm.runInContext(source, context);
  assert.equal(context.window.DpSession.leaveIfSignedOut({ status: 200, ok: true, redirected: false, url: "" }), false);
});

test("the listener sends a 401 htmx answer to the expired address and nothing else", () => {
  const { assigned, listeners } = page();
  assert.deepEqual(listeners.map(([type]) => type), ["htmx:responseError"]);
  const [, listener] = listeners[0];
  listener({ detail: { xhr: { status: 403 } } });
  listener({ detail: { xhr: { status: 500 } } });
  assert.deepEqual(assigned, []);
  listener({ detail: { xhr: { status: 401 } } });
  assert.deepEqual(assigned, ["/login?error=expired"]);
});

test("loading where document is absent, or has no addEventListener, does not throw and still provides the function", () => {
  for (const document of [undefined, {}, { addEventListener: "not a function" }]) {
    const { session, assigned } = load(document);
    assert.equal(typeof session.leaveIfSignedOut, "function");
    assert.equal(session.leaveIfSignedOut({ status: 401 }), true);
    assert.deepEqual(assigned, ["/login?error=expired"]);
  }
});
