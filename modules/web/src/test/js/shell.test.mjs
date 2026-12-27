// 076 §B — the app shell under hx-boost (static/js/shell.js).
//
// shell.js owns three client-side halves of boosted navigation: the swap
// policy (applyBoostSwap retargets boosted requests at #app-main on
// htmx:beforeSwap, so hx-target/hx-select never have to be inherited onto
// <main> where they would hijack partial swaps), the progress bar, and the
// active-section state mirroring the server's currentPath rule. Same harness
// as the house JS tests: node --test, no packages, hand-rolled DOM doubles.

import test from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import path from "node:path";

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
const shellPath = path.resolve(here, "../../main/resources/static/js/shell.js");

function loadShell() {
  delete require.cache[require.resolve(shellPath)];
  return require(shellPath);
}

test("the active-section rule mirrors the server: every section at a segment boundary", () => {
  const shell = loadShell();
  assert.equal(shell.isActiveSection("/dashboard", "/dashboard"), true);
  assert.equal(shell.isActiveSection("/dashboard", "/dashboard/x"), true);
  assert.equal(shell.isActiveSection("/pipelines", "/pipelines"), true);
  assert.equal(shell.isActiveSection("/pipelines", "/pipelines/abc-123"), true);
  // /admin is the section prefix even though the link's href is /admin/users.
  assert.equal(shell.isActiveSection("/admin", "/admin/users"), true);
  assert.equal(shell.isActiveSection("/pipelines", "/templates"), false);
  // #556: a family's overview is that family's page; another family's overview is not.
  assert.equal(shell.isActiveSection("/pipelines", "/overview/pipelines"), true);
  assert.equal(shell.isActiveSection("/parameter-sets", "/overview/parameter-sets"), true);
  assert.equal(shell.isActiveSection("/pipelines", "/overview/templates"), false);
  assert.equal(shell.isActiveSection("/dashboard", "/overview/dashboards"), false);
  assert.equal(shell.isActiveSection(null, "/pipelines"), false);
  assert.equal(shell.isActiveSection("/pipelines", null), false);
});

test("bare prefixes do not activate any section", () => {
  const shell = loadShell();
  for (const section of ["dashboard", "pipelines", "templates", "datasources", "dashboards", "visualizations", "parameter-sets", "executions", "schedules", "api-console", "promotion", "workspaces", "admin", "docs"]) {
    assert.equal(shell.isActiveSection(`/${section}`, `/${section}x`), false, section);
    assert.equal(shell.isActiveSection(`/${section}`, `/overview/${section}x`), false, section);
  }
  assert.equal(shell.isActiveSection("/dashboard", "/dashboards"), false);
  assert.equal(shell.isActiveSection("/dashboard", "/overview/dashboards"), false);
});

// 079 §A: a rail link carries its section, its group and its label; the group and
// label are what shell.js re-derives the breadcrumb from after a boosted swap.
function mkLink(section, group, label) {
  const classes = new Set(["app-nav-link"]);
  const attrs = { "data-nav-section": section, "data-nav-group": group ?? "", "data-nav-label": label ?? "" };
  return {
    getAttribute: (k) => (k in attrs ? attrs[k] : null),
    setAttribute: (k, v) => { attrs[k] = v; },
    removeAttribute: (k) => { delete attrs[k]; },
    classList: { toggle: (c, on) => (on ? classes.add(c) : classes.delete(c)) },
    has: (c) => classes.has(c),
    attr: (k) => attrs[k],
  };
}

test("syncNavActive toggles .active and aria-current from data-nav-section, not from href", () => {
  const shell = loadShell();
  const links = [mkLink("/dashboard"), mkLink("/executions"), mkLink("/admin")];
  const doc = { querySelectorAll: (sel) => (sel === ".app-nav-link[data-nav-section]" ? links : []) };

  shell.syncNavActive(doc, "/executions?offset=20".split("?")[0]);
  assert.deepEqual(links.map((l) => l.has("active")), [false, true, false]);
  // The highlight is state, not just paint: aria-current rides with the class and is
  // REMOVED from the others, never merely repainted.
  assert.deepEqual(links.map((l) => l.attr("aria-current")), [undefined, "page", undefined]);

  const config = mkLink(null);
  doc.querySelector = selector => selector === '[data-nav-sub="configuration"]' ? config : null;
  shell.syncNavActive(doc, "/admin/configuration");
  assert.deepEqual(links.map(l => l.has("active")), [false, false, false]);
  assert.equal(config.attr("aria-current"), "page");
  shell.syncNavActive(doc, "/admin/users");
  assert.equal(config.has("active"), false);
  assert.equal(config.attr("aria-current"), undefined);
  assert.deepEqual(links.map((l) => l.has("active")), [false, false, true]);
  assert.deepEqual(links.map((l) => l.attr("aria-current")), [undefined, undefined, "page"]);
});

test("applyBoostSwap retargets a boosted swap at #app-main with select and swap spec", () => {
  const shell = loadShell();
  const main = { id: "app-main" };
  const detail = { boosted: true, shouldSwap: true, isError: false };

  assert.equal(shell.applyBoostSwap(detail, main), true);
  assert.equal(detail.target, main);
  assert.equal(detail.selectOverride, "#app-main");
  assert.equal(detail.swapOverride, "outerHTML show:window:top");
});

test("applyBoostSwap leaves partial (non-boosted) swaps alone — the inheritance it replaces", () => {
  const shell = loadShell();
  const main = { id: "app-main" };
  const detail = { boosted: false, shouldSwap: true, isError: false, target: { id: "tpl-results" } };

  assert.equal(shell.applyBoostSwap(detail, main), false);
  assert.equal(detail.target.id, "tpl-results", "partial target untouched");
  assert.equal(detail.selectOverride, undefined);
  assert.equal(detail.swapOverride, undefined);
});

test("applyBoostSwap never touches error responses or non-swapping ones", () => {
  const shell = loadShell();
  const main = { id: "app-main" };

  const err = { boosted: true, shouldSwap: false, isError: true };
  assert.equal(shell.applyBoostSwap(err, main), false);
  assert.equal(err.target, undefined);

  const noSwap = { boosted: true, shouldSwap: false, isError: false };
  assert.equal(shell.applyBoostSwap(noSwap, main), false);

  assert.equal(shell.applyBoostSwap({ boosted: true, shouldSwap: true }, null), false,
    "no #app-main on the page — no policy");
});

test("the progress bar shows and hides by class, tolerating its absence", () => {
  const shell = loadShell();
  const classes = new Set();
  const bar = { classList: { add: (c) => classes.add(c), remove: (c) => classes.delete(c) } };
  const doc = { getElementById: (id) => (id === "app-progress" ? bar : null) };

  shell.showProgress(doc);
  assert.equal(classes.has("active"), true);
  shell.hideProgress(doc);
  assert.equal(classes.has("active"), false);

  const bare = { getElementById: () => null };
  assert.doesNotThrow(() => shell.showProgress(bare));
  assert.doesNotThrow(() => shell.hideProgress(bare));
});

test("init wires the shell once — repeated loads never stack listeners", () => {
  const added = [];
  const onWindow = [];
  globalThis.window = {
    location: { pathname: "/pipelines" },
    localStorage: { setItem() {} },
    // 103 §A: init() also listens for `pageshow` on the WINDOW — the bfcache
    // restores the DOM with `is-pending` still on the link it was left on and
    // fires no htmx event of any kind, so it is the one ending only this covers.
    addEventListener: (t) => onWindow.push(t),
  };
  globalThis.document = {
    readyState: "complete",
    body: { addEventListener: (t) => added.push(t) },
    // 079: init() also stamps the rail's aria-expanded and installs a document-level
    // keydown listener for the avatar menu, so the double grew these two members.
    addEventListener: () => {},
    documentElement: { classList: { toggle: () => {}, contains: () => false } },
    getElementById: () => null,
    querySelectorAll: () => [],
  };
  const shell = loadShell(); // init() runs at load (readyState complete)
  shell.init();
  shell.init();
  const beforeSwapCount = added.filter((t) => t === "htmx:beforeSwap").length;
  assert.equal(beforeSwapCount, 1, "one boost-policy listener across repeated init");
  assert.deepEqual(onWindow, ["popstate", "pageshow"], "the bfcache clear is wired exactly once");
  delete globalThis.window;
  delete globalThis.document;
});

test("a boosted cross-origin click falls back to plain navigation (selfRequestsOnly bridge)", () => {
  const listeners = {};
  const assigned = [];
  globalThis.window = {
    location: {
      pathname: "/docs",
      assign: (href) => assigned.push(href),
    },
    localStorage: { setItem() {} },
    addEventListener: () => {},
  };
  globalThis.document = {
    readyState: "complete",
    body: { addEventListener: (t, fn) => { listeners[t] = fn; } },
    addEventListener: () => {},
    documentElement: { classList: { toggle: () => {}, contains: () => false } },
    getElementById: () => null,
    querySelectorAll: () => [],
  };
  const shell = loadShell(); // init() runs at load

  const external = { getAttribute: (k) => (k === "href" ? "https://github.com/acme/docs" : null) };
  listeners["htmx:invalidPath"]({ detail: { elt: external } });
  assert.deepEqual(assigned, ["https://github.com/acme/docs"]);

  // A same-origin invalid path (misconfiguration, not a link) is NOT navigated.
  const internal = { getAttribute: (k) => (k === "href" ? "/pipelines" : null) };
  listeners["htmx:invalidPath"]({ detail: { elt: internal } });
  assert.equal(assigned.length, 1);
  delete globalThis.window;
  delete globalThis.document;
});

// ---------------------------------------------------------------------------
// 079 §A/§B — the rail's collapsed state, the breadcrumb mirror, the theme
// controls and the avatar menu. All four are things the SERVER computed for the
// first paint and the shell must keep true afterwards, because a boosted swap
// replaces #app-main only and never re-renders the rail or the top bar.
// ---------------------------------------------------------------------------

/** The smallest document these functions actually touch. */
function mkDoc(nodes) {
  const byId = nodes.byId || {};
  const bySelector = nodes.bySelector || {};
  const byQuery = nodes.byQuery || {};
  const classes = new Set(nodes.rootClasses || []);
  const rootAttrs = {};
  return {
    documentElement: {
      classList: {
        toggle: (c, on) => (on ? classes.add(c) : classes.delete(c)),
        contains: (c) => classes.has(c),
      },
      setAttribute: (k, v) => { rootAttrs[k] = v; },
      getAttribute: (k) => rootAttrs[k] ?? null,
    },
    getElementById: (id) => byId[id] ?? null,
    querySelectorAll: (sel) => bySelector[sel] ?? [],
    querySelector: (sel) => byQuery[sel] ?? null,
    activeElement: nodes.activeElement ?? null,
    rootHas: (c) => classes.has(c),
    rootAttr: (k) => rootAttrs[k],
  };
}

function mkEl(attrs = {}) {
  const a = { ...attrs };
  return {
    getAttribute: (k) => (k in a ? a[k] : null),
    setAttribute: (k, v) => { a[k] = v; },
    removeAttribute: (k) => { delete a[k]; },
    attr: (k) => a[k],
    hidden: !!attrs.hidden,
    textContent: attrs.textContent ?? "",
    focused: false,
    focus() { this.focused = true; },
  };
}

test("the rail's collapsed state is written to <html>, to the button and to storage", () => {
  const shell = loadShell();
  const button = mkEl({});
  const doc = mkDoc({ byId: { "rail-collapse": button } });
  const saved = {};
  const storage = { setItem: (k, v) => { saved[k] = v; } };

  shell.setRailCollapsed(doc, true, storage);
  // The class goes on <html> — the same element the layout's pre-paint inline script
  // stamps, so there is one source of truth and no flash of the wrong width.
  assert.equal(doc.rootHas(shell.COLLAPSED_CLASS), true);
  assert.equal(shell.railCollapsed(doc), true);
  assert.equal(button.attr("aria-expanded"), "false");
  assert.equal(saved[shell.RAIL_KEY], "1");

  shell.setRailCollapsed(doc, false, storage);
  assert.equal(shell.railCollapsed(doc), false);
  assert.equal(button.attr("aria-expanded"), "true");
  assert.equal(saved[shell.RAIL_KEY], "0");
});

test("a storage that throws does not stop the rail collapsing", () => {
  const shell = loadShell();
  const doc = mkDoc({});
  const hostile = { setItem() { throw new Error("SecurityError"); } };

  // Private browsing throws on write. A preference that cannot be saved is not a
  // reason to refuse the interaction.
  assert.equal(shell.setRailCollapsed(doc, true, hostile), true);
  assert.equal(shell.railCollapsed(doc), true);
});

test("syncCrumbs re-derives the breadcrumb from the ACTIVE rail link", () => {
  const shell = loadShell();
  const group = mkEl({});
  const sep = mkEl({});
  const page = mkEl({});
  const crumbs = {
    querySelector: (sel) =>
      ({ ".app-crumb-group": group, ".app-crumb-sep": sep, ".app-crumb-page": page })[sel] ?? null,
  };
  const links = [
    mkLink("/dashboard", "", "Dashboard"),
    mkLink("/pipelines", "Build", "Pipelines"),
    mkLink("/api-console", "Operate", "API"),
  ];
  const doc = mkDoc({
    byId: { "app-crumbs": crumbs },
    bySelector: { ".app-nav-link[data-nav-section]": links },
  });

  assert.deepEqual(shell.syncCrumbs(doc, "/pipelines/abc"), { group: "Build", label: "Pipelines" });
  assert.equal(page.textContent, "Pipelines");
  assert.equal(group.textContent, "Build");
  assert.equal(sep.hidden, false);

  // Dashboard has no group: the separator and the group span go away rather than
  // rendering a leading slash.
  assert.deepEqual(shell.syncCrumbs(doc, "/dashboard"), { group: "", label: "Dashboard" });
  assert.equal(group.hidden, true);
  assert.equal(sep.hidden, true);

  // Off-rail (Settings): no active link, so the server-rendered crumb is left alone
  // rather than blanked — the client has nothing better to say.
  assert.deepEqual(shell.syncCrumbs(doc, "/admin/configuration"), { group: "Admin", label: "Configuration" });
  assert.deepEqual(shell.syncCrumbs(doc, "/dashboard"), { group: "", label: "Dashboard" });
  page.textContent = "Settings";
  assert.equal(shell.syncCrumbs(doc, "/settings"), null);
  assert.equal(page.textContent, "Settings");
});

test("themeFromHref reads the theme back out of the swapped stylesheet link", () => {
  const shell = loadShell();
  assert.equal(shell.themeFromHref("/vendor/design-system/themes/dark.css"), "dark");
  assert.equal(shell.themeFromHref("/ctx/vendor/design-system/themes/jetbrains-x.css"), "jetbrains-x");
  assert.equal(shell.themeFromHref("/css/app.css"), null);
  assert.equal(shell.themeFromHref(null), null);
});

test("applyTheme flips the icon, the toggle's next value, the segment and the swatches", () => {
  const shell = loadShell();
  const sun = mkEl({ "data-mode-icon": "light" });
  const moon = mkEl({ "data-mode-icon": "dark", hidden: true });
  const toggle = mkEl({ "hx-vals": '{"theme":"dark"}' });
  const light = mkEl({ "data-mode": "light" });
  const dark = mkEl({ "data-mode": "dark" });
  const auto = mkEl({ "data-mode": "auto" });
  const ocean = mkEl({ "data-swatch": "ocean" });
  const saas = mkEl({ "data-swatch": "saas" });
  const name = mkEl({});
  const doc = mkDoc({
    byId: { "mode-toggle": toggle, "app-theme-name": name },
    bySelector: {
      "[data-mode-icon]": [sun, moon],
      "#app-appearance [data-mode]": [light, dark, auto],
      ".app-swatch[data-swatch]": [ocean, saas],
    },
  });

  shell.applyTheme(doc, "dark");
  assert.equal(doc.rootAttr("data-theme"), "dark");
  assert.equal(sun.hidden, true);
  assert.equal(moon.hidden, false);
  // The toggle always asks for the OTHER mode — after switching to dark it offers light.
  assert.equal(toggle.attr("hx-vals"), '{"theme":"light"}');
  assert.equal(toggle.attr("aria-label"), "Switch to light");
  assert.deepEqual([light, dark, auto].map((b) => b.attr("aria-pressed")), ["false", "true", "false"]);
  assert.deepEqual([ocean, saas].map((b) => b.attr("aria-pressed")), ["false", "false"]);
  assert.equal(name.textContent, "dark");

  // A palette is the same one preference: the mode segment goes fully unpressed.
  shell.applyTheme(doc, "ocean");
  assert.equal(doc.rootAttr("data-theme"), "ocean");
  assert.deepEqual([light, dark, auto].map((b) => b.attr("aria-pressed")), ["false", "false", "false"]);
  assert.deepEqual([ocean, saas].map((b) => b.attr("aria-pressed")), ["true", "false"]);
  // A palette is not dark, so the sun comes back.
  assert.equal(sun.hidden, false);
});

test("applyTheme with no theme is a no-op — a refused write must not blank the controls", () => {
  const shell = loadShell();
  const name = mkEl({ textContent: "saas" });
  const doc = mkDoc({ byId: { "app-theme-name": name } });

  assert.equal(shell.applyTheme(doc, null), null);
  assert.equal(name.textContent, "saas");
});

test("the avatar menu opens, closes and reports its state through aria-expanded", () => {
  const shell = loadShell();
  const menu = mkEl({ hidden: true });
  const avatar = mkEl({ "aria-expanded": "false" });
  const doc = mkDoc({ byId: { "app-user-menu": menu, "app-avatar": avatar } });

  assert.equal(shell.menuIsOpen(doc), false);
  shell.setMenuOpen(doc, true);
  assert.equal(menu.hidden, false);
  assert.equal(avatar.attr("aria-expanded"), "true");
  assert.equal(shell.menuIsOpen(doc), true);

  shell.setMenuOpen(doc, false);
  assert.equal(menu.hidden, true);
  assert.equal(avatar.attr("aria-expanded"), "false");
});

test("choosing an item in the avatar menu closes it — a mode, a swatch, Settings, Log out alike", () => {
  // The owner (2026-09-13): "the top-right menu does not go away when we select an
  // option". Closing was outside-click or Escape only: a click INSIDE .app-user never
  // closed it, so a theme change left the menu hanging, and Settings — a boosted
  // navigation that swaps only #app-main — left it open across the new screen.
  // Driven through the REAL body click listener init() installs, not a helper.
  const listeners = {};
  globalThis.window = { location: { pathname: "/pipelines" }, localStorage: { setItem() {} }, addEventListener() {} };
  const menu = mkEl({ hidden: false });
  const avatar = mkEl({ "aria-expanded": "true" });
  const byId = { "app-user-menu": menu, "app-avatar": avatar };
  globalThis.document = {
    readyState: "complete",
    body: { addEventListener: (t, fn) => { listeners[t] = fn; } },
    addEventListener() {},
    documentElement: { classList: { toggle() {}, contains: () => false } },
    getElementById: (id) => byId[id] ?? null,
    querySelectorAll: () => [],
  };
  loadShell(); // init() runs at load and wires the click listener
  const doc = globalThis.document;
  // A target inside the menu answers closest() by role: an actionable item matches
  // the selection selector; the identity block and the row labels do not.
  const inMenu = (actionable) => ({
    closest: (sel) => {
      if (sel === "#app-avatar") return null;
      if (sel === ".app-user") return {};
      return actionable ? {} : null;
    },
  });
  const click = (target) => listeners.click({ target, stopPropagation() {} });

  // The identity block and a row label are not choices: the menu stays.
  click(inMenu(false));
  assert.equal(menu.hidden, false, "a click on the menu's own chrome keeps it open");

  // Any actionable item closes it and hands focus back to the trigger (the WAI-ARIA
  // menu contract — otherwise a keyboard user is left inside a hidden subtree).
  click(inMenu(true));
  assert.equal(menu.hidden, true, "choosing an item closes the menu");
  assert.equal(avatar.attr("aria-expanded"), "false");
  assert.equal(avatar.focused, true, "focus returns to the avatar");

  // Outside click still closes; the avatar still toggles.
  menu.hidden = false;
  click({ closest: () => null });
  assert.equal(menu.hidden, true, "an outside click closes it");
  click({ closest: (sel) => (sel === "#app-avatar" ? {} : null) });
  assert.equal(menu.hidden, false, "the avatar opens it");
  delete globalThis.window;
  delete globalThis.document;
});

test("menuSelection names the actionable items and nothing else", () => {
  const shell = loadShell();
  const hit = {};
  assert.equal(shell.menuSelection({ closest: (sel) => (sel === shell.MENU_SELECTION ? hit : null) }), hit);
  assert.equal(shell.menuSelection({ closest: () => null }), null);
  assert.equal(shell.menuSelection(null), null);
  // The selector covers every kind of choice the layout renders: menuitem links and the
  // Log out button, the three menuitemradio mode buttons, and the palette swatches.
  for (const part of ['[role="menuitem"]', '[role="menuitemradio"]', ".app-swatch"]) {
    assert.ok(shell.MENU_SELECTION.includes("#app-user-menu " + part), part);
  }
});

test("arrow keys move focus inside the menu, wrapping at both ends", () => {
  const shell = loadShell();
  const items = [mkEl({ role: "menuitem" }), mkEl({ role: "menuitem" }), mkEl({ role: "menuitem" })];
  const menu = { querySelectorAll: () => items };
  const doc = mkDoc({ byId: { "app-user-menu": menu } });

  // Nothing focused yet: ArrowDown lands on the first item.
  assert.equal(shell.moveMenuFocus(doc, 1), items[0]);

  doc.activeElement = items[0];
  assert.equal(shell.moveMenuFocus(doc, 1), items[1]);
  doc.activeElement = items[2];
  assert.equal(shell.moveMenuFocus(doc, 1), items[0], "wraps forwards");
  doc.activeElement = items[0];
  assert.equal(shell.moveMenuFocus(doc, -1), items[2], "wraps backwards");
  assert.equal(shell.moveMenuFocus(doc, "first"), items[0]);
  assert.equal(shell.moveMenuFocus(doc, "last"), items[2]);
  // Focus only — the menu's buttons are htmx triggers and must never be activated
  // by a keyboard move.
  assert.equal(items.every((i) => i.focused), true);
});

// ---------------------------------------------------------------------------
// 085 §D — the every-request busy signal: createBusyTracker counts requests in
// flight (bar shows on 0→1, hides on →0), marks the originating <button>
// aria-disabled, and arms the delayed skeleton on the swap target. Driven here
// with a fake clock and hand-rolled elements — same harness as above.
// ---------------------------------------------------------------------------

/** A fake clock: setTimeout records, fire() runs, clearTimeout drops. */
function mkClock() {
  const pending = [];
  return {
    setTimeout: (fn) => (pending.push(fn), fn),
    clearTimeout: (fn) => {
      const at = pending.indexOf(fn);
      if (at !== -1) pending.splice(at, 1);
    },
    fireNext: () => pending.shift()(),
    pendingCount: () => pending.length,
  };
}

/** An element double with the surface the tracker touches. */
function mkBusyEl(tagName) {
  const attrs = {};
  const classes = new Set();
  const el = {
    tagName,
    className: "",
    classList: { add: (c) => classes.add(c), remove: (c) => classes.delete(c) },
    hasClass: (c) => classes.has(c),
    children: [],
    parentNode: null,
    getAttribute: (k) => (k in attrs ? attrs[k] : null),
    setAttribute: (k, v) => { attrs[k] = v; },
    removeAttribute: (k) => { delete attrs[k]; },
    appendChild: (child) => { el.children.push(child); child.parentNode = el; },
    removeChild: (child) => {
      const at = el.children.indexOf(child);
      if (at !== -1) el.children.splice(at, 1);
      child.parentNode = null;
    },
    attr: (k) => attrs[k],
  };
  return el;
}

/** A doc double: the progress bar by id plus createElement for the skeleton. */
function mkBusyDoc() {
  const classes = new Set();
  const bar = { classList: { add: (c) => classes.add(c), remove: (c) => classes.delete(c) } };
  return {
    barActive: () => classes.has("active"),
    getElementById: (id) => (id === "app-progress" ? bar : null),
    createElement: (tag) => mkBusyEl(tag.toUpperCase()),
  };
}

test("the bar shows on the first request and hides only when the LAST one ends", () => {
  const shell = loadShell();
  const clock = mkClock();
  const doc = mkBusyDoc();
  const tracker = shell.createBusyTracker(clock, shell.SKELETON_DELAY_MS);

  // Interleaved: a tree expand (A) and a detail load (B) overlap; A ending
  // first must not hide the bar B is still holding.
  tracker.begin(doc, mkBusyEl("SUMMARY"), mkBusyEl("DIV"));
  assert.equal(doc.barActive(), true);
  assert.equal(tracker.inFlight(), 1);
  tracker.begin(doc, mkBusyEl("BUTTON"), mkBusyEl("DIV"));
  assert.equal(tracker.inFlight(), 2);

  tracker.end(doc, mkBusyEl("SUMMARY"), mkBusyEl("DIV"));
  assert.equal(doc.barActive(), true, "B still in flight — the bar stays");
  tracker.end(doc, mkBusyEl("BUTTON"), mkBusyEl("DIV"));
  assert.equal(doc.barActive(), false);
  assert.equal(tracker.inFlight(), 0);

  // A stray end (a terminal event with no matching begin) clamps at zero and
  // never errors — the one guard against a bar stuck on by bookkeeping drift.
  assert.doesNotThrow(() => tracker.end(doc, mkBusyEl("BUTTON"), mkBusyEl("DIV")));
  assert.equal(tracker.inFlight(), 0);
  assert.equal(doc.barActive(), false);
});

test("the originating button is busy-classed and aria-disabled for the flight; summaries and inputs get the class only", () => {
  const shell = loadShell();
  const clock = mkClock();
  const doc = mkBusyDoc();
  const tracker = shell.createBusyTracker(clock, shell.SKELETON_DELAY_MS);
  const button = mkBusyEl("BUTTON");
  const summary = mkBusyEl("SUMMARY");
  const input = mkBusyEl("INPUT");

  tracker.begin(doc, button, null);
  assert.equal(button.hasClass(shell.BUSY_CLASS), true);
  assert.equal(button.attr("aria-disabled"), "true");
  tracker.end(doc, button, null);
  assert.equal(button.hasClass(shell.BUSY_CLASS), false);
  assert.equal(button.attr("aria-disabled"), undefined);

  // The marker is the SHELL's own, not htmx's .htmx-request — htmx 2.0.10 puts
  // its class on the hx-indicator target instead when the element carries
  // hx-indicator, so the control itself would go unmarked. Every requesting
  // element gets the class (the chevron spin keys off it on summaries); only
  // buttons get aria-disabled — a folder's summary must stay operable while
  // its level loads (the §C hammer pins collapse/re-expand mid-fetch), and a
  // search input must keep accepting keystrokes.
  tracker.begin(doc, summary, null);
  tracker.begin(doc, input, null);
  assert.equal(summary.hasClass(shell.BUSY_CLASS), true);
  assert.equal(input.hasClass(shell.BUSY_CLASS), true);
  assert.equal(summary.attr("aria-disabled"), undefined);
  assert.equal(input.attr("aria-disabled"), undefined);
  tracker.end(doc, summary, null);
  tracker.end(doc, input, null);
  assert.equal(summary.hasClass(shell.BUSY_CLASS), false);
  assert.equal(input.hasClass(shell.BUSY_CLASS), false);

  // A button that was ALREADY aria-disabled is not one we marked — end must
  // not strip a state it did not set.
  const preset = mkBusyEl("BUTTON");
  preset.setAttribute("aria-disabled", "true");
  tracker.begin(doc, preset, null);
  tracker.end(doc, preset, null);
  assert.equal(preset.attr("aria-disabled"), "true");
});

test("the skeleton appears only after the delay, and a fast swap never flashes it", () => {
  const shell = loadShell();
  const clock = mkClock();
  const doc = mkBusyDoc();
  const tracker = shell.createBusyTracker(clock, shell.SKELETON_DELAY_MS);
  const target = mkBusyEl("DIV");

  // Fast: the request ends before the timer fires — timer cancelled, no
  // aria-busy, no skeleton, nothing left behind.
  tracker.begin(doc, mkBusyEl("BUTTON"), target);
  assert.equal(clock.pendingCount(), 1);
  tracker.end(doc, mkBusyEl("BUTTON"), target);
  assert.equal(clock.pendingCount(), 0);
  assert.equal(target.attr("aria-busy"), undefined);
  assert.equal(target.children.length, 0);

  // Slow: the timer fires in flight — aria-busy plus ONE design-system
  // skeleton row; the request's end removes both.
  tracker.begin(doc, mkBusyEl("BUTTON"), target);
  clock.fireNext();
  assert.equal(target.attr("aria-busy"), "true");
  assert.equal(target.children.length, 1);
  assert.equal(
    target.children[0].className,
    "ds-skeleton ds-skeleton-table-row " + shell.SKELETON_CLASS,
  );
  assert.equal(target.children[0].attr("aria-hidden"), "true");
  tracker.end(doc, mkBusyEl("BUTTON"), target);
  assert.equal(target.attr("aria-busy"), undefined);
  assert.equal(target.children.length, 0);
});

// ---------------------------------------------------------------------------
// The owner's document scrollbar (2026-09-13, /dashboard): the skeleton on BODY.
// A boosted navigation's htmx target at beforeRequest is <body> — shell.js only
// retargets it at beforeSwap — so a slow boosted request armed the skeleton row
// on body, outside the 100dvh shell, and the document grew by one row. htmx
// then snapshotted the page for history WITH that row in it (the snapshot is
// taken during the swap, before afterRequest removes the live one), and Back
// restored the row as static markup nobody owned. Three guards, one root:
// the skeleton never lands on body; the snapshot never carries one; a restore
// purges any orphan. Driven through the REAL listeners init() installs.

function mkShellDoc() {
  const listeners = {};
  const main = mkBusyEl("MAIN");
  const body = mkBusyEl("BODY");
  const bar = mkBusyEl("DIV");
  const all = () => [body, main, ...body.children, ...main.children];
  const doc = {
    readyState: "complete",
    // Several shell listeners share an event name (beforeRequest: the busy tracker and
    // the click acknowledgement), so the double keeps ALL of them and fires each.
    body: Object.assign(body, { addEventListener: (t, fn) => { (listeners[t] = listeners[t] || []).push(fn); } }),
    addEventListener() {},
    documentElement: { classList: { toggle() {}, contains: () => false } },
    getElementById: (id) => (id === "app-main" ? main : id === "app-progress" ? bar : null),
    createElement: (tag) => mkBusyEl(tag.toUpperCase()),
    querySelectorAll: (sel) => {
      if (sel === ".app-target-skeleton") return all().filter((e) => (e.className || "").includes("app-target-skeleton"));
      if (sel === '[aria-busy="true"]') return all().filter((e) => e.getAttribute("aria-busy") === "true");
      return [];
    },
  };
  const fire = (type, evt) => (listeners[type] || []).forEach((fn) => fn(evt));
  return { doc, fire, main, body };
}

test("a boosted request's skeleton lands in #app-main, never on body, and clears on the original target", () => {
  const timers = mkClock();
  globalThis.window = { location: { pathname: "/dashboard" }, localStorage: { setItem() {} }, addEventListener() {}, setTimeout: timers.setTimeout, clearTimeout: timers.clearTimeout };
  const { doc, fire, main, body } = mkShellDoc();
  globalThis.document = doc;
  loadShell();
  const link = mkBusyEl("A");
  const detail = { boosted: true, target: body, elt: link, shouldSwap: true };
  fire("htmx:beforeRequest", { detail });
  timers.fireNext(); // the 150ms arm
  assert.equal(body.children.length, 0, "nothing is ever appended to body");
  assert.equal(main.children.length, 1, "the skeleton stands in the pane the swap will replace");
  assert.equal(main.getAttribute("aria-busy"), "true");
  // htmx's afterRequest carries the SAME detail object — target still body.
  fire("htmx:afterRequest", { detail });
  assert.equal(main.children.length, 0);
  assert.equal(main.getAttribute("aria-busy"), null);
  delete globalThis.window;
  delete globalThis.document;
});

test("the history snapshot never carries a skeleton: beforeHistorySave strips the live ones", () => {
  const timers = mkClock();
  globalThis.window = { location: { pathname: "/dashboard" }, localStorage: { setItem() {} }, addEventListener() {}, setTimeout: timers.setTimeout, clearTimeout: timers.clearTimeout };
  const { doc, fire, main } = mkShellDoc();
  globalThis.document = doc;
  loadShell();
  const detail = { boosted: true, target: doc.body, elt: mkBusyEl("A"), shouldSwap: true };
  fire("htmx:beforeRequest", { detail });
  timers.fireNext();
  assert.equal(main.children.length, 1);
  fire("htmx:beforeHistorySave", { detail: { path: "/dashboard", historyElt: doc.body } });
  assert.equal(main.children.length, 0, "the snapshot htmx is about to take has no skeleton in it");
  assert.equal(main.getAttribute("aria-busy"), null);
  // The request is still in flight; its ending must not throw or double-remove.
  fire("htmx:afterRequest", { detail });
  assert.equal(main.children.length, 0);
  delete globalThis.window;
  delete globalThis.document;
});

test("a restored page purges any orphan skeleton and stale aria-busy — the cache already poisoned in the field", () => {
  globalThis.window = { location: { pathname: "/dashboard" }, localStorage: { setItem() {} }, addEventListener() {} };
  const { doc, fire, body } = mkShellDoc();
  globalThis.document = doc;
  loadShell();
  const orphan = mkBusyEl("DIV");
  orphan.className = "ds-skeleton ds-skeleton-table-row app-target-skeleton";
  body.appendChild(orphan);
  body.setAttribute("aria-busy", "true");
  fire("htmx:historyRestore", { detail: { path: "/dashboard" } });
  assert.equal(body.children.length, 0, "the orphan is gone");
  assert.equal(body.getAttribute("aria-busy"), null, "and the stale busy mark with it");
  delete globalThis.window;
  delete globalThis.document;
});

test("swapTargetFor resolves a boosted request to #app-main up front, and leaves a partial's target alone", () => {
  const shell = loadShell();
  const main = {};
  const pane = {};
  const doc = { getElementById: (id) => (id === "app-main" ? main : null) };
  assert.equal(shell.swapTargetFor({ boosted: true, target: "body" }, doc), main);
  assert.equal(shell.swapTargetFor({ boosted: false, target: pane }, doc), pane);
  assert.equal(shell.swapTargetFor({ boosted: true, target: "body" }, { getElementById: () => null }), "body", "no main on the page: the request's own target");
  assert.equal(shell.swapTargetFor(null, doc), null);
});

test("concurrent requests into the same target share one skeleton; different targets get their own", () => {
  const shell = loadShell();
  const clock = mkClock();
  const doc = mkBusyDoc();
  const tracker = shell.createBusyTracker(clock, shell.SKELETON_DELAY_MS);
  const pane = mkBusyEl("DIV");
  const other = mkBusyEl("DIV");

  // Two selections into #template-detail (the hx-sync abort pair): one timer,
  // one skeleton; the FIRST request's end leaves both alone because the second
  // is still in flight.
  tracker.begin(doc, mkBusyEl("BUTTON"), pane);
  tracker.begin(doc, mkBusyEl("BUTTON"), pane);
  assert.equal(clock.pendingCount(), 1, "one timer per target, not per request");
  clock.fireNext();
  assert.equal(pane.children.length, 1);
  tracker.end(doc, mkBusyEl("BUTTON"), pane);
  assert.equal(pane.attr("aria-busy"), "true", "the second request still holds the pane");
  assert.equal(pane.children.length, 1);
  tracker.end(doc, mkBusyEl("BUTTON"), pane);
  assert.equal(pane.attr("aria-busy"), undefined);
  assert.equal(pane.children.length, 0);

  // Different panes are independent: clearing one never touches the other.
  tracker.begin(doc, mkBusyEl("BUTTON"), pane);
  tracker.begin(doc, mkBusyEl("BUTTON"), other);
  assert.equal(clock.pendingCount(), 2);
  clock.fireNext(); // pane's timer
  clock.fireNext(); // other's timer
  tracker.end(doc, mkBusyEl("BUTTON"), pane);
  assert.equal(pane.children.length, 0);
  assert.equal(other.attr("aria-busy"), "true");
  assert.equal(other.children.length, 1);
  tracker.end(doc, mkBusyEl("BUTTON"), other);
  assert.equal(other.children.length, 0);
});

// ---------------------------------------------------------------- 103 §A / §B
//
// The click's acknowledgement and the entrance, driven on a fake clock. The
// state machine is what these pin: the 150ms arm exists so a fast swap never
// flashes the pill, and the clear must be total across three different kinds of
// ending (settle, htmx error/abort, bfcache restore) — only their union covers
// every path, and a link left dimmed forever is worse than no feedback at all.

/** An element double with `closest`, `classList.contains` and attributes. */
function mkFeelEl(tagName, attrs = {}, parents = []) {
  const classes = new Set();
  const own = { ...attrs };
  const el = {
    tagName,
    classList: {
      add: (c) => classes.add(c),
      remove: (c) => classes.delete(c),
      contains: (c) => classes.has(c),
    },
    getAttribute: (k) => (k in own ? own[k] : null),
    setAttribute: (k, v) => { own[k] = v; },
    removeAttribute: (k) => { delete own[k]; },
    // The chain the real `closest` walks, described as [selector, element] pairs.
    closest: (sel) => {
      if (matches(el, sel)) return el;
      const hit = parents.find(([s]) => s === sel);
      return hit ? hit[1] : null;
    },
    listeners: {},
    addEventListener: (type, fn) => { el.listeners[type] = fn; },
    fire: (type) => el.listeners[type] && el.listeners[type](),
    has: (c) => classes.has(c),
    attr: (k) => own[k],
  };
  return el;
}

/** The two selectors boostedNavScope asks the ELEMENT ITSELF about. */
function matches(el, sel) {
  if (sel === "a[href]") return el.tagName === "A" && el.getAttribute("href") !== null;
  if (sel === "[hx-boost]") return el.getAttribute("hx-boost") !== null;
  return false;
}

/** A doc double carrying just the status pill. */
function mkFeelDoc(pill) {
  return { getElementById: (id) => (id === "app-status-pill" ? pill : null) };
}

function mkPill() {
  return mkFeelEl("DIV", { hidden: "hidden" });
}

test("a boosted nav click pends the link, arms the pill at 150ms, and settles clean", () => {
  const shell = loadShell();
  const clock = mkClock();
  const pill = mkPill();
  const doc = mkFeelDoc(pill);
  const tracker = shell.createPendingTracker(clock, shell.PENDING_DELAY_MS);

  const nav = mkFeelEl("NAV", { "hx-boost": "true" });
  const link = mkFeelEl("A", { href: "/pipelines" }, [[".app-nav", nav], ["[hx-boost]", nav]]);

  assert.equal(shell.boostedNavScope(link), nav);
  assert.equal(tracker.begin(doc, link, nav), true);

  // The dim lands in the SAME frame as the press — before any request exists.
  assert.equal(link.has(shell.PENDING_CLASS), true);
  assert.equal(link.attr("aria-disabled"), "true");
  assert.equal(nav.has(shell.PENDING_SCOPE_CLASS), true);
  // …and the pill is only ARMED, never shown yet.
  assert.equal(tracker.armed(), true);
  assert.equal(pill.attr("hidden"), "hidden");

  clock.fireNext();
  assert.equal(pill.attr("hidden"), undefined);
  assert.equal(pill.has(shell.PILL_ON_CLASS), true);

  tracker.clear(doc);
  assert.equal(link.has(shell.PENDING_CLASS), false);
  assert.equal(link.attr("aria-disabled"), undefined);
  assert.equal(nav.has(shell.PENDING_SCOPE_CLASS), false);
  assert.equal(pill.has(shell.PILL_ON_CLASS), false);
  assert.equal(pill.attr("hidden"), "hidden");
  assert.equal(tracker.pendingCount(), 0);
});

test("a 40ms swap never flashes the pill — the arm is cancelled, not fired", () => {
  const shell = loadShell();
  const clock = mkClock();
  const pill = mkPill();
  const doc = mkFeelDoc(pill);
  const tracker = shell.createPendingTracker(clock, shell.PENDING_DELAY_MS);
  const nav = mkFeelEl("NAV", { "hx-boost": "true" });
  const link = mkFeelEl("A", { href: "/templates" }, [[".app-nav", nav], ["[hx-boost]", nav]]);

  tracker.begin(doc, link, nav);
  assert.equal(clock.pendingCount(), 1);
  // The swap lands before the arm — the whole point of the 150ms delay.
  tracker.clear(doc);
  assert.equal(clock.pendingCount(), 0, "the timer is cancelled, not left to fire into a settled page");
  assert.equal(pill.attr("hidden"), "hidden");
  assert.equal(pill.has(shell.PILL_ON_CLASS), false);
});

test("an htmx error clears the pending state — afterSettle never fires for one", () => {
  const shell = loadShell();
  const clock = mkClock();
  const pill = mkPill();
  const doc = mkFeelDoc(pill);
  const tracker = shell.createPendingTracker(clock, shell.PENDING_DELAY_MS);
  const nav = mkFeelEl("NAV", { "hx-boost": "true" });
  const link = mkFeelEl("A", { href: "/executions" }, [[".app-nav", nav], ["[hx-boost]", nav]]);

  tracker.begin(doc, link, nav);
  clock.fireNext(); // the request is slow; the pill is up
  assert.equal(pill.has(shell.PILL_ON_CLASS), true);

  // htmx:responseError / sendError / timeout / swapError / sendAbort all route
  // here, because NONE of them is followed by an afterSettle.
  tracker.clear(doc);
  assert.equal(link.has(shell.PENDING_CLASS), false);
  assert.equal(pill.has(shell.PILL_ON_CLASS), false);
});

test("pending never unsets an aria-disabled it did not set, and never double-marks", () => {
  const shell = loadShell();
  const clock = mkClock();
  const doc = mkFeelDoc(mkPill());
  const tracker = shell.createPendingTracker(clock, shell.PENDING_DELAY_MS);
  // A control that was ALREADY aria-disabled (085 §D's busy marking, or a
  // server-rendered disabled action) must come back exactly as it was.
  const link = mkFeelEl("A", { href: "/promotion", "aria-disabled": "true" });

  tracker.begin(doc, link, null);
  assert.equal(tracker.begin(doc, link, null), false, "a second click on a pending link is a no-op");
  assert.equal(clock.pendingCount(), 1, "one arm per navigation, not one per click");
  tracker.clear(doc);
  assert.equal(link.attr("aria-disabled"), "true", "restored to what it was, not stripped");
});


test("#358 — the snapshot carries no pending chrome: it comes off the live page at beforeHistorySave", () => {
  const shell = loadShell();
  const clock = mkClock();
  const pill = mkPill();
  const doc = mkFeelDoc(pill);
  const tracker = shell.createPendingTracker(clock, shell.PENDING_DELAY_MS);
  const nav = mkFeelEl("NAV", { "hx-boost": "true" });
  const link = mkFeelEl("A", { href: "/pipelines" }, [[".app-nav", nav], ["[hx-boost]", nav]]);

  tracker.begin(doc, link, nav);
  assert.equal(link.has(shell.PENDING_CLASS), true);

  // The save fires mid-navigation (before the settle): the transient chrome comes
  // off NOW, or the cached markup restores a link that looks clicked and answers
  // aria-disabled — dead chrome on the restored page.
  tracker.snapshotClean();
  assert.equal(link.has(shell.PENDING_CLASS), false, "the snapshot carries no is-pending");
  assert.equal(nav.has(shell.PENDING_SCOPE_CLASS), false, "the snapshot carries no pending scope");
  assert.equal(link.attr("aria-disabled"), undefined, "the aria-disabled WE set comes off");
  // The entries survive (the navigation's ending still runs and finds nothing to do).
  assert.equal(tracker.pendingCount(), 2, "the link and its scope are still tracked");
  tracker.clear(doc);
  assert.equal(tracker.pendingCount(), 0, "the ending finds nothing left to remove and clears");
});

test("#358 — a restored element with pending or busy chrome is an orphan and is stripped", () => {
  const shell = loadShell();
  const clock = mkClock();
  const doc = mkFeelDoc(mkPill());
  const tracker = shell.createPendingTracker(clock, shell.PENDING_DELAY_MS);

  const classes = new Set();
  const restored = {
    tagName: "A",
    classList: { add: (c) => classes.add(c), remove: (c) => classes.delete(c), contains: (c) => classes.has(c) },
    attrs: { "aria-disabled": "true" },
    getAttribute: (k) => (k in restored.attrs ? restored.attrs[k] : null),
    removeAttribute: (k) => { delete restored.attrs[k]; },
  };
  const clean = {
    tagName: "BUTTON",
    classList: { add: () => {}, remove: () => {}, contains: () => false },
    attrs: { "aria-disabled": "true" },
    getAttribute: (k) => (k in clean.attrs ? clean.attrs[k] : null),
    removeAttribute: (k) => { delete clean.attrs[k]; },
  };
  // The selector matches ONLY class-carrying strays — a control without the
  // tracker's classes is never in the purge's reach, so its own aria-disabled
  // (a server-rendered disabled action) is untouched by construction.
  const doc2 = {
    getElementById: () => null,
    querySelectorAll: (sel) => (sel.includes("is-pending") ? [restored] : []),
  };

  classes.add(shell.PENDING_CLASS);
  assert.equal(tracker.purgeOrphans(doc2), 1, "every stray is counted");
  assert.equal(classes.has(shell.PENDING_CLASS), false, "the restored link's orphan class is gone");
  assert.equal(restored.getAttribute("aria-disabled"), null, "the orphan's aria-disabled goes with it");
  assert.equal(clean.getAttribute("aria-disabled"), "true", "a control WITHOUT the tracker's classes keeps its own aria-disabled");
  // No querySelectorAll (node --test's bare docs): a counted no-op, not a throw.
  assert.equal(tracker.purgeOrphans({}), 0);
});

test("boostedNavScope refuses everything htmx itself would not boost", () => {
  const shell = loadShell();
  const nav = mkFeelEl("NAV", { "hx-boost": "true" });
  const main = mkFeelEl("MAIN", { "hx-boost": "true" });
  const chain = [[".app-nav", nav], ["[hx-boost]", nav]];

  // In-content links scope to whatever carries the boost (there is no rail group).
  const inMain = mkFeelEl("A", { href: "/pipelines/abc" }, [["[hx-boost]", main]]);
  assert.equal(shell.boostedNavScope(inMain), main);

  // A fragment link, a new-tab link and a download are navigations htmx leaves alone.
  assert.equal(shell.boostedNavScope(mkFeelEl("A", { href: "#top" }, chain)), null);
  assert.equal(shell.boostedNavScope(mkFeelEl("A", { href: "/x", target: "_blank" }, chain)), null);
  assert.equal(shell.boostedNavScope(mkFeelEl("A", { href: "/x", download: "" }, chain)), null);
  assert.equal(shell.boostedNavScope(mkFeelEl("A", {}, chain)), null);
  // hx-boost="false" on the link itself: `closest("[hx-boost]")` finds the LINK,
  // exactly as htmx's own lookup does, and the answer is no.
  assert.equal(shell.boostedNavScope(mkFeelEl("A", { href: "/logout", "hx-boost": "false" }, chain)), null);
  // Outside any boosting ancestor (the anonymous shell's brand link).
  assert.equal(shell.boostedNavScope(mkFeelEl("A", { href: "/" }, [])), null);
});

test("a form's pending rides on its submit button, which htmx never names", () => {
  const shell = loadShell();
  const clock = mkClock();
  const pill = mkPill();
  const doc = mkFeelDoc(pill);
  const tracker = shell.createPendingTracker(clock, shell.PENDING_DELAY_MS);

  const button = mkFeelEl("BUTTON", { type: "submit" });
  const form = mkFeelEl("FORM");
  form.querySelector = (sel) => (sel.includes("submit") ? button : null);

  assert.equal(shell.submitControl(form), button);
  tracker.begin(doc, shell.submitControl(form), form);
  assert.equal(button.has(shell.PENDING_CLASS), true);
  assert.equal(button.attr("aria-disabled"), "true");
  assert.equal(form.has(shell.PENDING_SCOPE_CLASS), true);
  clock.fireNext();
  assert.equal(pill.has(shell.PILL_ON_CLASS), true);
  tracker.clear(doc);
  assert.equal(button.has(shell.PENDING_CLASS), false);

  // A form with no submit control is not a crash and not a pend.
  const bare = mkFeelEl("FORM");
  bare.querySelector = () => null;
  assert.equal(shell.submitControl(bare), null);
  assert.equal(shell.submitControl(null), null);
});

test("the entrance class comes off on animationend, and off anyway if none ever runs", () => {
  const shell = loadShell();
  const clock = mkClock();
  const main = mkFeelEl("MAIN", { id: "app-main" });

  assert.equal(shell.markEntrance(clock, null), false, "no #app-main — nothing to animate");
  shell.markEntrance(clock, main);
  assert.equal(main.has(shell.ENTER_CLASS), true);
  main.fire("animationend");
  assert.equal(main.has(shell.ENTER_CLASS), false, "the normal path: the animation ended");

  // prefers-reduced-motion sets `animation: none` (app.css), so animationend
  // NEVER fires — the fallback timer is the only thing that takes the class off,
  // and without it the class would be permanent state on a reduced-motion machine.
  const quiet = mkFeelEl("MAIN", { id: "app-main" });
  quiet.addEventListener = () => {};
  const quietClock = mkClock(); // its own clock: the first entrance's fallback is still armed
  shell.markEntrance(quietClock, quiet);
  assert.equal(quiet.has(shell.ENTER_CLASS), true);
  quietClock.fireNext();
  assert.equal(quiet.has(shell.ENTER_CLASS), false);
});

// ---------------------------------------------------------------------------
// 110 §A — the phone drawer. rail-open is a class on <html> like the collapse
// but NEVER persisted, and the focus choreography only fires on a real state
// CHANGE (the no-change early return is what makes an afterSettle-wired close
// safe at desktop widths). rail-expanded records the opposite rail choice for
// the 761–1100 default flip; only a REAL user click may write it.
// ---------------------------------------------------------------------------

test("setRailOpen toggles the class on <html>, mirrors aria-expanded, and moves focus only on a change", () => {
  const shell = loadShell();
  const opener = mkEl({ "aria-expanded": "false" });
  const firstLink = mkEl({});
  const doc = mkDoc({
    byId: { "rail-open": opener },
    byQuery: { ".app-nav-link": firstLink },
  });

  // Closed → open: class on <html>, opener says so, focus lands on the first link.
  shell.setRailOpen(doc, true);
  assert.equal(doc.rootHas(shell.RAIL_OPEN_CLASS), true);
  assert.equal(shell.railOpen(doc), true);
  assert.equal(opener.attr("aria-expanded"), "true");
  assert.equal(firstLink.focused, true);

  // Open → closed: focus returns to the opener.
  shell.setRailOpen(doc, false);
  assert.equal(shell.railOpen(doc), false);
  assert.equal(opener.attr("aria-expanded"), "false");
  assert.equal(opener.focused, true);

  // Closed → closed (the afterSettle path on a desktop swap): a no-op that must
  // not move focus anywhere.
  firstLink.focused = false;
  opener.focused = false;
  shell.setRailOpen(doc, false);
  assert.equal(firstLink.focused, false);
  assert.equal(opener.focused, false);
});

test("a rail-open class already on <html> is synced at init without focus side effects", () => {
  const shell = loadShell();
  const opener = mkEl({ "aria-expanded": "false" });
  const doc = mkDoc({ byId: { "rail-open": opener }, rootClasses: ["rail-open"] });

  // The init call re-asserts the current state; the drawer must not be
  // re-opened onto focus by bookkeeping.
  shell.setRailOpen(doc, shell.railOpen(doc));
  assert.equal(opener.attr("aria-expanded"), "true");
  assert.equal(opener.focused, false);
});

test("only a real click records the expanded choice; the init sync must not", () => {
  const shell = loadShell();
  const saved = {};
  const storage = { setItem: (k, v) => { saved[k] = v; } };

  // Init-style sync (storage = null): the class is left alone so the 761–1100
  // CSS default keeps governing an undecided user.
  const initDoc = mkDoc({});
  shell.setRailCollapsed(initDoc, false, null);
  assert.equal(initDoc.rootHas(shell.EXPANDED_CLASS), false);

  // A real expand: rail-expanded ON (the default must not re-collapse it) …
  const expandDoc = mkDoc({ rootClasses: ["rail-collapsed"] });
  shell.setRailCollapsed(expandDoc, false, storage);
  assert.equal(expandDoc.rootHas(shell.EXPANDED_CLASS), true);
  assert.equal(expandDoc.rootHas(shell.COLLAPSED_CLASS), false);
  assert.equal(saved[shell.RAIL_KEY], "0");

  // …and a real collapse takes it back off.
  const collapseDoc = mkDoc({ rootClasses: ["rail-expanded"] });
  shell.setRailCollapsed(collapseDoc, true, storage);
  assert.equal(collapseDoc.rootHas(shell.EXPANDED_CLASS), false);
  assert.equal(collapseDoc.rootHas(shell.COLLAPSED_CLASS), true);
  assert.equal(saved[shell.RAIL_KEY], "1");
});

test("railVisuallyCollapsed reads the band the reader is in, not just the class", () => {
  const shell = loadShell();
  // A window whose matchMedia says "you are in the 761–1100 default band".
  const inBand = { matchMedia: (q) => ({ matches: q === shell.DEFAULT_COLLAPSED_QUERY }) };
  // A window above the band (desktop default: expanded).
  const wide = { matchMedia: () => ({ matches: false }) };

  // Desktop, undecided: expanded.
  assert.equal(shell.railVisuallyCollapsed(mkDoc({}), wide), false);
  // Default band, undecided: the CSS default is what the reader SEES.
  assert.equal(shell.railVisuallyCollapsed(mkDoc({}), inBand), true);
  // Default band, but the user expanded: their choice wins over the default.
  assert.equal(shell.railVisuallyCollapsed(mkDoc({ rootClasses: ["rail-expanded"] }), inBand), false);
  // An explicit collapse is collapsed everywhere, whatever the band says.
  assert.equal(shell.railVisuallyCollapsed(mkDoc({ rootClasses: ["rail-collapsed"] }), wide), true);
  // A window without matchMedia (the node harness) degrades to the class.
  assert.equal(shell.railVisuallyCollapsed(mkDoc({}), null), false);
});

test("syncCollapseButton states the VISUAL state and writes nothing", () => {
  const shell = loadShell();
  const button = mkEl({ "aria-expanded": "true" });
  const doc = mkDoc({ byId: { "rail-collapse": button }, rootClasses: ["rail-expanded"] });

  // In the default band an undecided rail reads collapsed: the button must offer
  // EXPAND — without adding rail-collapsed to <html> (the classless default has
  // to stay classless; the browser owns that state, not the document).
  shell.syncCollapseButton(doc, true);
  assert.equal(button.attr("aria-expanded"), "false");
  assert.equal(button.attr("title"), "Expand menu");
  assert.equal(doc.rootHas(shell.COLLAPSED_CLASS), false);
});
// ---------------------------------------------------------------------------
// #554 — two named drawers under one discipline, the shell's `inert`, focus
// containment, and the resource browser's Hide (record §3 rules 6–7, §4 "Phone").
// ---------------------------------------------------------------------------

/** The shell's children as `inert` sees them: id, class and attributes. */
function mkShellChild(id, className = "") {
  const el = mkEl({});
  el.id = id;
  el.classList = { contains: (c) => className.split(" ").includes(c) };
  return el;
}

function mkDrawerDoc({ rootClasses = [], workspace = "acme", section = "/pipelines" } = {}) {
  const rail = mkShellChild("app-rail", "app-rail");
  const browser = mkShellChild("app-browser", "app-browser");
  const backdrop = mkShellChild("", "app-rail-backdrop");
  const topbar = mkShellChild("", "app-topbar");
  const main = mkShellChild("app-main");
  const railOpener = mkEl({ "aria-expanded": "false" });
  const browserOpener = mkEl({ "aria-expanded": "false" });
  const browserHide = mkEl({});
  const search = mkEl({});
  const firstLink = mkEl({ "data-nav-section": section, href: "/overview" + section });
  const events = [];
  const doc = mkDoc({
    rootClasses,
    byId: { "app-rail": rail, "app-browser": browser, "rail-open": railOpener, "browser-open": browserOpener, "browser-hide": browserHide },
    byQuery: {
      ".app-shell": { children: [rail, browser, backdrop, topbar, main] },
      ".app-nav-link": firstLink,
      '#app-browser [data-browser-family="pipelines"]': browser,
      "#app-browser .app-browser-tree:not([hidden]) input": search,
    },
  });
  doc.documentElement.setAttribute("data-dp-workspace", workspace);
  doc.dispatchEvent = (event) => events.push(event);
  return { doc, rail, browser, backdrop, topbar, main, railOpener, browserOpener, browserHide, search, firstLink, events };
}

/** Drive every real body click listener; count entry into the drawer handler even at the base. */
function familyClick({ section = "/pipelines", win = desktop, hidden = true, modifiers = {} } = {}) {
  const page = mkDrawerDoc({ rootClasses: hidden ? ["browser-hidden"] : [], section });
  const stored = new Map([["dp-browser-hidden:acme", "1"]]);
  const listeners = [];
  let entries = 0;
  page.firstLink.closest = (selector) => {
    if (selector === "#app-rail .app-nav-link[data-nav-section]") {
      return page.firstLink;
    }
    return null;
  };
  page.doc.body = { addEventListener(type, fn) {
    if (type === "click") listeners.push((evt) => {
      if (fn.toString().includes("revealBrowser(doc")) entries += 1;
      fn(evt);
    });
  } };
  page.doc.addEventListener = () => {};
  const previous = { window: globalThis.window, document: globalThis.document };
  globalThis.window = {
    ...win, location: { pathname: "/pipelines" }, addEventListener() {},
    localStorage: { setItem: (k, v) => stored.set(k, v), removeItem: (k) => stored.delete(k) },
  };
  globalThis.document = page.doc;
  try {
    const shell = loadShell();
    shell.init();
    page.events.length = 0;
    listeners.forEach((fn) => fn({ target: page.firstLink, button: 0, ...modifiers }));
    assert.equal(entries, 1, "the real drawer listener saw this nav click exactly once");
    return { ...page, stored, shell };
  } finally {
    globalThis.window = previous.window;
    globalThis.document = previous.document;
  }
}

test("a desktop family menu click clears Hide without focusing search", () => {
  const page = familyClick();
  assert.equal(page.shell.browserHidden(page.doc), false);
  assert.equal(page.stored.size, 0);
  assert.equal(page.browserOpener.attr("aria-expanded"), "true");
  assert.equal(page.search.focused, false);
  assert.equal(page.events.at(-1).type, page.shell.BROWSER_VISIBILITY_EVENT);
});

test("a non-family menu click preserves Hide and its saved preference", () => {
  const page = familyClick({ section: "/datasources" });
  assert.equal(page.shell.browserHidden(page.doc), true);
  assert.equal(page.stored.get("dp-browser-hidden:acme"), "1");
  assert.equal(page.events.length, 0);
});

test("a phone family click opens no browser drawer and preserves storage", () => {
  for (const hidden of [false, true]) {
    const page = familyClick({ win: phone, hidden });
    assert.equal(page.shell.browserOpen(page.doc), false);
    assert.equal(page.shell.browserHidden(page.doc), hidden);
    assert.equal(page.stored.get("dp-browser-hidden:acme"), "1");
    assert.equal(page.events.length, 0);
  }
});

test("modified and non-primary family clicks preserve Hide", () => {
  for (const modifiers of [{ button: 1 }, { ctrlKey: true }, { metaKey: true }, { shiftKey: true }, { altKey: true }]) {
    const page = familyClick({ modifiers });
    assert.equal(page.shell.browserHidden(page.doc), true);
    assert.equal(page.stored.get("dp-browser-hidden:acme"), "1");
  }
});

const inert = (el) => el.attr("inert") !== undefined;
const phone = { matchMedia: (q) => ({ matches: q.includes("max-width: 760.98px") }) };
const desktop = { matchMedia: () => ({ matches: false }) };

test("opening one drawer closes the other; only the open drawer and the scrim stay interactive", () => {
  const shell = loadShell();
  const page = mkDrawerDoc();

  shell.setRailOpen(page.doc, true);
  assert.equal(shell.openDrawer(page.doc), "rail");
  assert.deepEqual([page.rail, page.browser, page.backdrop, page.topbar, page.main].map(inert), [false, true, false, true, true]);
  assert.equal(page.firstLink.focused, true);

  shell.setBrowserOpen(page.doc, true);
  assert.equal(shell.railOpen(page.doc), false, "one drawer at a time");
  assert.equal(page.railOpener.attr("aria-expanded"), "false");
  assert.equal(page.browserOpener.attr("aria-expanded"), "true");
  assert.deepEqual([page.rail, page.browser, page.backdrop, page.topbar, page.main].map(inert), [true, false, false, true, true]);
  assert.equal(page.search.focused, true, "the browser drawer focuses its search");
  assert.equal(page.events.at(-1).type, shell.BROWSER_VISIBILITY_EVENT);

  // Escape / scrim / navigation: closeDrawers returns focus to THIS drawer's opener.
  assert.equal(shell.closeDrawers(page.doc), "browser");
  assert.equal(shell.openDrawer(page.doc), null);
  assert.equal(page.browserOpener.focused, true);
  assert.equal(page.railOpener.focused, false);
  assert.deepEqual([page.rail, page.browser, page.backdrop, page.topbar, page.main].map(inert), [false, false, false, false, false]);
  assert.equal(shell.closeDrawers(page.doc), null, "nothing open: a no-op");
});

test("leaving the drawer band releases an open drawer and its inert without moving focus", () => {
  const shell = loadShell();
  const page = mkDrawerDoc();
  shell.setBrowserOpen(page.doc, true);
  page.search.focused = false;
  page.events.length = 0;

  assert.equal(shell.releaseDrawers(page.doc), "browser");
  assert.equal(shell.openDrawer(page.doc), null);
  assert.equal(page.browserOpener.attr("aria-expanded"), "false");
  assert.deepEqual([page.rail, page.browser, page.backdrop, page.topbar, page.main].map(inert), [false, false, false, false, false]);
  assert.equal(page.browserOpener.focused, false, "no focus return to a phone opener that is off screen");
  assert.equal(page.events.at(-1).type, shell.BROWSER_VISIBILITY_EVENT);
  assert.equal(shell.releaseDrawers(page.doc), null, "nothing open: a no-op");
});

test("Tab wraps inside the open drawer at both ends and is left alone in between", () => {
  const shell = loadShell();
  const page = mkDrawerDoc({ rootClasses: ["rail-open"] });
  const items = [mkEl({}), mkEl({}), mkEl({})];
  items.forEach((item) => { item.closest = () => null; item.getClientRects = () => [1]; });
  page.rail.querySelectorAll = () => items;
  page.rail.contains = (el) => items.includes(el);
  const key = (shiftKey) => {
    let prevented = false;
    return { key: "Tab", shiftKey, preventDefault: () => { prevented = true; }, get prevented() { return prevented; } };
  };

  page.doc.activeElement = items[2];
  let evt = key(false);
  assert.equal(shell.containDrawerFocus(page.doc, evt), true);
  assert.equal(items[0].focused, true);
  assert.equal(evt.prevented, true);

  page.doc.activeElement = items[0];
  evt = key(true);
  assert.equal(shell.containDrawerFocus(page.doc, evt), true);
  assert.equal(items[2].focused, true);

  page.doc.activeElement = items[1];
  evt = key(false);
  assert.equal(shell.containDrawerFocus(page.doc, evt), false);
  assert.equal(evt.prevented, false);

  // No drawer open: Tab is the page's.
  shell.closeDrawers(page.doc);
  assert.equal(shell.containDrawerFocus(page.doc, key(false)), false);
});

test("Hide records a boolean per workspace, never touches the menu collapse, and Show removes it", () => {
  const shell = loadShell();
  const page = mkDrawerDoc({ rootClasses: ["rail-collapsed"] });
  const stored = new Map();
  const storage = { setItem: (k, v) => stored.set(k, v), removeItem: (k) => stored.delete(k) };

  shell.hideBrowser(page.doc, storage);
  assert.equal(shell.browserHidden(page.doc), true);
  assert.deepEqual([...stored], [["dp-browser-hidden:acme", "1"]]);
  assert.equal(page.browserOpener.attr("aria-expanded"), "false");
  assert.equal(page.browserOpener.focused, true, "focus goes to the folder button that stands in for the browser");
  assert.equal(page.doc.rootHas(shell.COLLAPSED_CLASS), true, "the menu collapse is independent");

  shell.revealBrowser(page.doc, desktop, storage);
  assert.equal(shell.browserHidden(page.doc), false);
  assert.equal(stored.size, 0);
  assert.equal(page.browserOpener.attr("aria-expanded"), "true");
  assert.equal(page.search.focused, true);
  assert.equal(page.doc.rootHas(shell.COLLAPSED_CLASS), true);
  assert.equal(page.doc.rootHas(shell.EXPANDED_CLASS), false, "a reveal never expands the menu (one writer)");
});

test("a storage that throws still hides this page", () => {
  const shell = loadShell();
  const page = mkDrawerDoc();
  shell.setBrowserHidden(page.doc, true, { setItem() { throw new Error("denied"); } });
  assert.equal(shell.browserHidden(page.doc), true);
});

test("on a phone, Browse opens the drawer and Hide closes it — neither records a preference", () => {
  const shell = loadShell();
  const page = mkDrawerDoc();
  const stored = new Map();
  const storage = { setItem: (k, v) => stored.set(k, v), removeItem: (k) => stored.delete(k) };

  shell.revealBrowser(page.doc, phone, storage);
  assert.equal(shell.browserOpen(page.doc), true);
  shell.hideBrowser(page.doc, storage);
  assert.equal(shell.browserOpen(page.doc), false);
  assert.equal(shell.browserHidden(page.doc), false);
  assert.equal(stored.size, 0);
  assert.equal(page.browserOpener.focused, true);
});

test("the named tooltip shows only for a compact desktop menu, with the link's label", () => {
  const shell = loadShell();
  const tip = mkEl({ hidden: true });
  const props = {};
  tip.style = { setProperty: (k, v) => { props[k] = v; } };
  const link = mkEl({ "data-nav-label": "Visualizations" });
  link.getBoundingClientRect = () => ({ top: 100, height: 40 });

  const compact = mkDoc({ byId: { "app-nav-tip": tip }, rootClasses: ["rail-collapsed"] });
  assert.equal(shell.showNavTip(compact, desktop, link), true);
  assert.equal(tip.hidden, false);
  assert.equal(tip.textContent, "Visualizations");
  assert.equal(props["--app-nav-tip-y"], "120px");
  shell.hideNavTip(compact);
  assert.equal(tip.hidden, true);

  const expanded = mkDoc({ byId: { "app-nav-tip": tip }, rootClasses: [] });
  assert.equal(shell.showNavTip(expanded, desktop, link), false);
  assert.equal(shell.showNavTip(compact, phone, link), false, "the phone drawer shows its labels");
  assert.equal(tip.hidden, true);
});


// ---------------------------------------------------------------------------
// 161 — the search palette (#155). The pure halves: open/close state, the
// combobox's active row (reserved document-unique id; focus never leaves the
// input), the visible-copy pick for the ⌘K chord, and the reset/close sweeps.
// The fetch discipline (blank query never fires) lives in init()'s
// htmx:configRequest listener — wiring, not state — so it is falsified at the
// browser arm, not here.
// ---------------------------------------------------------------------------

/** An element double with just what the palette functions touch. */
function mkRow() {
  const classes = new Set();
  const attrs = {};
  return {
    // `id` reads and writes the SAME storage removeAttribute clears — the one
    // attribute-value split a real DOM does not have.
    get id() {
      return attrs.id ?? null;
    },
    set id(v) {
      attrs.id = v;
    },
    classes,
    attrs,
    classList: {
      add: (c) => classes.add(c),
      remove: (c) => classes.delete(c),
      contains: (c) => classes.has(c),
      toggle: (c, on) => (on ? classes.add(c) : classes.delete(c)),
    },
    getAttribute: (k) => (k in attrs ? attrs[k] : null),
    setAttribute: (k, v) => { attrs[k] = v; },
    removeAttribute: (k) => { delete attrs[k]; },
    attr: (k) => (k in attrs ? attrs[k] : null),
  };
}

/** A search root: input + palette(+options) + results + hint, dispatched by selector. */
function mkSearchRoot(visible = true, optionCount = 0) {
  const bySel = {
    "[data-search-input]": mkRow(),
    "[data-search-palette]": mkRow(),
    "[data-search-results]": mkRow(),
    "[data-search-hint]": mkRow(),
  };
  const input = bySel["[data-search-input]"];
  input.offsetParent = visible ? {} : null;
  const palette = bySel["[data-search-palette]"];
  palette.hidden = true;
  palette.options = [];
  for (let i = 0; i < optionCount; i++) palette.options.push(mkRow());
  // Faithful to the real lookup: the active row is found BY its reserved id.
  palette.querySelector = (sel) => palette.options.find((o) => "#" + o.id === sel) ?? null;
  palette.querySelectorAll = (sel) => (sel === '[role="option"]' ? palette.options : []);
  const results = bySel["[data-search-results]"];
  results.textContent = "";
  const hint = bySel["[data-search-hint]"];
  hint.hidden = false;
  const root = {
    querySelector: (sel) => bySel[sel] ?? null,
  };
  return { root, input, palette, results, hint };
}

test("setSearchOpen toggles hidden, the class and aria-expanded, and closing clears the active row", () => {
  const shell = loadShell();
  const { root, input, palette } = mkSearchRoot(true, 2);

  assert.equal(shell.setSearchOpen(root, true), true);
  assert.equal(palette.hidden, false);
  assert.equal(palette.classList.contains(shell.SEARCH_OPEN_CLASS), true);
  assert.equal(input.attr("aria-expanded"), "true");

  // An active row is the reserved id's owner; closing must release it, or a reopened
  // palette would greet a new query with Enter aimed at a stale row.
  shell.setSearchActive(root, palette.options[1]);
  assert.equal(palette.options[1].id, shell.SEARCH_ACTIVE_ID);
  assert.equal(input.attr("aria-activedescendant"), shell.SEARCH_ACTIVE_ID);

  assert.equal(shell.setSearchOpen(root, false), true);
  assert.equal(palette.hidden, true);
  assert.equal(input.attr("aria-expanded"), "false");
  assert.equal(palette.options[1].id, null);
  assert.equal(input.attr("aria-activedescendant"), null);
  assert.equal(shell.searchOpen(root), false);
});

test("moveSearchActive walks the rows with wrap and never leaves an id behind", () => {
  const shell = loadShell();
  const { root, palette } = mkSearchRoot(true, 3);
  const rows = palette.options;

  shell.moveSearchActive(root, 1);
  assert.equal(rows[0].classList.contains("is-active"), true);
  assert.equal(rows[0].attr("aria-selected"), "true");

  shell.moveSearchActive(root, 1);
  assert.equal(rows[0].classList.contains("is-active"), false);
  assert.equal(rows[1].classList.contains("is-active"), true);

  // Wrap forward: last → first. The reserved id moves with the active row.
  shell.moveSearchActive(root, 1);
  shell.moveSearchActive(root, 1);
  assert.equal(rows[0].classList.contains("is-active"), true);
  assert.equal(rows[2].id, null);
  assert.equal(rows[0].id, shell.SEARCH_ACTIVE_ID);

  // Wrap back: first → last.
  shell.moveSearchActive(root, -1);
  assert.equal(rows[0].classList.contains("is-active"), false);
  assert.equal(rows[2].classList.contains("is-active"), true);
});

test("visibleSearchRoot picks the copy that is displayed, or none", () => {
  const shell = loadShell();
  const topbar = mkSearchRoot(true, 0);
  const drawer = mkSearchRoot(false, 0);
  const doc = { querySelectorAll: (sel) => (sel === "[data-search-root]" ? [topbar.root, drawer.root] : []) };

  assert.equal(shell.visibleSearchRoot(doc), topbar.root);

  const bothHidden = mkSearchRoot(false, 0);
  const doc2 = { querySelectorAll: (sel) => (sel === "[data-search-root]" ? [bothHidden.root] : []) };
  assert.equal(shell.visibleSearchRoot(doc2), null);
});

test("resetSearchResults empties the answer and restores the hint", () => {
  const shell = loadShell();
  const { root, results, hint } = mkSearchRoot(true, 0);
  results.textContent = "stale rows";

  shell.resetSearchResults(root);
  assert.equal(results.textContent, "");
  assert.equal(hint.hidden, false);
});

test("closeAllSearchPalettes closes every open copy at once", () => {
  const shell = loadShell();
  const a = mkSearchRoot(true, 0);
  const b = mkSearchRoot(true, 0);
  shell.setSearchOpen(a.root, true);
  shell.setSearchOpen(b.root, true);
  const doc = { querySelectorAll: (sel) => (sel === "[data-search-root]" ? [a.root, b.root] : []) };

  shell.closeAllSearchPalettes(doc);
  assert.equal(shell.searchOpen(a.root), false);
  assert.equal(shell.searchOpen(b.root), false);
});

// #159 — the 768–1099 band's entry point. One class on the bar reveals the topbar copy
// (no third copy of the control); the close paths dismantle palette + class together and
// hand focus back to the entry button. Pure halves here; the media rule and the wiring
// are falsified at the browser arms (MobileShellBrowserTest's band case).
// ---------------------------------------------------------------------------

/** A doc double with the bar, the topbar search root and the entry button. */
function mkBandDoc({ buttonDisplayed = true } = {}) {
  const barClasses = new Set();
  const bar = {
    classList: {
      toggle: (c, on) => (on ? barClasses.add(c) : barClasses.delete(c)),
      contains: (c) => barClasses.has(c),
    },
  };
  const topbar = mkSearchRoot(true, 0);
  const button = { offsetParent: buttonDisplayed ? {} : null, focused: false };
  button.focus = () => {
    button.focused = true;
  };
  return {
    barClasses,
    topbar,
    button,
    querySelector: (sel) =>
      sel === ".app-topbar" ? bar : sel === ".app-topbar [data-search-root]" ? topbar.root : null,
    getElementById: (id) => (id === "app-search-band" ? button : null),
  };
}

test("setSearchBandOpen toggles the band class on the bar, and reads back", () => {
  const shell = loadShell();
  const doc = mkBandDoc();

  assert.equal(shell.searchBandOpen(doc), false);
  assert.equal(shell.setSearchBandOpen(doc, true), true);
  assert.equal(shell.searchBandOpen(doc), true);
  assert.equal(doc.barClasses.has(shell.BAND_OPEN_CLASS), true);

  shell.setSearchBandOpen(doc, false);
  assert.equal(shell.searchBandOpen(doc), false);
  assert.equal(doc.barClasses.has(shell.BAND_OPEN_CLASS), false);

  // No bar (the anonymous shell): the class write is refused, not thrown.
  assert.equal(shell.setSearchBandOpen({ querySelector: () => null }, true), false);
});

test("searchBandActive is true only while the bar is open AND the topbar palette is showing", () => {
  const shell = loadShell();
  const doc = mkBandDoc();

  // Class on but palette closed: not active — nothing the close paths must dismantle.
  shell.setSearchBandOpen(doc, true);
  assert.equal(shell.searchBandActive(doc), false);

  shell.setSearchOpen(doc.topbar.root, true);
  assert.equal(shell.searchBandActive(doc), true);

  shell.setSearchBandOpen(doc, false);
  shell.setSearchOpen(doc.topbar.root, true);
  assert.equal(shell.searchBandActive(doc), false);
});

test("closeSearchBand closes the topbar palette, stands the bar down, and focuses the button", () => {
  const shell = loadShell();
  const doc = mkBandDoc();
  shell.setSearchBandOpen(doc, true);
  shell.setSearchOpen(doc.topbar.root, true);
  shell.setSearchActive(doc.topbar.root, null);

  shell.closeSearchBand(doc);

  assert.equal(shell.searchOpen(doc.topbar.root), false);
  assert.equal(shell.searchBandOpen(doc), false);
  assert.equal(doc.button.focused, true);
});

// #364 — the history SHAPE tell names the <main> start tag, never the attribute literal.
// The old test was `content.indexOf('id="app-main"')`: innerHTML serialisation escapes
// `<`, `>` and `&` in a text node but NOT the double quote, so user text carrying the
// literal made a main-shaped entry look body-shaped (one needless reload per Back/Forward).
test("historyEntryIsBodyShaped: text that carries the id literal is NOT body-shaped (#364)", () => {
  const shell = loadShell();
  assert.equal(
    shell.historyEntryIsBodyShaped('<div class="pe-root"><p>Quarterly roll-up id="app-main"</p></div>'),
    false,
  );
  // `<` in a text node arrives escaped, so text cannot forge the start tag either.
  assert.equal(
    shell.historyEntryIsBodyShaped('<p>&lt;main id="app-main"&gt; is what the author typed</p>'),
    false,
  );
});

test("historyEntryIsBodyShaped: the pre-#358 body shape is body-shaped", () => {
  const shell = loadShell();
  assert.equal(
    shell.historyEntryIsBodyShaped('<div>footer</div><main id="app-main"><p>workspace</p></main>'),
    true,
  );
  assert.equal(shell.historyEntryIsBodyShaped('<main id="app-main">'), true);
  assert.equal(shell.historyEntryIsBodyShaped('<main id="app-main"/>'), true);
});

test("historyEntryIsBodyShaped: attribute order is tolerated", () => {
  const shell = loadShell();
  assert.equal(
    shell.historyEntryIsBodyShaped('<main class="app-container" id="app-main" hx-boost="true"><p>x</p></main>'),
    true,
  );
  assert.equal(
    shell.historyEntryIsBodyShaped('<MAIN\n  class="x"\n  id="app-main">'),
    true,
    "the tag name is matched case-insensitively and attributes may span lines",
  );
});

test("historyEntryIsBodyShaped: it is the <main> ELEMENT with exactly that id, not the id alone", () => {
  const shell = loadShell();
  assert.equal(shell.historyEntryIsBodyShaped('<main id="app-main-2"><p>x</p></main>'), false, "a longer id");
  assert.equal(shell.historyEntryIsBodyShaped('<main id="xapp-main"><p>x</p></main>'), false, "a longer id, prefixed");
  assert.equal(shell.historyEntryIsBodyShaped('<div id="app-main"><p>x</p></div>'), false, "another element");
  assert.equal(shell.historyEntryIsBodyShaped('<mainx id="app-main">'), false, "another tag name");
  assert.equal(shell.historyEntryIsBodyShaped('<main data-id="app-main">'), false, "another attribute");
  assert.equal(
    shell.historyEntryIsBodyShaped('<main class="x"></main><div id="app-main">'),
    false,
    "the match cannot leave the start tag",
  );
});

test("historyEntryIsBodyShaped: content that is not a string is not body-shaped", () => {
  const shell = loadShell();
  for (const content of [undefined, null, 0, {}, ["<main id=\"app-main\">"]]) {
    assert.equal(shell.historyEntryIsBodyShaped(content), false, String(content));
  }
});

// The pure function above cannot see whether the guard USES it: an IIFE reverted to its
// own substring test would pass every case above. This drives the real init() — the
// one-time purge and the htmx:historyCacheHit veto — over both kinds of entry.
test("the guard purges and vetoes a body-shaped entry and leaves a text-literal one alone (#364)", () => {
  const textLiteral = { url: "/pipelines/a?version=2", content: '<div class="pe-root"><p>note id="app-main"</p></div>' };
  const bodyShaped = { url: "/pipelines/b", content: '<div>stale-footer</div><main id="app-main"><p>stale</p></main>' };
  const plain = { url: "/pipelines", content: '<div id="pipeline-list-wrapper">list</div>' };
  const stored = { "htmx-history-cache": JSON.stringify([textLiteral, bodyShaped, plain]) };
  const listeners = {};
  let reloads = 0;
  globalThis.sessionStorage = {
    getItem: (k) => (k in stored ? stored[k] : null),
    setItem: (k, v) => {
      stored[k] = v;
    },
  };
  globalThis.window = {
    location: { pathname: "/pipelines", reload: () => reloads++ },
    localStorage: { setItem() {} },
    addEventListener: () => {},
  };
  globalThis.document = {
    readyState: "complete",
    body: { addEventListener: (t, fn) => (listeners[t] = fn) },
    addEventListener: () => {},
    documentElement: { classList: { toggle: () => {}, contains: () => false } },
    getElementById: () => null,
    querySelectorAll: () => [],
  };
  try {
    loadShell(); // init() runs at load: the one-time purge
    const kept = JSON.parse(stored["htmx-history-cache"]).map((i) => i.url);
    assert.deepEqual(kept, [textLiteral.url, plain.url], "only the body-shaped entry is purged");

    const hit = (item) => {
      let prevented = false;
      listeners["htmx:historyCacheHit"]({ detail: { item }, preventDefault: () => (prevented = true) });
      return prevented;
    };
    assert.equal(hit(textLiteral), false, "a text-literal entry is a plain cache hit");
    assert.equal(reloads, 0, "…with no reload");
    assert.equal(hit(bodyShaped), true, "a body-shaped entry that still gets hit is vetoed");
    assert.equal(reloads, 1, "…and the restore takes a full fetch");
  } finally {
    delete globalThis.sessionStorage;
    delete globalThis.window;
    delete globalThis.document;
  }
});

// #432 — a catalog's empty-state clear empties the controls its button names in
// data-dp-clear-filters (ID selectors), so the box and the re-fetched list agree.

/** A filter control double: a value, a tag and a focus flag. */
function mkControl(tagName, value) {
  return {
    tagName,
    value,
    focused: false,
    focus() {
      this.focused = true;
    },
  };
}

test("clearFilters empties every named control and focuses the first emptied input (#432)", () => {
  const shell = loadShell();
  const q = mkControl("INPUT", "no_such_source");
  const dialect = mkControl("SELECT", "H2");
  const doc = mkDoc({ byId: { "ds-filter-q": q, "ds-filter-dialect": dialect } });
  const button = mkEl({ "data-dp-clear-filters": "#ds-filter-q, #ds-filter-dialect" });

  const cleared = shell.clearFilters(doc, button);

  assert.deepEqual(cleared, [q, dialect]);
  assert.equal(q.value, "");
  assert.equal(dialect.value, "", "a select resets to its value=\"\" first option");
  assert.equal(q.focused, true, "the box takes focus — the clicked button is about to be swapped away");
  assert.equal(dialect.focused, false);
});

test("clearFilters focuses the first emptied INPUT even when a select is named first (#432)", () => {
  const shell = loadShell();
  const type = mkControl("SELECT", "sql");
  const q = mkControl("INPUT", "zzz");
  const doc = mkDoc({ byId: { "t-type": type, "t-q": q } });

  shell.clearFilters(doc, mkEl({ "data-dp-clear-filters": "#t-type,#t-q" }));

  assert.equal(type.focused, false);
  assert.equal(q.focused, true);
});

test("clearFilters skips a selector that resolves to nothing and one that is not a plain #id (#432)", () => {
  const shell = loadShell();
  const q = mkControl("INPUT", "zzz");
  const decoy = mkControl("INPUT", "kept");
  const doc = mkDoc({ byId: { "template-filter-q": q }, byQuery: { "input[name=q]": decoy } });
  const button = mkEl({ "data-dp-clear-filters": "#gone, input[name=q], , #template-filter-q" });

  const cleared = shell.clearFilters(doc, button);

  assert.deepEqual(cleared, [q], "the missing id and the non-id selector are skipped");
  assert.equal(q.value, "");
  assert.equal(decoy.value, "kept", "only an #id names a control — never a name-based sweep");
});

test("clearFilters is a no-op without the attribute, and never throws (#432)", () => {
  const shell = loadShell();
  const q = mkControl("INPUT", "zzz");
  const doc = mkDoc({ byId: { q } });

  assert.deepEqual(shell.clearFilters(doc, mkEl({})), []);
  assert.deepEqual(shell.clearFilters(doc, mkEl({ "data-dp-clear-filters": "" })), []);
  assert.deepEqual(shell.clearFilters(doc, null), []);
  assert.equal(q.value, "zzz");
  assert.equal(q.focused, false);
});

// The pure function cannot see whether init() wires it: this drives the real body click
// listener with a click inside a clear button and one outside any.
test("init's body click listener clears through the closest [data-dp-clear-filters] (#432)", () => {
  const clicks = [];
  const q = mkControl("INPUT", "zzz");
  const button = mkEl({ "data-dp-clear-filters": "#q" });
  globalThis.sessionStorage = { getItem: () => null, setItem() {} };
  globalThis.window = { location: { pathname: "/templates" }, localStorage: { setItem() {} }, addEventListener: () => {} };
  globalThis.document = {
    readyState: "complete",
    body: { addEventListener: (t, fn) => t === "click" && clicks.push(fn) },
    addEventListener: () => {},
    documentElement: { classList: { toggle: () => {}, contains: () => false } },
    getElementById: (id) => (id === "q" ? q : null),
    querySelector: () => null,
    querySelectorAll: () => [],
  };
  const target = (hit) => ({ closest: (sel) => (sel === "[data-dp-clear-filters]" && hit ? hit : null) });
  try {
    loadShell();
    clicks.forEach((fn) => fn({ target: target(null) }));
    assert.equal(q.value, "zzz", "a click outside any clear button touches nothing");
    clicks.forEach((fn) => fn({ target: target(button) }));
    assert.equal(q.value, "");
    assert.equal(q.focused, true);
  } finally {
    delete globalThis.sessionStorage;
    delete globalThis.window;
    delete globalThis.document;
  }
});

// #660: drive the installed listeners; preserve multiple listeners per event.
function historyMissHarness(run) {
  const bodyListeners = {};
  const windowListeners = {};
  const add = (listeners) => (name, listener) => (listeners[name] ||= []).push(listener);
  globalThis.window = {
    location: { pathname: "/pipelines" },
    localStorage: { setItem() {} },
    addEventListener: add(windowListeners),
  };
  globalThis.document = {
    readyState: "complete",
    body: { addEventListener: add(bodyListeners) },
    addEventListener() {},
    documentElement: { classList: { toggle() {}, contains: () => false } },
    getElementById: () => null,
    querySelectorAll: () => [],
  };
  try {
    const shell = loadShell();
    const fire = (name, detail) => {
      const event = { detail, preventDefault() { assert.fail("a history miss must never be vetoed"); } };
      for (const listener of bodyListeners[name] || []) listener(event);
    };
    const pop = (state) => windowListeners.popstate.forEach((listener) => listener({ state }));
    const xhr = () => ({ aborts: 0, abort() { this.aborts++; } });
    run({ shell, fire, pop, xhr });
  } finally {
    delete globalThis.window;
    delete globalThis.document;
  }
}

test("history miss is aborted once on a cache hit", () => historyMissHarness(({ shell, fire, xhr }) => {
  const request = xhr();
  fire("htmx:historyCacheMiss", { xhr: request, path: "/pipelines" });
  assert.equal(shell.pendingHistoryMiss(), "/pipelines");
  fire("htmx:historyCacheHit", {});
  fire("htmx:historyCacheHit", {});
  assert.equal(request.aborts, 1);
  assert.equal(shell.pendingHistoryMiss(), null);
}));

test("history miss load clears without aborting the completed xhr", () => historyMissHarness(({ shell, fire, xhr }) => {
  const request = xhr();
  fire("htmx:historyCacheMiss", { xhr: request, path: "/pipelines" });
  fire("htmx:historyCacheMissLoad", { xhr: request });
  fire("htmx:historyCacheHit", {});
  assert.equal(request.aborts, 0);
  assert.equal(shell.pendingHistoryMiss(), null);
}));

test("a newer history miss aborts the first and ignores its late terminal events", () => historyMissHarness(({ shell, fire, xhr }) => {
  const first = xhr();
  const second = xhr();
  fire("htmx:historyCacheMiss", { xhr: first, path: "/pipelines" });
  fire("htmx:historyCacheMiss", { xhr: second, path: "/templates" });
  assert.equal(first.aborts, 1);
  for (const name of ["htmx:historyCacheMissLoad", "htmx:historyCacheMissLoadError"]) fire(name, { xhr: first });
  assert.equal(shell.pendingHistoryMiss(), "/templates");
  assert.equal(second.aborts, 0);
  fire("htmx:historyCacheMissLoadError", { xhr: second });
  assert.equal(shell.pendingHistoryMiss(), null);
  assert.equal(second.aborts, 0);
}));

test("only a boosted beforeRequest aborts a history miss", () => historyMissHarness(({ shell, fire, xhr }) => {
  const request = xhr();
  fire("htmx:historyCacheMiss", { xhr: request, path: "/pipelines" });
  fire("htmx:beforeRequest", { boosted: false });
  assert.equal(request.aborts, 0);
  assert.equal(shell.pendingHistoryMiss(), "/pipelines");
  fire("htmx:beforeRequest", { boosted: true });
  assert.equal(request.aborts, 1);
  assert.equal(shell.pendingHistoryMiss(), null);
}));

test("foreign popstate aborts a history miss while htmx popstate defers to its restore event", () => historyMissHarness(({ shell, fire, pop, xhr }) => {
  for (const state of [null, { workspace: true }]) {
    const request = xhr();
    fire("htmx:historyCacheMiss", { xhr: request, path: "/pipelines" });
    pop({ htmx: true });
    assert.equal(request.aborts, 0);
    pop(state);
    assert.equal(request.aborts, 1);
    assert.equal(shell.pendingHistoryMiss(), null);
  }
}));

test("a throwing history-miss abort still clears the pending request", () => historyMissHarness(({ shell, fire }) => {
  const request = { abort() { throw new Error("discarded xhr"); } };
  fire("htmx:historyCacheMiss", { xhr: request, path: "/pipelines" });
  assert.doesNotThrow(() => fire("htmx:historyCacheHit", {}));
  assert.equal(shell.pendingHistoryMiss(), null);
}));
