/*
 * 076 §B — the app shell under hx-boost (ui-screens.md §3.x).
 *
 * layouts/default.html puts hx-boost="true" on the <nav> and on <main
 * id="app-main">: a section click (or any in-content navigation) fetches the
 * FULL page — there is no second template variant — and swaps only the main
 * region. The nav, the workspace switcher and the toast stack persist; the URL
 * updates (boosted requests push by default); back/forward work through htmx
 * history. Full navigations remain only for the routes marked hx-boost="false"
 * (/login, /logout, OIDC redirects, the forced-change gate, downloads).
 *
 * This file owns the three client-side halves of that contract:
 *
 * 1. THE SWAP POLICY. hx-target/hx-select/hx-swap are deliberately NOT set on
 *    <main>: htmx inherits them into EVERY child request, which would retarget
 *    the screens' partial swaps (search results, tree levels, dashboard stats)
 *    at #app-main and break them. Instead the policy is applied here, on
 *    htmx:beforeSwap, only to requests htmx flags as boosted: retarget at
 *    #app-main, select only #app-main out of the full response, outerHTML so
 *    the main element itself is replaced, show:window:top so a section change
 *    reads like a navigation. Non-boosted (partial) requests pass through
 *    untouched.
 *
 * 2. THE PROGRESS INDICATOR. A document-per-click used to signal work with a
 *    white flash; a swap must not flash, so something else has to say
 *    "loading". 085 §D widened the 076 rule — boosted requests only — to EVERY
 *    htmx request (owner: "we need some kind of an indicator"): one 2px bar
 *    under the nav, driven by an in-flight COUNT (show on 0→1, hide on →0) so
 *    a tree expand and a detail load running together cannot hide it early.
 *    The counting pair is htmx:beforeRequest / htmx:afterRequest — afterRequest
 *    is the ONE terminal event htmx 2.0.10 fires on every outcome (success,
 *    error status, network error, abort, timeout all pass through it; the
 *    obvious afterSettle never fires for an aborted or unsent request, and
 *    responseError/sendError/sendAbort/timeout all arrive AFTER afterRequest),
 *    so it is the only decrement point that can never strand the bar on.
 *    Nothing in this tree cancels beforeRequest, so the two always pair.
 *
 * 3. THE ACTIVE-SECTION STATE. The nav highlight is server-computed
 *    (currentPath) for the first paint; after a boosted swap the nav is NOT
 *    re-rendered, so this mirrors the same rule client-side off
 *    window.location.pathname — every section matches at a segment boundary
 *    on the link's data-nav-section.
 *
 * 079 §A/§B added the SHELL CHROME's client half. The rail and the top bar live
 * OUTSIDE #app-main, so a boosted swap never re-renders them — everything the
 * server computed for the first paint has to be kept true here afterwards:
 *
 * 4. THE BREADCRUMB. Re-derived from the rail's own active link (which carries
 *    data-nav-group / data-nav-label), so the highlighted section and the crumb
 *    cannot disagree. `AppNav.crumbFor` produced the same pair server-side and
 *    `ShellRenderTest` asserts the table and the markup agree.
 *
 * 5. THE RAIL'S COLLAPSED STATE. A class on <html>, because the layout's one
 *    inline script must set it before <body> exists (otherwise the rail paints
 *    at 232px and snaps to 60px on every navigation). This file toggles the
 *    same class on the same element and persists it to localStorage.
 *
 * 6. THE THEME. The mode toggle, the Appearance segment and the palette
 *    swatches are all plain htmx PATCHes of the ONE preference
 *    (users.theme_preference — the design system ships one stylesheet per look,
 *    so light/dark/auto and the six palettes are nine values of one field). The
 *    response is an out-of-band swap of #theme-link plus a toast, and nothing
 *    in it describes the new state, so this reads the swapped href BACK and
 *    brings the icon, the segment, the swatches and <html data-theme> in line.
 *    Reading the href rather than the value we asked for is what makes a
 *    REFUSED write leave the controls exactly where they were.
 *
 * 7. THE AVATAR MENU. Open on click, close on Escape / outside click, arrow
 *    keys move within it (focus only — its buttons are htmx triggers and must
 *    never be activated by a keyboard move), aria-expanded on the trigger.
 *
 * 085 §D added the rest of the every-request signal (§D owns the bar's count;
 * these are its two companions):
 *
 * 8. THE BUSY ORIGINATING CONTROL. The requesting element carries .app-busy
 *    for the flight — set HERE, not read off htmx's .htmx-request, because
 *    htmx 2.0.10 applies that class to the hx-indicator TARGET instead when
 *    the element carries hx-indicator (the tree leaves do), leaving the
 *    control itself unmarked exactly where the affordance is wanted. A
 *    <button> additionally gets aria-disabled="true" — the attribute, NOT the
 *    disabled property: htmx already guards re-triggering, and a
 *    really-disabled button loses focus mid-flight. <summary> and <input> get
 *    the class only (the chevron spin keys off it): a folder's summary must
 *    stay operable while its level loads (collapse / re-expand mid-fetch is
 *    pinned behaviour — ExplorerStressBrowserTest's hammer), and a search
 *    input must keep accepting keystrokes.
 *
 * 9. THE DELAYED SKELETON. A request still in flight 150ms after beforeRequest
 *    marks its swap target aria-busy="true" and appends ONE .app-target-skeleton
 *    row; a faster request never shows either (no flash on fast swaps). Timers
 *    and skeletons are paired PER TARGET — concurrent requests into different
 *    panes are normal — and the request's afterRequest cancels and removes
 *    everything. The target is resolved ONCE, by swapTargetFor, at both ends:
 *    a boosted navigation's htmx target is <body> until beforeSwap retargets
 *    it, and a skeleton appended to body stands OUTSIDE the 100dvh shell —
 *    the one place on the page that can grow the document. That is how the
 *    owner's dashboard grew a scrollbar (2026-09-13): the row was armed on
 *    body during a slow boosted navigation, htmx snapshotted the page for
 *    history WITH the row in it (the snapshot is taken during the swap, before
 *    afterRequest removes the live one), and Back restored the row as static
 *    markup no tracker entry owned. So: the skeleton lands in #app-main for a
 *    boosted request; htmx:beforeHistorySave strips every live skeleton and
 *    busy mark before the snapshot; htmx:historyRestore and pageshow purge any
 *    orphan a cache written before this fix still carries.
 *
 *    287 (#287): the snapshot is MARKUP, so a style a script wrote through the
 *    CSSOM serialises into it as a `style` attribute and comes back on Back as
 *    an inline style the CSP refuses. Scripts that write such styles register a
 *    cleanup on window.__dpHistoryStyleCleanups (an array of fns taking the
 *    history element); the SAME beforeHistorySave listener runs them after the
 *    skeleton strip — one listener, one seam, each script stripping only its
 *    own write set. The cleanups run on the LIVE page, an instant before it is
 *    snapshotted and replaced — htmx clones the history element only after the
 *    event (301 #301) — so the widths a strip removes are re-measured on the
 *    restored copy by the upgrade, and a future partial swap carrying
 *    hx-push-url would lose its live state at the save (none exists today).
 *
 * 103 §A/§B added the FEEDBACK AND ATMOSPHERE layer — measured against
 * algoschool.app (notes T195), which has zero hx-boost and still reads as the
 * more native app because a click there is acknowledged immediately and the new
 * page arrives with motion:
 *
 * 10. THE PENDING NAVIGATION. A boosted link click marks the link `is-pending`
 *     + aria-disabled and its rail group `is-pending-scope` in the SAME frame as
 *     the press — before any request exists, which is the whole point; §D's bar
 *     lives at the top of the window, nowhere near the thing that was pressed.
 *     A status pill ("Loading…", role=status) joins them only after 150ms, the
 *     same no-flash arm as the skeleton. Cleared on htmx:afterSettle, on every
 *     htmx error/abort event (afterSettle never fires for those) and on
 *     `pageshow` (the bfcache restores the DOM with the class still on it and
 *     fires no htmx event at all). A form's pending rides on its SUBMIT BUTTON,
 *     because htmx reports the <form> as the requesting element and §D's
 *     per-element marking therefore never reaches the control that was pressed.
 *
 * 11. THE ENTRANCE. The new #app-main fades and slides 4px up over 150ms. The
 *     class is added on htmx:afterSETTLE — at afterSwap the element is still
 *     wearing `htmx-swapping htmx-added htmx-settling` and htmx replaces it a
 *     frame later, which starts the animation and then cancels it 15ms in
 *     (measured; every class-level assertion stayed green) — and removed on
 *     `animationend` plus a fallback timer, because under
 *     prefers-reduced-motion app.css sets `animation: none` and an animation
 *     that never runs never ends. Which swaps qualify is decided by
 *     applyBoostSwap and carried on a one-shot: htmx's swap events carry the
 *     SWAP's eventInfo, not the response's, and have no `boosted` flag.
 *
 * 110 §A added the PHONE DRAWER, the shell's third state:
 *
 * 12. THE DRAWER. Below 761px (#554's re-cut of 110's 768) the SAME <aside class="app-rail"> becomes an
 *     off-canvas drawer — app.css takes it out of the grid, translates it
 *     off-screen and lights it under `rail-open`, a class on <html> like the
 *     collapse but NEVER persisted: a drawer is closed on every load. Opened by
 *     the topbar's #rail-open (display:none above the breakpoint, so the control
 *     cannot exist where the drawer cannot); closed by #rail-close, Escape, the
 *     scrim, or any BOOSTED navigation — the close hangs off the same one-shot
 *     applyBoostSwap arms for the entrance, so a background partial settling
 *     while the drawer is open cannot slam it shut, and setRailOpen's no-change
 *     early return keeps desktop swaps focus-neutral. Opening moves focus to the
 *     first nav link; closing returns it to the opener. From 761 to 1100px the
 *     rail's default flips to collapsed by pure CSS; the user's explicit choice
 *     travels the same dp-rail key (`rail-expanded` = a stored "0", stamped
 *     pre-paint by rail.js). #554 made the resource browser the SECOND drawer
 *     under the same discipline (DRAWERS below): one open at a time, `inert`
 *     siblings, Tab contained, focus back to its own opener.
 *
 * 161 added the SEARCH PALETTE (#155 — 079 §B's placeholder made real):
 *
 * 13. THE PALETTE. The layout's input fetches /partials/search itself (its own
 *     hx-get, blank queries cancelled here); this file owns open/close (focus,
 *     click, ⌘K/Ctrl+K, Escape, outside click, any boosted navigation), the
 *     combobox keyboard (↑/↓ move the ACTIVE row — focus stays in the input;
 *     Enter clicks it; Esc returns), and the two-copies rule: topbar + drawer
 *     roots are told apart by data-search-* hooks, the active row's id is
 *     reserved and document-unique, and ⌘K drives whichever copy is displayed.
 *     #159: in the 761–1100 band neither is — the layout renders ONE entry
 *     button there (#app-search-band); opening it reveals the topbar copy in
 *     place (one class on the bar — no third copy of the control), and the
 *     chord drives that button, so the band has search by button and by chord.
 *
 * 14. A late history miss never lands (#660): abort its xhr on a newer miss,
 *     cache hit, boosted request or foreign popstate, keeping screen and URL aligned.
 *
 * Testability: the module exports the pure halves for `node --test`
 * (modules/web/src/test/js/shell.test.mjs); init() is idempotent and installs
 * persistent body/document/window listeners once across all swaps.
 */
(function () {
  "use strict";

  var pendingHistoryMiss = null;

  function abortHistoryMiss() {
    var miss = pendingHistoryMiss;
    pendingHistoryMiss = null;
    if (!miss) return;
    try {
      miss.xhr.abort();
    } catch (e) {
      /* An already discarded xhr needs no further cleanup. */
    }
  }

  var MAIN_ID = "app-main";
  var MAIN_SELECTOR = "#app-main";
  var SWAP_SPEC = "outerHTML show:window:top";

  /* The nav's active-section rule — mirrors layouts/default.html's server-side
     currentPath classappend exactly: every section at a segment boundary, and a
     section's overview (#556: /overview/pipelines) belongs to that section. */
  function ownsPath(prefix, path) {
    return path === prefix || path.indexOf(prefix + "/") === 0;
  }

  function isActiveSection(section, path, workspace) {
    if (section === "/pages") {
      var selected = workspace || document.documentElement.dataset.dpWorkspaceId;
      var match = /^\/pages-admin\/([a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12})\/pages(?:\/[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12})?$/.exec(path.split("?")[0]);
      return !!match && match[1] === selected;
    }
    if (!section || !path || path === "/admin/configuration") return false;
    return ownsPath(section, path) || ownsPath("/overview" + section, path);
  }

  function syncNavActive(doc, path) {
    var sub = doc.querySelector && doc.querySelector('[data-nav-sub="configuration"]');
    if (sub) {
      var current = path === "/admin/configuration";
      sub.classList.toggle("active", current);
      if (current) sub.setAttribute("aria-current", "page");
      else sub.removeAttribute("aria-current");
    }
    var links = doc.querySelectorAll(".app-nav-link[data-nav-section]");
    for (var i = 0; i < links.length; i++) {
      var on = isActiveSection(links[i].getAttribute("data-nav-section"), path);
      links[i].classList.toggle("active", on);
      // 079 §A: the highlight is also STATE, not just paint — a screen reader
      // announces aria-current, and the CSS keys off both so the server-rendered
      // first paint and this mirror produce the same rule.
      if (on) links[i].setAttribute("aria-current", "page");
      else links[i].removeAttribute("aria-current");
    }
  }

  /* The boosted-swap policy, applied to htmx:beforeSwap's mutable detail (htmx
     reads back target, selectOverride and swapOverride after the event). Only
     boosted, non-error, actually-swapping requests are touched — an ordinary
     error response behaves exactly as before (toast.js's bridgeErrors owns the
     server-retargeted ones). */
  function applyBoostSwap(detail, main) {
    if (!detail || !detail.boosted || detail.isError || !detail.shouldSwap) return false;
    if (!main) return false;
    detail.target = main;
    detail.selectOverride = MAIN_SELECTOR;
    detail.swapOverride = SWAP_SPEC;
    return true;
  }

  /* The swap target a request will ACTUALLY replace, decided once and used at
     both ends of the flight. htmx hands beforeRequest and afterRequest the same
     detail object, whose `target` for a boosted navigation is <body> — the
     retarget at #app-main happens later, in applyBoostSwap on beforeSwap. A
     skeleton appended to body sits outside the shell and grows the document;
     one appended to main sits in the scroll container it is standing in for. */
  function swapTargetFor(detail, doc) {
    if (!detail) return null;
    if (detail.boosted && doc && doc.getElementById) {
      var main = doc.getElementById(MAIN_ID);
      if (main) return main;
    }
    return detail.target;
  }

  /* #364 — the history SHAPE tell (#358): does a cached history entry hold the OLD
     whole-<body> snapshot rather than the #app-main region? htmx stores no marker
     of which element an entry holds, so the content is the tell: a body-shaped entry
     serialises the layout's own opening tag, `<main id="app-main" …>`, as a CHILD,
     and a main-shaped one is the region's innerHTML, which cannot contain it.

     The test names the ELEMENT — a `<main` start tag carrying id="app-main", the
     attributes in any order — never the bare attribute literal. #358's substring
     test on `id="app-main"` alone was fooled by user text: innerHTML serialisation
     escapes `<`, `>` and `&` in a text node but NOT the double quote, so a pipeline
     description that reads `… id="app-main"` made a main-shaped entry look
     body-shaped (one needless full reload per Back/Forward on that page). Text
     cannot forge the start tag: its `<` arrives as `&lt;`. The raw-text blocks are
     the only places `<` is serialised verbatim (the editor's JSON blobs, whose
     ScriptSafeJson escapes `</` and `<!--` but not a lone `<`); inside one every
     `"` is written `\"` and the JSON grammar never puts `app-main` directly after a
     string's closing quote, so those cannot carry the literal either. A regex, not
     a DOM parse: this runs on every cache hit and the node suite has no DOM. */
  var BODY_SHAPED_OPENING_TAG = /<main\b[^>]*\sid="app-main"(?=[\s>\/])/i;

  function historyEntryIsBodyShaped(content) {
    return typeof content === "string" && BODY_SHAPED_OPENING_TAG.test(content);
  }

  function progressBar(doc) {
    return doc.getElementById("app-progress");
  }

  function showProgress(doc) {
    var bar = progressBar(doc);
    if (bar) bar.classList.add("active");
  }

  function hideProgress(doc) {
    var bar = progressBar(doc);
    if (bar) bar.classList.remove("active");
  }

  /* ------------------------------------------------------------------ 085 §D
     A signal for every server trip. One tracker instance counts the requests
     in flight (the bar shows on 0→1, hides on →0), marks the originating
     <button> aria-disabled for the duration, and arms the delayed skeleton on
     the swap target. Written as a factory over injected timers so
     `node --test` drives it with a fake clock and hand-rolled elements — the
     module's pure-function-over-`doc` contract (shell.test.mjs).

     The end() half is safe to call for a request that never began: the count
     clamps at zero and every per-element cleanup is keyed on state begin()
     recorded, so a stray terminal event can never hide a bar another request
     is still holding open or strip a marker it did not set. */
  var SKELETON_DELAY_MS = 150;
  /* #465 — the prepared navigation (persistent-navigation.mjs) holds a family link's click inside
     htmx:confirm while it fetches and warms the destination; no htmx request is in flight yet, so
     the bar would stay dark and the click look dead. The navigation announces the preparation with
     this pair on <body> (never on the link, which a newer swap may have detached) and the tracker
     counts it like one request: bar only — the link's own busy mark comes with the htmx request,
     which the navigation issues BEFORE it sends the end, so the count never touches zero between. */
  var NAVIGATION_PREPARE_START = "dp:navigation-prepare-start";
  var NAVIGATION_PREPARE_END = "dp:navigation-prepare-end";
  var SKELETON_CLASS = "app-target-skeleton";
  /* Shell-owned, not htmx's .htmx-request: htmx 2.0.10 applies ITS class to
     the hx-indicator target when the element carries hx-indicator
     (addRequestIndicatorClasses), so the requesting control would go unmarked
     exactly where it carries its own spinner — the tree leaves do. One marker
     the shell sets and clears itself works for every element either way. */
  var BUSY_CLASS = "app-busy";

  function createBusyTracker(timers, delayMs) {
    var delay = typeof delayMs === "number" ? delayMs : SKELETON_DELAY_MS;
    var inFlight = 0;
    var busyMarked = []; // elements WE classed — only those get unclassed
    var ariaMarked = []; // buttons WE marked — only those get unmarked
    var targets = []; // { target, count, timer, skeleton } — one entry per swap target

    function targetEntry(target, create) {
      for (var i = 0; i < targets.length; i++) {
        if (targets[i].target === target) return targets[i];
      }
      if (!create) return null;
      var entry = { target: target, count: 0, timer: null, skeleton: null };
      targets.push(entry);
      return entry;
    }

    /* The 150ms arm: a fast request ends before this fires and never pays for
       the skeleton (no flash); a slow one gets aria-busy + ONE skeleton row in
       the pane it is about to replace. */
    function armSkeleton(doc, entry) {
      entry.timer = timers.setTimeout(function () {
        entry.timer = null;
        entry.target.setAttribute("aria-busy", "true");
        var skeleton = doc.createElement("div");
        skeleton.className = "ds-skeleton ds-skeleton-table-row " + SKELETON_CLASS;
        skeleton.setAttribute("aria-hidden", "true");
        entry.target.appendChild(skeleton);
        entry.skeleton = skeleton;
      }, delay);
    }

    function clearEntry(entry) {
      if (entry.timer !== null) {
        timers.clearTimeout(entry.timer);
        entry.timer = null;
      }
      entry.target.removeAttribute("aria-busy");
      if (entry.skeleton) {
        if (entry.skeleton.parentNode) entry.skeleton.parentNode.removeChild(entry.skeleton);
        entry.skeleton = null;
      }
      targets.splice(targets.indexOf(entry), 1);
    }

    function begin(doc, elt, target) {
      inFlight += 1;
      if (inFlight === 1) showProgress(doc);
      if (elt && elt.classList) {
        elt.classList.add(BUSY_CLASS);
        busyMarked.push(elt);
        if (elt.tagName === "BUTTON" && elt.getAttribute("aria-disabled") === null) {
          elt.setAttribute("aria-disabled", "true");
          ariaMarked.push(elt);
        }
      }
      if (target && target.setAttribute) {
        var entry = targetEntry(target, true);
        entry.count += 1;
        if (entry.count === 1) armSkeleton(doc, entry);
      }
    }

    function end(doc, elt, target) {
      inFlight = Math.max(0, inFlight - 1);
      if (inFlight === 0) hideProgress(doc);
      var classedAt = busyMarked.indexOf(elt);
      if (classedAt !== -1) {
        elt.classList.remove(BUSY_CLASS);
        busyMarked.splice(classedAt, 1);
      }
      var markedAt = ariaMarked.indexOf(elt);
      if (markedAt !== -1) {
        elt.removeAttribute("aria-disabled");
        ariaMarked.splice(markedAt, 1);
      }
      var entry = target && target.setAttribute ? targetEntry(target, false) : null;
      if (entry) {
        entry.count -= 1;
        if (entry.count <= 0) clearEntry(entry);
      }
    }

    /* Before htmx snapshots the page for history: every live skeleton and busy
       mark comes off, entries and timers untouched — the request is still in
       flight and its ending still runs, it just finds nothing left to remove. */
    function snapshotClean() {
      for (var i = 0; i < targets.length; i++) {
        var entry = targets[i];
        entry.target.removeAttribute("aria-busy");
        if (entry.skeleton) {
          if (entry.skeleton.parentNode) entry.skeleton.parentNode.removeChild(entry.skeleton);
          entry.skeleton = null;
        }
      }
    }

    /* After a history restore (or a bfcache pageshow): a skeleton or an
       aria-busy no entry owns is a leftover of a snapshot taken before
       snapshotClean existed — caches in the field carry them — and is removed. */
    function purgeOrphans(doc) {
      if (!doc || !doc.querySelectorAll) return 0;
      var owned = [];
      for (var i = 0; i < targets.length; i++) {
        if (targets[i].skeleton) owned.push(targets[i].skeleton);
      }
      var removed = 0;
      var stray = doc.querySelectorAll("." + SKELETON_CLASS);
      for (var j = 0; j < stray.length; j++) {
        if (owned.indexOf(stray[j]) !== -1) continue;
        if (stray[j].parentNode) stray[j].parentNode.removeChild(stray[j]);
        removed += 1;
      }
      var busyEls = doc.querySelectorAll('[aria-busy="true"]');
      for (var k = 0; k < busyEls.length; k++) {
        if (targetEntry(busyEls[k], false)) continue;
        busyEls[k].removeAttribute("aria-busy");
      }
      return removed;
    }

    return {
      begin: begin,
      end: end,
      snapshotClean: snapshotClean,
      purgeOrphans: purgeOrphans,
      inFlight: function () {
        return inFlight;
      },
    };
  }


  /* ------------------------------------------------------------------ 103 §A
     THE CLICK IS ACKNOWLEDGED.

     085 §D's bar answers "is the server working"; it does not answer "did my
     click land". Measured against algoschool.app (notes T195): that app has no
     hx-boost at all — every navigation is a document load — and still reads as
     the more native of the two, because a click there IMMEDIATELY dims the
     clicked link, marks it aria-disabled, and raises a "Loading page…" pill
     after a short delay. Our boosted swap gives the same trip no feedback until
     the 2px bar appears, and the bar is at the top of the window, nowhere near
     the thing the reader just pressed.

     This tracker is that feedback, and it is NAVIGATION-scoped rather than
     request-scoped (the busy tracker above owns the per-request half): one
     navigation is pending at a time, its link carries `is-pending`, its rail
     group carries `is-pending-scope`, and a pill appears only if the swap is
     still not here after 150ms — the same no-flash-on-a-fast-swap arm as the
     skeleton, for the same reason.

     Written as a factory over injected timers, like createBusyTracker, so
     `node --test` drives the whole state machine on a fake clock. */
  var PENDING_DELAY_MS = 150;
  var PENDING_CLASS = "is-pending";
  var PENDING_SCOPE_CLASS = "is-pending-scope";
  var PILL_ID = "app-status-pill";
  var PILL_ON_CLASS = "is-on";

  function statusPill(doc) {
    return doc.getElementById(PILL_ID);
  }

  /* The pill is present-but-`hidden` when off, not merely transparent: an
     aria-live region announces when its content BECOMES rendered, and a region
     that is permanently rendered with unchanging text announces nothing at all.
     `[hidden] { display: none !important }` (app.css) is what makes the
     attribute outrank the design system's display classes. */
  function showStatusPill(doc) {
    var pill = statusPill(doc);
    if (!pill) return false;
    pill.removeAttribute("hidden");
    pill.classList.add(PILL_ON_CLASS);
    return true;
  }

  function hideStatusPill(doc) {
    var pill = statusPill(doc);
    if (!pill) return false;
    pill.classList.remove(PILL_ON_CLASS);
    pill.setAttribute("hidden", "hidden");
    return true;
  }

  /* Is this click a BOOSTED navigation, and what is the group it belongs to?
     Returns the scope element (the rail's <nav>, the breadcrumb, or whatever
     element carries the hx-boost that will handle the click) or null for
     anything that is not a boosted same-document navigation — a fragment link,
     a new-tab link, a download, an element under hx-boost="false".

     Pure over the element's own `closest`, so the state machine is testable
     without a DOM: `closest("[hx-boost]")` is the SAME lookup htmx performs, so
     an element it will not boost cannot be pended here. */
  function boostedNavScope(link) {
    if (!link || !link.getAttribute) return null;
    var href = link.getAttribute("href");
    if (!href || href.charAt(0) === "#") return null;
    if (link.getAttribute("target")) return null;
    if (link.getAttribute("download") !== null) return null;
    if (!link.closest) return null;
    var boost = link.closest("[hx-boost]");
    if (!boost || boost.getAttribute("hx-boost") !== "true") return null;
    return link.closest(".app-nav") || link.closest("#app-crumbs") || boost;
  }

  /* A form submitted through htmx: the control the reader pressed is the submit
     button, not the <form> htmx reports as the requesting element, so the busy
     tracker's per-element marking never reaches it. */
  function submitControl(form) {
    if (!form || !form.querySelector) return null;
    return form.querySelector("button[type='submit'], button:not([type]), input[type='submit']");
  }

  function createPendingTracker(timers, delayMs) {
    var delay = typeof delayMs === "number" ? delayMs : PENDING_DELAY_MS;
    var marked = []; // { el, cls, aria } — only what WE set is ever unset
    var timer = null;

    function mark(el, cls, withAria) {
      if (!el || !el.classList) return false;
      if (el.classList.contains && el.classList.contains(cls)) return false;
      el.classList.add(cls);
      var aria = false;
      if (withAria && el.getAttribute && el.getAttribute("aria-disabled") === null) {
        el.setAttribute("aria-disabled", "true");
        aria = true;
      }
      marked.push({ el: el, cls: cls, aria: aria });
      return true;
    }

    /* The 150ms arm, per NAVIGATION rather than per element: a second pended
       control inside one navigation (a form's button and its scope) must not
       restart or duplicate the timer. */
    function arm(doc) {
      if (timer !== null) return;
      timer = timers.setTimeout(function () {
        timer = null;
        showStatusPill(doc);
      }, delay);
    }

    function begin(doc, elt, scope) {
      if (!mark(elt, PENDING_CLASS, true)) return false;
      if (scope && scope !== elt) mark(scope, PENDING_SCOPE_CLASS, false);
      arm(doc);
      return true;
    }

    function clear(doc) {
      if (timer !== null) {
        timers.clearTimeout(timer);
        timer = null;
      }
      for (var i = 0; i < marked.length; i++) {
        var entry = marked[i];
        entry.el.classList.remove(entry.cls);
        if (entry.aria) entry.el.removeAttribute("aria-disabled");
      }
      marked = [];
      hideStatusPill(doc);
      return true;
    }

    /* #358 — before htmx snapshots the page: the pended control's transient chrome
       (the class, its scope, the aria-disabled WE set) comes off the LIVE page, so
       the snapshot carries no mid-navigation state. The entries stay — the
       navigation's ending still runs and finds nothing left to remove, exactly the
       busy tracker's snapshotClean contract (header note 9: the snapshot carries no
       transient chrome). A snapshot that keeps `is-pending` restores a link that
       looks clicked and answers `aria-disabled` — dead chrome on the restored page. */
    function snapshotClean() {
      for (var i = 0; i < marked.length; i++) {
        var entry = marked[i];
        entry.el.classList.remove(entry.cls);
        if (entry.aria) entry.el.removeAttribute("aria-disabled");
      }
      return true;
    }

    /* After a history restore: a restored element carrying the pending or busy
       chrome is by definition an orphan — the tracker's own entries reference the
       DETACHED previous DOM, so nothing live can be legitimately pended the
       instant a restore lands. (Pre-#358 caches carry this state; new snapshots
       are clean because of snapshotClean above.) `aria-disabled` comes off only
       beside one of the tracker's classes, so a server-rendered disabled control
       is never touched. */
    function purgeOrphans(doc) {
      if (!doc || !doc.querySelectorAll) return 0;
      var removed = 0;
      var stray = doc.querySelectorAll("." + PENDING_CLASS + ", ." + PENDING_SCOPE_CLASS + ", ." + BUSY_CLASS);
      for (var i = 0; i < stray.length; i++) {
        stray[i].classList.remove(PENDING_CLASS);
        stray[i].classList.remove(PENDING_SCOPE_CLASS);
        stray[i].classList.remove(BUSY_CLASS);
        if (stray[i].getAttribute("aria-disabled") === "true") {
          stray[i].removeAttribute("aria-disabled");
        }
        removed += 1;
      }
      return removed;
    }

    return {
      begin: begin,
      clear: clear,
      snapshotClean: snapshotClean,
      purgeOrphans: purgeOrphans,
      pendingCount: function () {
        return marked.length;
      },
      armed: function () {
        return timer !== null;
      },
    };
  }

  /* ------------------------------------------------------------------ 103 §B
     THE SWAP ARRIVES WITH MOTION.

     A boosted swap replaces the whole of #app-main between two frames, which is
     the one thing a document load never does badly: a page load fades in from
     the browser's own paint, a swap simply teleports. The entrance is a 150ms
     fade + 4px slide-up on the NEW #app-main — transform and opacity only, so
     it cannot move a box and cannot cost a layout shift (§B's CLS budget).

     The class comes off on `animationend`, and off ANYWAY after a fallback:
     under `prefers-reduced-motion: reduce` app.css sets `animation: none`, and
     an animation that never runs never ends. The fallback is what keeps the
     class from becoming permanent state on a reduced-motion machine.

     Which swaps get it is decided by applyBoostSwap, not re-derived here:
     htmx's afterSwap detail is the swap's own eventInfo and carries no
     `boosted` flag, so the beforeSwap that RETARGETED the response sets a
     one-shot and afterSwap consumes it. */
  var ENTER_CLASS = "app-enter";
  var ENTER_FALLBACK_MS = 250;

  function markEntrance(timers, el) {
    if (!el || !el.classList) return false;
    el.classList.add(ENTER_CLASS);
    var done = function () {
      el.classList.remove(ENTER_CLASS);
    };
    if (el.addEventListener) el.addEventListener("animationend", done, { once: true });
    timers.setTimeout(done, ENTER_FALLBACK_MS);
    return true;
  }


  /* ------------------------------------------------------------------ 079 §A/§B
     The menu, the resource browser (#554) and the top bar are OUTSIDE #app-main,
     so a boosted swap never re-renders them. Everything below is the client-side
     half of a fact the server computed for the first paint: the highlighted
     section, the breadcrumb, the active theme, the menu's collapsed state and the
     browser's Hide.

     All of it is written as pure functions over a `doc`, so `node --test` can
     drive them against a shimmed DOM (src/test/js/shell.test.mjs) without a
     browser and without htmx.
     ---------------------------------------------------------------------- */

  var RAIL_KEY = "dp-rail";
  var COLLAPSED_CLASS = "rail-collapsed";
  /* 110 §A: the mirror of the opposite choice. From 761 to 1100px (#554's re-cut of
     110's 768/1099 edges) the menu's DEFAULT is compact by a CSS media rule; a user who explicitly expanded it there (a
     stored "0") carries this class so the default cannot re-collapse their choice.
     The layout's inline script stamps it before the first paint; this file toggles
     it only on a REAL user click (storage provided), never on the init sync. */
  var EXPANDED_CLASS = "rail-expanded";
  /* 110 §A: the phone drawer's open state — a class on <html>, like the collapse.
     NEVER persisted: a drawer is closed on every load. #554 adds the second drawer,
     the resource browser's, under the same rule. */
  var RAIL_OPEN_CLASS = "rail-open";
  var BROWSER_OPEN_CLASS = "browser-open";
  /* #554 — the user's Hide of the resource browser: a class on <html>, stamped before
     the first paint by rail.js from `dp-browser-hidden:<workspace>` = "1" (per
     workspace, a boolean only — record §4 "scope persisted presentation choices"). It is
     independent of the menu's collapse in both directions (record §3 rule 7). */
  var BROWSER_HIDDEN_CLASS = "browser-hidden";
  var BROWSER_HIDDEN_KEY = "dp-browser-hidden:";
  /* The event the browser's lifecycle (js/tree/sidebar.mjs) listens for: the browser
     became visible or hidden by a user action, so a family shown for the first time
     mounts then and not before. */
  var BROWSER_VISIBILITY_EVENT = "dp:browser-visibility";
  var THEME_HREF = /\/themes\/([a-z0-9-]+)\.css/;

  /* The rail's collapsed state lives on <html>, because the layout's one inline
     script has to set it before <body> exists (a flash of the wrong rail width
     on every navigation is exactly what the boosted shell exists to avoid).
     This toggles the SAME element and class, so there is one source of truth.

     `storage` doubles as the "this was a real user choice" flag: the init sync
     passes null and must not stamp rail-expanded (the default has to stay free
     to collapse at drawer-adjacent widths); a click passes localStorage and the
     expanded choice is recorded on <html> for the 761–1100 default to honour. */
  function setRailCollapsed(doc, collapsed, storage) {
    var root = doc.documentElement;
    if (!root) return collapsed;
    root.classList.toggle(COLLAPSED_CLASS, collapsed);
    if (storage) root.classList.toggle(EXPANDED_CLASS, !collapsed);
    syncCollapseButton(doc, collapsed);
    try {
      if (storage) storage.setItem(RAIL_KEY, collapsed ? "1" : "0");
    } catch (e) {
      /* Private modes throw on write. A preference that cannot be saved is not a
         reason to refuse to collapse the rail for this page. */
    }
    return collapsed;
  }

  function railCollapsed(doc) {
    return !!(doc.documentElement && doc.documentElement.classList.contains(COLLAPSED_CLASS));
  }

  /* The width band where the rail's DEFAULT is collapsed without any class on
     <html> (110 §A). One string, shared by the state machine and its tests. */
  var DEFAULT_COLLAPSED_QUERY = "(min-width: 761px) and (max-width: 1100.98px)";
  /* The drawer band (record §4: 760px and narrower). One string, as above. */
  var PHONE_QUERY = "(max-width: 760.98px)";

  function phoneWidth(win) {
    if (!win || !win.matchMedia) return false;
    var mq = win.matchMedia(PHONE_QUERY);
    return !!(mq && mq.matches);
  }

  /* What the READER sees, as opposed to what the class says: at 1100px and below the
     CSS default collapses an undecided rail, so the collapse button must offer
     EXPAND there even though `rail-collapsed` is absent — and the init sync must
     stamp aria-expanded accordingly. Pure over the injected window so `node
     --test` can drive both sides of the media query. */
  function railVisuallyCollapsed(doc, win) {
    if (railCollapsed(doc)) return true;
    if (!doc.documentElement.classList.contains(EXPANDED_CLASS) && win && win.matchMedia) {
      var mq = win.matchMedia(DEFAULT_COLLAPSED_QUERY);
      return !!(mq && mq.matches);
    }
    return false;
  }

  /* The button half of the collapse state, split out so the init sync can stamp
     aria-expanded/title from the VISUAL state without writing the class (the
     classless default must stay classless — the browser, not the document, owns
     that state). */
  function syncCollapseButton(doc, collapsed) {
    var button = doc.getElementById("rail-collapse");
    if (button) {
      button.setAttribute("aria-expanded", String(!collapsed));
      button.setAttribute("title", collapsed ? "Expand menu" : "Collapse menu");
    }
  }

  /* ---- 110 §A, #554: the phone drawers ----
     Two named drawers — Navigation (the menu) and Browse resources (the browser) —
     under ONE discipline (record §4 "Phone and constrained layouts"): only one is open
     at a time; Escape, the scrim or a successful navigation closes it; focus moves into
     it on open and back to ITS opener on close; while one is open the rest of the shell
     is `inert` and Tab wraps inside the drawer. Opening one closes the other first. */
  var DRAWERS = {
    rail: { openClass: RAIL_OPEN_CLASS, panelId: "app-rail", openerId: "rail-open" },
    browser: { openClass: BROWSER_OPEN_CLASS, panelId: "app-browser", openerId: "browser-open" },
  };

  function railOpen(doc) {
    return !!(doc.documentElement && doc.documentElement.classList.contains(RAIL_OPEN_CLASS));
  }

  function browserOpen(doc) {
    return !!(doc.documentElement && doc.documentElement.classList.contains(BROWSER_OPEN_CLASS));
  }

  /* The open drawer's name, or null. */
  function openDrawer(doc) {
    if (railOpen(doc)) return "rail";
    if (browserOpen(doc)) return "browser";
    return null;
  }

  function firstRailLink(doc) {
    return doc.querySelector ? doc.querySelector(".app-nav-link") : null;
  }

  /* Where focus lands in an opened drawer: the menu's first destination (110's rule), or
     the visible family's search in the browser — the record's "opens the browser and
     focuses its search" — falling back to its Hide (which closes the drawer) before the
     tree has mounted. */
  function drawerFocusTarget(doc, name) {
    if (name === "rail") return firstRailLink(doc);
    if (!doc.querySelector) return null;
    return doc.querySelector("#app-browser .app-browser-tree:not([hidden]) input") ||
      doc.getElementById("browser-hide");
  }

  /* `inert` on everything in the shell but the open drawer and the scrim (the scrim is
     the dismiss target), cleared when none is open. Attribute, not property: the node
     tests' DOM shim and every browser read the same thing. */
  function syncInert(doc, name) {
    var shell = doc.querySelector ? doc.querySelector(".app-shell") : null;
    if (!shell || !shell.children) return;
    var keep = name ? doc.getElementById(DRAWERS[name].panelId) : null;
    for (var i = 0; i < shell.children.length; i++) {
      var child = shell.children[i];
      var exempt = !name || child === keep || (child.classList && child.classList.contains("app-rail-backdrop"));
      if (exempt) child.removeAttribute("inert");
      else child.setAttribute("inert", "");
    }
  }

  /* Opens or closes one drawer, mirrors aria-expanded onto its opener, and does the
     focus choreography ONLY when the state actually changed: opening puts focus inside
     the drawer, closing returns it to the opener. The no-change early return is what
     makes this safe to call from htmx:afterSettle for every boosted navigation — a
     desktop swap (no drawer open) must not move focus. */
  function setDrawerOpen(doc, name, open) {
    var root = doc.documentElement;
    var drawer = DRAWERS[name];
    if (!root || !drawer) return open;
    var wasOpen = root.classList.contains(drawer.openClass);
    if (open) {
      // One at a time: the other closes without taking focus back to its own opener.
      for (var other in DRAWERS) {
        if (other !== name && root.classList.contains(DRAWERS[other].openClass)) {
          root.classList.toggle(DRAWERS[other].openClass, false);
          var otherOpener = doc.getElementById(DRAWERS[other].openerId);
          if (otherOpener) otherOpener.setAttribute("aria-expanded", "false");
        }
      }
    }
    root.classList.toggle(drawer.openClass, open);
    var opener = doc.getElementById(drawer.openerId);
    if (opener) opener.setAttribute("aria-expanded", String(open));
    syncInert(doc, openDrawer(doc));
    if (open === wasOpen) return open;
    // The browser's family mounts on its first SHOW (sidebar.mjs), so it is told before
    // focus looks for the family's search.
    if (name === "browser") dispatchBrowserVisibility(doc, open);
    var target = open ? drawerFocusTarget(doc, name) : opener;
    if (target && target.focus) target.focus();
    return open;
  }

  function setRailOpen(doc, open) {
    return setDrawerOpen(doc, "rail", open);
  }

  function setBrowserOpen(doc, open) {
    return setDrawerOpen(doc, "browser", open);
  }

  /* Closes whichever drawer is open (Escape, the scrim, a boosted navigation). */
  function closeDrawers(doc) {
    var name = openDrawer(doc);
    if (name) setDrawerOpen(doc, name, false);
    return name;
  }

  /* The viewport left the drawer band (a rotation, a resized window) with a drawer open:
     the drawer state is dropped WITHOUT the focus choreography — the drawer is a desktop
     column again, so focus may stay where it is and the phone opener it would return to
     is not on screen — and `inert` leaves the top bar and main, which would otherwise stay
     unreachable on a desktop that has no scrim to dismiss. Returns the released name. */
  function releaseDrawers(doc) {
    var name = openDrawer(doc);
    if (!name) return null;
    doc.documentElement.classList.toggle(DRAWERS[name].openClass, false);
    var opener = doc.getElementById(DRAWERS[name].openerId);
    if (opener) opener.setAttribute("aria-expanded", "false");
    syncInert(doc, null);
    if (name === "browser") dispatchBrowserVisibility(doc, false);
    return name;
  }

  /* Focus containment: Tab from the drawer's last focusable control wraps to its first,
     Shift+Tab from the first to the last. The siblings are already `inert`, so this only
     has to close the loop at the drawer's two ends. Returns true when it moved focus. */
  var FOCUSABLE = "a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), " +
    "textarea:not([disabled]), [tabindex]:not([tabindex='-1'])";

  function containDrawerFocus(doc, evt) {
    var name = openDrawer(doc);
    if (!name || evt.key !== "Tab") return false;
    var panel = doc.getElementById(DRAWERS[name].panelId);
    if (!panel || !panel.querySelectorAll) return false;
    var all = panel.querySelectorAll(FOCUSABLE);
    var items = [];
    for (var i = 0; i < all.length; i++) {
      if (all[i].closest && all[i].closest("[hidden]")) continue;
      if (all[i].getClientRects && all[i].getClientRects().length === 0) continue;
      items.push(all[i]);
    }
    if (!items.length) return false;
    var first = items[0];
    var last = items[items.length - 1];
    var active = doc.activeElement;
    var inside = panel.contains ? panel.contains(active) : false;
    if (evt.shiftKey && (active === first || !inside)) {
      evt.preventDefault();
      last.focus();
      return true;
    }
    if (!evt.shiftKey && (active === last || !inside)) {
      evt.preventDefault();
      first.focus();
      return true;
    }
    return false;
  }

  /* ---- #554: the resource browser's Hide (desktop) ---- */

  function browserHidden(doc) {
    return !!(doc.documentElement && doc.documentElement.classList.contains(BROWSER_HIDDEN_CLASS));
  }

  /* Hides or shows the browser column, records the choice per workspace when it is a
     real user action (`storage` given, the setRailCollapsed convention), mirrors it onto
     the opener, and tells the browser's lifecycle. A Hide that cannot be saved
     still hides this page. A saved Hide is a per-page choice undone by the next desktop
     family menu click (#578, owner 2026-10-17). Never touches `dp-rail` or the collapse classes. */
  function setBrowserHidden(doc, hidden, storage) {
    var root = doc.documentElement;
    if (!root) return hidden;
    root.classList.toggle(BROWSER_HIDDEN_CLASS, hidden);
    var opener = doc.getElementById("browser-open");
    if (opener) opener.setAttribute("aria-expanded", String(!hidden));
    var workspace = root.getAttribute("data-dp-workspace");
    try {
      if (storage && workspace) {
        if (hidden) storage.setItem(BROWSER_HIDDEN_KEY + workspace, "1");
        else storage.removeItem(BROWSER_HIDDEN_KEY + workspace);
      }
    } catch (e) {
      /* Private modes throw on write; the page still hides. */
    }
    dispatchBrowserVisibility(doc, !hidden);
    return hidden;
  }

  function dispatchBrowserVisibility(doc, visible) {
    if (typeof CustomEvent === "undefined" || !doc.dispatchEvent) return;
    doc.dispatchEvent(new CustomEvent(BROWSER_VISIBILITY_EVENT, { detail: { visible: visible } }));
  }

  /* The top-bar button and the catalogs' Browse folders action: SHOW the browser — on a
     phone by opening its drawer, on a desktop by lifting the user's Hide — then focus its
     search. One entry point, so the two callers cannot drift. */
  function revealBrowser(doc, win, storage) {
    if (phoneWidth(win)) return setBrowserOpen(doc, true);
    if (browserHidden(doc)) setBrowserHidden(doc, false, storage);
    else dispatchBrowserVisibility(doc, true);
    var target = drawerFocusTarget(doc, "browser");
    if (target && target.focus) target.focus();
    return true;
  }

  /* The browser head's Hide: on a phone it closes the drawer (the drawer is not a
     preference); on a desktop it records the Hide and hands focus to the opener
     that now stands in for the browser, so focus is never left on a removed control. */
  function hideBrowser(doc, storage) {
    if (browserOpen(doc)) return setBrowserOpen(doc, false);
    setBrowserHidden(doc, true, storage);
    var opener = doc.getElementById("browser-open");
    if (opener && opener.focus) opener.focus();
    return false;
  }

  /* ---- #554: the compact menu's named tooltip ----
     Shown beside a menu destination that is hovered or keyboard-focused while the menu
     is visually compact (never in the phone drawer, which shows its labels); its text is
     the link's `data-nav-label`. Positioned through ONE custom property on the tip. */
  function showNavTip(doc, win, link) {
    var tip = doc.getElementById("app-nav-tip");
    if (!tip) return false;
    var label = link && link.getAttribute ? link.getAttribute("data-nav-label") : null;
    if (!label || phoneWidth(win) || !railVisuallyCollapsed(doc, win)) {
      tip.hidden = true;
      return false;
    }
    var rect = link.getBoundingClientRect ? link.getBoundingClientRect() : null;
    tip.textContent = label;
    if (rect && tip.style && tip.style.setProperty) {
      tip.style.setProperty("--app-nav-tip-y", Math.round(rect.top + rect.height / 2) + "px");
    }
    tip.hidden = false;
    return true;
  }

  function hideNavTip(doc) {
    var tip = doc.getElementById("app-nav-tip");
    if (tip) tip.hidden = true;
  }

  /* The breadcrumb, re-derived from the rail itself: the active link carries its
     own group and label, and AppNav.crumbFor produced the same pair server-side
     (ShellRenderTest asserts the two agree for every link). Reading the DOM
     rather than shipping a second copy of the table is what keeps them agreeing
     after a swap. Off-rail screens (Settings) have no active link — their
     server-rendered crumb is left alone, since the client has nothing better. */
  function syncCrumbs(doc, path) {
    var crumbs = doc.getElementById("app-crumbs");
    if (!crumbs) return null;
    var links = doc.querySelectorAll(".app-nav-link[data-nav-section]");
    var active = null;
    for (var i = 0; i < links.length; i++) {
      if (isActiveSection(links[i].getAttribute("data-nav-section"), path)) active = links[i];
    }
    var configuration = path === "/admin/configuration";
    if (!active && !configuration) return null;
    var group = configuration ? "Admin" : active.getAttribute("data-nav-group") || "";
    var label = configuration ? "Configuration" : active.getAttribute("data-nav-label") || "";
    var groupEl = crumbs.querySelector(".app-crumb-group");
    var sepEl = crumbs.querySelector(".app-crumb-sep");
    var pageEl = crumbs.querySelector(".app-crumb-page");
    if (groupEl) {
      groupEl.textContent = group;
      groupEl.hidden = !group;
    }
    if (sepEl) sepEl.hidden = !group;
    if (pageEl) {
      pageEl.textContent = label;
      // 110 §A: at 1100px and below the group is hidden and the leaf truncates, so the
      // element carries the full path as its title — the same thing the server
      // rendered at first paint (ShellRenderTest keeps the two tables agreeing).
      pageEl.setAttribute("title", group ? group + " / " + label : label);
    }
    return { group: group, label: label };
  }

  /* "…/themes/dark.css" -> "dark". The theme PATCH answers with an out-of-band
     replacement of #theme-link, so the href is the authoritative statement of
     which theme is now live — reading it back beats trusting what we asked for
     (the request can be refused; the OOB swap is the confirmation). */
  function themeFromHref(href) {
    var match = THEME_HREF.exec(href || "");
    return match ? match[1] : null;
  }

  function activeTheme(doc) {
    var link = doc.getElementById("theme-link");
    return link ? themeFromHref(link.getAttribute("href")) : null;
  }

  /* Everything the top bar shows about the theme, brought in line with the theme
     that is actually loaded: <html data-theme>, the sun/moon pair and what the
     toggle will ask for NEXT, the Appearance segment, the palette swatches, and
     the menu's theme name. No reload — that is the whole point of §B. */
  function applyTheme(doc, theme) {
    if (!theme) return null;
    if (doc.documentElement) doc.documentElement.setAttribute("data-theme", theme);

    var dark = theme === "dark";
    var icons = doc.querySelectorAll("[data-mode-icon]");
    for (var i = 0; i < icons.length; i++) {
      icons[i].hidden = icons[i].getAttribute("data-mode-icon") !== (dark ? "dark" : "light");
    }
    var toggle = doc.getElementById("mode-toggle");
    if (toggle) {
      var next = dark ? "light" : "dark";
      toggle.setAttribute("hx-vals", '{"theme":"' + next + '"}');
      toggle.setAttribute("title", "Switch to " + next);
      toggle.setAttribute("aria-label", "Switch to " + next);
    }
    var modes = doc.querySelectorAll("#app-appearance [data-mode]");
    for (var m = 0; m < modes.length; m++) {
      var on = modes[m].getAttribute("data-mode") === theme;
      modes[m].setAttribute("aria-pressed", String(on));
      modes[m].setAttribute("aria-checked", String(on));
    }
    var swatches = doc.querySelectorAll(".app-swatch[data-swatch]");
    for (var s = 0; s < swatches.length; s++) {
      swatches[s].setAttribute("aria-pressed", String(swatches[s].getAttribute("data-swatch") === theme));
    }
    var name = doc.getElementById("app-theme-name");
    if (name) name.textContent = theme;
    return theme;
  }

  /* ---- 161: the header search palette (#155) ---- */

  /* The palette is the client half of the ⌘K control the layout renders: the input
     fetches /partials/search through htmx as you type (its own hx-get/hx-trigger),
     and everything OPEN/CLOSE/KEYBOARD about the panel lives here, beside the drawer
     and the avatar menu — the other two pieces of shell chrome the boosted swap never
     re-renders.

     The layout renders TWO copies (topbar + phone drawer) distinguished by
     data-search-* hooks, never by id, and this file is written so every function
     below is pure over a root element or a `doc`, for shell.test.mjs.

     Keyboard contract (combobox/listbox pattern, ARIA 1.2): focus STAYS in the input;
     ↑/↓ move an ACTIVE row marked with .is-active + aria-selected, whose id is also
     the input's aria-activedescendant. The active row's id is a RESERVED id assigned
     at activation and removed at deactivation — only one row in the document carries
     it at a time, so the two palette copies never collide and the fragment needs no
     per-row ids. Enter activates the row (a real anchor click, so the navigation is
     the app's own boosted one); Esc closes and returns focus to the input.

     A BLANK query never reaches the server: the htmx:configRequest guard below
     preventDefaults the request, because an empty box must not claim to have matched
     nothing — the palette's hint is the empty state. */

  var SEARCH_ACTIVE_ID = "app-search-active";
  var SEARCH_OPEN_CLASS = "is-open";

  function searchRoots(doc) {
    return doc.querySelectorAll("[data-search-root]");
  }

  function searchPart(root, part) {
    return root ? root.querySelector("[data-search-" + part + "]") : null;
  }

  /* The control a global shortcut should drive: the copy that is actually displayed.
     offsetParent is null exactly when the element (or an ancestor) is display:none —
     the topbar copy below 1101px, the drawer copy above 760px, and — the gap between
     those breakpoints — neither. There (#159) the shortcut drives the band's entry
     button instead, which reveals the topbar copy; the chord does nothing only where
     that button is not displayed either (phone widths, the anonymous shell). */
  function visibleSearchRoot(doc) {
    var roots = searchRoots(doc);
    for (var i = 0; i < roots.length; i++) {
      var input = searchPart(roots[i], "input");
      if (input && input.offsetParent !== null) return roots[i];
    }
    return null;
  }

  function searchOpen(root) {
    var palette = searchPart(root, "palette");
    return !!(palette && !palette.hidden);
  }

  function openSearchRoot(doc) {
    var roots = searchRoots(doc);
    for (var i = 0; i < roots.length; i++) {
      if (searchOpen(roots[i])) return roots[i];
    }
    return null;
  }

  function setSearchOpen(root, open) {
    var palette = searchPart(root, "palette");
    var input = searchPart(root, "input");
    if (!palette || !input) return false;
    var changed = palette.hidden === !!open; // hidden true & opening, or false & closing
    palette.hidden = !open;
    palette.classList.toggle(SEARCH_OPEN_CLASS, open);
    input.setAttribute("aria-expanded", String(open));
    if (!open) setSearchActive(root, null);
    return changed;
  }

  function searchOptions(root) {
    var palette = searchPart(root, "palette");
    return palette ? palette.querySelectorAll('[role="option"]') : [];
  }

  function activeSearchOption(root) {
    var palette = searchPart(root, "palette");
    return palette && palette.querySelector ? palette.querySelector("#" + SEARCH_ACTIVE_ID) : null;
  }

  function setSearchActive(root, option) {
    var palette = searchPart(root, "palette");
    var input = searchPart(root, "input");
    if (!palette || !input) return null;
    var current = activeSearchOption(root);
    if (current) {
      current.removeAttribute("id");
      current.classList.remove("is-active");
      current.setAttribute("aria-selected", "false");
    }
    if (!option) {
      input.removeAttribute("aria-activedescendant");
      return null;
    }
    option.id = SEARCH_ACTIVE_ID;
    option.classList.add("is-active");
    option.setAttribute("aria-selected", "true");
    input.setAttribute("aria-activedescendant", SEARCH_ACTIVE_ID);
    if (option.scrollIntoView) option.scrollIntoView({ block: "nearest" });
    return option;
  }

  /* ↑/↓ with wrap at both ends — the avatar menu's move, minus real focus (focus
     stays in the input so typing continues mid-walk). */
  function moveSearchActive(root, delta) {
    var options = searchOptions(root);
    if (!options.length) return null;
    var current = -1;
    for (var i = 0; i < options.length; i++) {
      if (options[i].classList.contains("is-active")) current = i;
    }
    var next = (current + delta + options.length) % options.length;
    return setSearchActive(root, options[next]);
  }

  /* A fresh answer replaces the last one; a cleared box restores the hint and the
     empty results container, so reopening never shows a stale group under an empty
     input. Pure over the parts, for the tests. */
  function resetSearchResults(root) {
    var results = searchPart(root, "results");
    var hint = searchPart(root, "hint");
    if (results && results.textContent !== undefined) results.textContent = "";
    if (hint) hint.hidden = false;
    setSearchActive(root, null);
  }

  function closeAllSearchPalettes(doc) {
    var roots = searchRoots(doc);
    for (var i = 0; i < roots.length; i++) setSearchOpen(roots[i], false);
  }

  /* ---- #159: the 761–1100 band's entry point ----

     Between the topbar copy's hide (below 1101px) and the drawer copy's (above 760.98px)
     neither palette is displayed, so the band had no search at all and ⌘K had no control
     to drive. The layout renders ONE button there (#app-search-band); OPENING it puts the
     open class on the bar, which reveals the TOPBAR copy in place and stands the button
     down — no third copy of the control: same ids, same fetch, same palette. Pure over a
     `doc`, like every state helper above, for shell.test.mjs. */

  var BAND_OPEN_CLASS = "app-search-band-open";
  var BAND_TOGGLE_ID = "app-search-band";

  function setSearchBandOpen(doc, open) {
    var bar = doc.querySelector(".app-topbar");
    if (!bar) return false;
    bar.classList.toggle(BAND_OPEN_CLASS, open);
    return true;
  }

  function searchBandOpen(doc) {
    var bar = doc.querySelector(".app-topbar");
    return !!(bar && bar.classList.contains(BAND_OPEN_CLASS));
  }

  /* The entry button takes the whole arrangement down again: the palette closes (if it
     was still open) and the bar returns to the button, which receives focus — the
     drawer's return-to-opener rule. */
  function closeSearchBand(doc) {
    var root = doc.querySelector(".app-topbar [data-search-root]");
    if (root) setSearchOpen(root, false);
    setSearchBandOpen(doc, false);
    var button = doc.getElementById(BAND_TOGGLE_ID);
    if (button && button.focus) button.focus();
  }

  /* True when the band's arrangement is what closed paths must dismantle: the bar is
     open AND the topbar root is the one whose palette is showing. */
  function searchBandActive(doc) {
    if (!searchBandOpen(doc)) return false;
    var root = doc.querySelector(".app-topbar [data-search-root]");
    return !!(root && searchOpen(root));
  }

  /* ---- the avatar menu ---- */

  function menuItems(menu) {
    return menu ? menu.querySelectorAll('[role="menuitem"], [role="menuitemradio"]') : [];
  }

  function setMenuOpen(doc, open) {
    var menu = doc.getElementById("app-user-menu");
    var avatar = doc.getElementById("app-avatar");
    if (!menu || !avatar) return false;
    menu.hidden = !open;
    avatar.setAttribute("aria-expanded", String(open));
    return open;
  }

  function menuIsOpen(doc) {
    var menu = doc.getElementById("app-user-menu");
    return !!(menu && !menu.hidden);
  }

  /* The menu's CHOICES: the menuitem links and the Log out button, the three
     menuitemradio mode buttons, and the palette swatches. Choosing any of them
     closes the menu (owner, 2026-09-13: "it does not go away when we select an
     option"). The identity block and the row labels are not choices. */
  var MENU_SELECTION =
    '#app-user-menu [role="menuitem"], #app-user-menu [role="menuitemradio"], #app-user-menu .app-swatch';

  function menuSelection(target) {
    return target && target.closest ? target.closest(MENU_SELECTION) : null;
  }

  /* Arrow keys move within the menu, wrapping at both ends; Home/End jump. The
     menu's own buttons are htmx triggers, so moving focus must never activate
     one — this only calls focus(). */
  function moveMenuFocus(doc, delta) {
    var menu = doc.getElementById("app-user-menu");
    var items = menuItems(menu);
    if (!items.length) return null;
    var current = -1;
    for (var i = 0; i < items.length; i++) {
      if (items[i] === doc.activeElement) current = i;
    }
    var next;
    if (delta === "first") next = 0;
    else if (delta === "last") next = items.length - 1;
    else next = (current + delta + items.length) % items.length;
    if (items[next] && items[next].focus) items[next].focus();
    return items[next];
  }

  /* #432 — a catalog's empty-state clear (Clear search / Clear filters). The button
     lives inside the list it re-fetches; the filter controls live outside it, on the
     page, so nothing re-renders them and a bare re-fetch left the stale query in the
     box. The template names the controls the button resets in
     data-dp-clear-filters — comma-separated ID selectors (config, not code: one
     handler serves every catalog). Each control's value becomes "" (every filter
     select's first option is value=""); a selector that is not a plain #id or
     resolves to nothing is skipped; the first emptied INPUT takes focus, since the
     clicked button is about to be swapped away. Only .value is touched: a
     programmatic value fires neither `input` nor `search`, so the button's own
     request stays the one request per click. Returns the controls it emptied. */
  var CLEAR_FILTER_ID = /^#[A-Za-z][\w-]*$/;

  function clearFilters(doc, button) {
    var spec = button && button.getAttribute ? button.getAttribute("data-dp-clear-filters") : null;
    if (!spec) return [];
    var cleared = [];
    var parts = spec.split(",");
    for (var i = 0; i < parts.length; i++) {
      var sel = parts[i].trim();
      if (!CLEAR_FILTER_ID.test(sel)) continue;
      var control = doc.getElementById(sel.slice(1));
      if (!control) continue;
      control.value = "";
      cleared.push(control);
    }
    for (var j = 0; j < cleared.length; j++) {
      if (cleared[j].tagName === "INPUT") {
        if (cleared[j].focus) cleared[j].focus();
        break;
      }
    }
    return cleared;
  }

  function init() {
    if (typeof document === "undefined" || !document.body) return;
    if (window.__dpShellInit) return; // the layout loads this once; never double-wire
    window.__dpShellInit = true;
    var doc = document;

    /* 103 §B: the boosted swap is decided HERE, so the entrance is armed here
       too — htmx's afterSwap event carries the swap's own info, not the
       response's, and cannot be asked whether the request was boosted. */
    var entranceDue = false;
    doc.body.addEventListener("htmx:beforeSwap", function (evt) {
      if (applyBoostSwap(evt.detail, doc.getElementById(MAIN_ID))) entranceDue = true;
    });
    /* On afterSETTLE, not afterSwap. Measured (ShellFeelBrowserTest's trace): at
       afterSwap the swapped element is still mid-ceremony — `htmx-swapping
       htmx-added htmx-settling` — and htmx's settle step replaces it again a
       frame later, so the entrance started and was CANCELLED 15ms in
       (`animationstart@771 … animationcancel@788`). The reader saw a flicker,
       every assertion about the class still passed, and only the animation
       events said so. Settle is when the element is final. */
    doc.body.addEventListener("htmx:afterSettle", function () {
      if (!entranceDue) return;
      entranceDue = false;
      markEntrance(window, doc.getElementById(MAIN_ID));
      /* 161: a BOOSTED navigation closes the search palette too — Enter on a row (or
         any click on one) navigates through the rail's boost, and the palette the row
         lives in must not hang over the screen it just opened. #159: the band's
         revealed search stands down with it, so the next screen's bar carries the
         entry button again. */
      closeAllSearchPalettes(doc);
      setSearchBandOpen(doc, false);
      /* 110 §A: a BOOSTED navigation closes the drawer — the same one-shot that
         decides the entrance decides the close, so a background partial settling
         while the drawer is open cannot slam it shut. #554: either drawer; the
         no-change early return keeps this a no-op at desktop widths. */
      closeDrawers(doc);
      hideNavTip(doc);
    });

    /* 085 §D — every request shows the bar; the originating button goes busy;
       a slow swap's target gets the delayed skeleton. The pair is
       beforeRequest/afterRequest: afterRequest is htmx 2.0.10's ONE terminal
       event that fires on every outcome — onload (any status), onerror,
       onabort and ontimeout all pass through it, while afterSettle never
       fires for an aborted or non-swapping request (verified against the
       vendored dist: xhr.onabort → afterRequest + sendAbort; xhr.onerror →
       afterRequest + sendError; only the swap path reaches afterSettle). One
       decrement point, so the bar cannot stick on — a stuck-on bar is worse
       than none. */
    var busy = createBusyTracker(window, SKELETON_DELAY_MS);
    doc.body.addEventListener("htmx:beforeRequest", function (evt) {
      if (!evt.detail) return;
      busy.begin(doc, evt.detail.elt, swapTargetFor(evt.detail, doc));
    });
    doc.body.addEventListener("htmx:afterRequest", function (evt) {
      if (!evt.detail) return;
      busy.end(doc, evt.detail.elt, swapTargetFor(evt.detail, doc));
    });
    doc.body.addEventListener(NAVIGATION_PREPARE_START, function () {
      busy.begin(doc, null, null);
    });
    doc.body.addEventListener(NAVIGATION_PREPARE_END, function () {
      busy.end(doc, null, null);
    });
    /* Header note 9: the history snapshot carries no transient chrome, and a
       restored page carries no orphan of one. 287 (#287): it carries no style
       attribute a script wrote either — the registered cleanups (data-table's
       widths and measured variables, the version menu's placement) strip their
       own write set from the LIVE page an instant before htmx snapshots and
       replaces it (the clone happens after the event — 301 #301). */
    doc.body.addEventListener("htmx:beforeHistorySave", function (evt) {
      busy.snapshotClean();
      pending.snapshotClean();
      var cleanups = window.__dpHistoryStyleCleanups;
      if (!cleanups) return;
      var root = evt && evt.detail && evt.detail.historyElt;
      for (var i = 0; i < cleanups.length; i++) {
        if (typeof cleanups[i] === "function") cleanups[i](root);
      }
    });
    doc.body.addEventListener("htmx:historyRestore", function () {
      busy.purgeOrphans(doc);
      pending.purgeOrphans(doc);
    });

    /* #660 — htmx's miss onload swaps without checking the current address.
       Keep only its latest xhr; abort before a superseding navigation can restore.
       Never veto the miss event: htmx sends the request only when it is allowed. */
    doc.body.addEventListener("htmx:historyCacheMiss", function (evt) {
      abortHistoryMiss();
      pendingHistoryMiss = { xhr: evt.detail.xhr, path: evt.detail.path };
    });
    var clearHistoryMiss = function (evt) {
      if (pendingHistoryMiss && evt.detail && evt.detail.xhr === pendingHistoryMiss.xhr) {
        pendingHistoryMiss = null;
      }
    };
    doc.body.addEventListener("htmx:historyCacheMissLoad", clearHistoryMiss);
    doc.body.addEventListener("htmx:historyCacheMissLoadError", clearHistoryMiss);
    doc.body.addEventListener("htmx:historyCacheHit", abortHistoryMiss);
    doc.body.addEventListener("htmx:beforeRequest", function (evt) {
      if (evt.detail && evt.detail.boosted) abortHistoryMiss();
    });
    window.addEventListener("popstate", function (evt) {
      if (!evt.state || !evt.state.htmx) abortHistoryMiss();
    });

    /* #358 — the history SHAPE guard (the named history-scoping hook this file owns).
       The layout's `hx-history-elt` on #app-main scopes the cache to the workspace
       region from now on, but a session that straddles the change still holds entries
       saved by the previous build: they snapshot the whole <body>, footer scripts and
       all, and htmx stores no marker of WHICH element an entry holds. The one honest
       tell is the content itself — a body-shaped entry serialises the `<main
       id="app-main">` OPENING TAG as a CHILD; a main-shaped one cannot contain it
       (#364: historyEntryIsBodyShaped matches that tag, never the attribute literal,
       which user text may carry). Two defences, one rule:

         - at shell init, a ONE-TIME purge drops every body-shaped entry from
           sessionStorage (self-healing without a navigation);
         - a body-shaped entry that still gets HIT at restore time (seeded into the
           session between the purge and the restore, or written by a straggler) is
           DROPPED from the cache and the restore takes a full fetch — htmx's own
           `refreshOnHistoryMiss` policy. (Vetoing the hit event alone is not an
           option: in htmx 2.0.10 a cancelled `htmx:historyCacheHit` skips the swap
           AND never falls through to the server fetch — the restore would just die.)
           The reload cannot loop: after it the purge above has already removed every
           body-shaped entry, and a session without storage never reaches this event
           (htmx's own cache reads fail first). */
    (function () {
      var isBodyShaped = function (item) {
        return !!item && historyEntryIsBodyShaped(item.content);
      };
      var dropBodyShaped = function () {
        var cache = JSON.parse(sessionStorage.getItem("htmx-history-cache") || "[]");
        var kept = cache.filter(function (item) {
          return !isBodyShaped(item);
        });
        if (kept.length !== cache.length) {
          sessionStorage.setItem("htmx-history-cache", JSON.stringify(kept));
        }
        return kept.length !== cache.length;
      };
      try {
        dropBodyShaped();
      } catch (e) {
        /* Unreadable storage: htmx's own cache reads fail first, so no stale hit. */
      }
      doc.body.addEventListener("htmx:historyCacheHit", function (evt) {
        if (!isBodyShaped(evt && evt.detail && evt.detail.item)) return;
        try {
          dropBodyShaped();
        } catch (e) {
          /* Keep the veto: a dead restore beats a stale body when storage refuses. */
        }
        evt.preventDefault();
        window.location.reload();
      });
    })();

    /* 103 §A — the click's own acknowledgement. The pend is on the CLICK, not on
       htmx:beforeRequest: the whole point is that it lands before any request
       exists, in the same frame as the press. Clearing is deliberately spread
       over three kinds of ending, because only their union is total:

         - htmx:afterSettle — the swap arrived and the new screen is on screen
           (the normal path; afterRequest would clear it one frame too early,
           while the outgoing screen is still painted);
         - every htmx error/abort event — afterSettle NEVER fires for a response
           error, a network error, a timeout or an abort (085 §D's finding), and
           a dimmed link that stays dimmed is worse than no feedback at all;
         - pageshow — a back/forward restore from the bfcache re-paints the DOM
           exactly as it was left, `is-pending` included, with no htmx event of
           any kind to clear it.

       A form's pending rides on the SUBMIT BUTTON (the control the reader
       pressed); htmx reports the <form> as the requesting element, so the busy
       tracker never reaches it. */
    var pending = createPendingTracker(window, PENDING_DELAY_MS);
    doc.body.addEventListener("click", function (evt) {
      var link = evt.target.closest && evt.target.closest("a[href]");
      if (!link) return;
      var scope = boostedNavScope(link);
      if (scope) pending.begin(doc, link, scope);
    });
    doc.body.addEventListener("htmx:beforeRequest", function (evt) {
      var elt = evt.detail && evt.detail.elt;
      if (!elt || elt.tagName !== "FORM") return;
      var control = submitControl(elt);
      if (control) pending.begin(doc, control, elt);
    });
    var clearPending = function () {
      pending.clear(doc);
    };
    doc.body.addEventListener("htmx:afterSettle", clearPending);
    var terminal = ["htmx:responseError", "htmx:sendError", "htmx:timeout", "htmx:swapError", "htmx:sendAbort"];
    for (var t = 0; t < terminal.length; t++) doc.body.addEventListener(terminal[t], clearPending);
    window.addEventListener("pageshow", function (evt) {
      clearPending(evt);
      busy.purgeOrphans(doc);
    });

    var resync = function () {
      syncNavActive(doc, window.location.pathname);
      syncCrumbs(doc, window.location.pathname);
    };
    doc.body.addEventListener("htmx:pushedIntoHistory", resync);
    // afterSettle also covers history restores (back/forward), which do not push.
    doc.body.addEventListener("htmx:afterSettle", resync);

    /* 079 §A — the rail toggle. One listener on body, so it survives every swap
       (the rail itself is outside #app-main and is never replaced, but a
       document-level listener is the contract this file already keeps). 110 §A:
       the toggle targets the VISUAL state — in the classless default band the
       rail already reads collapsed, so the first click must EXPAND (writing the
       user's rail-expanded/"0" choice), not collapse an already-collapsed rail. */
    doc.body.addEventListener("click", function (evt) {
      var toggle = evt.target.closest && evt.target.closest("#rail-collapse");
      if (!toggle) return;
      setRailCollapsed(doc, !railVisuallyCollapsed(doc, window), window.localStorage);
    });

    /* 110 §A — the phone drawers. Open on the topbar's openers, close on the close
       button, on the scrim, on Escape, and on any boosted navigation (the
       afterSettle wiring above). #rail-open is display:none above 760px by CSS, so
       its listener is inert at desktop widths by construction; #554's #browser-open
       has a desktop job too (lifting the user's Hide), which revealBrowser decides by
       the same band query the CSS uses. */
    doc.body.addEventListener("click", function (evt) {
      if (!evt.target.closest) return;
      // #578: a saved Hide is a per-page choice, undone by the next family menu
      // click (owner, 2026-10-17). Let navigation decide focus; never open a phone drawer.
      var familyLink = evt.target.closest("#app-rail .app-nav-link[data-nav-section]");
      if (familyLink && evt.button === 0 && !evt.ctrlKey && !evt.metaKey && !evt.shiftKey && !evt.altKey &&
          !phoneWidth(window) && browserHidden(doc)) {
        var family = familyLink.getAttribute("data-nav-section").slice(1);
        if (doc.querySelector('#app-browser [data-browser-family="' + family + '"]')) {
          setBrowserHidden(doc, false, window.localStorage);
        }
      }
      if (evt.target.closest("#rail-open")) {
        setRailOpen(doc, true);
        return;
      }
      if (evt.target.closest("#rail-close")) {
        setRailOpen(doc, false);
        return;
      }
      if (evt.target.closest(".app-rail-backdrop")) {
        closeDrawers(doc);
        return;
      }
      if (evt.target.closest("#browser-open")) {
        revealBrowser(doc, window, window.localStorage);
        return;
      }
      if (evt.target.closest("#browser-hide")) {
        hideBrowser(doc, window.localStorage);
      }
    });

    /* #554 — the compact menu's tooltip follows the pointer and keyboard focus. */
    var tipFor = function (evt) {
      var link = evt.target && evt.target.closest ? evt.target.closest("#app-rail .app-nav-link") : null;
      if (link) showNavTip(doc, window, link);
      else hideNavTip(doc);
    };
    doc.body.addEventListener("pointerover", tipFor);
    doc.body.addEventListener("focusin", function (evt) {
      // Keyboard focus only: a click's focus already has the pointer's tip.
      if (evt.target && evt.target.matches && evt.target.matches(":focus-visible")) tipFor(evt);
      else hideNavTip(doc);
    });
    doc.body.addEventListener("focusout", function () {
      hideNavTip(doc);
    });

    /* #432 — the catalog's empty-state clear. htmx's own click listener sits ON the
       button, so it runs before this body-level one and has already read the button's
       hx-include when the controls are emptied here. No button includes a control it
       clears (templates' includes only the dialect and type it keeps), so the order
       is immaterial — the request describes the controls left standing either way. */
    doc.body.addEventListener("click", function (evt) {
      var button = evt.target.closest && evt.target.closest("[data-dp-clear-filters]");
      if (!button) return;
      clearFilters(doc, button);
    });

    /* 161 — the search palette's fetch discipline: a blank query never reaches the
       server. The palette's hint is the empty state; an empty box must not be allowed
       to claim it matched nothing. */
    doc.body.addEventListener("htmx:configRequest", function (evt) {
      var elt = evt.detail && evt.detail.elt;
      if (elt && elt.getAttribute && elt.getAttribute("data-search-input") !== null) {
        if (!elt.value || !elt.value.trim()) evt.preventDefault();
      }
    });

    /* Typing opens the palette and retires the hint; clearing restores both and wipes
       the last answer, so reopening an emptied box shows the hint, not stale rows. */
    doc.body.addEventListener("input", function (evt) {
      var input = evt.target;
      if (!input.getAttribute || input.getAttribute("data-search-input") === null) return;
      var root = input.closest && input.closest("[data-search-root]");
      if (!root) return;
      if (input.value && input.value.trim()) {
        var hint = searchPart(root, "hint");
        if (hint) hint.hidden = true;
        setSearchOpen(root, true);
      } else {
        resetSearchResults(root);
        setSearchOpen(root, false);
      }
    });

    /* Open on click or focus; close on an outside click — the avatar menu's contract.
       A click INSIDE the root (the input, a result row) never closes it: rows are the
       point, and their click navigates (the boosted settle below closes the palette). */
    doc.body.addEventListener("focusin", function (evt) {
      var input = evt.target;
      if (!input.getAttribute || input.getAttribute("data-search-input") === null) return;
      var root = input.closest && input.closest("[data-search-root]");
      if (root) setSearchOpen(root, true);
    });
    doc.body.addEventListener("click", function (evt) {
      var input = evt.target.closest && evt.target.closest("[data-search-input]");
      if (input) {
        var root = input.closest("[data-search-root]");
        if (root) setSearchOpen(root, true);
        return;
      }
      var roots = searchRoots(doc);
      for (var i = 0; i < roots.length; i++) {
        if (searchOpen(roots[i]) && !roots[i].contains(evt.target)) setSearchOpen(roots[i], false);
      }
      /* #159: the band's revealed search stands down when a click lands outside it —
         the same outside-click contract the palettes keep. */
      if (searchBandActive(doc) && !doc.querySelector(".app-topbar [data-search-root]").contains(evt.target)) {
        setSearchBandOpen(doc, false);
      }
    });

    /* #159 — the band's entry button: reveal the topbar copy in place (the class the
       band's media rule waits for) and focus it; the focusin listener above opens the
       palette. Closing is the palette's own close paths: Escape, an outside click, the
       chord, or a boosted navigation. */
    doc.body.addEventListener("click", function (evt) {
      if (evt.target.closest && evt.target.closest("#" + BAND_TOGGLE_ID)) {
        setSearchBandOpen(doc, true);
        var bandInput = doc.getElementById("app-search-input");
        if (bandInput && bandInput.focus) bandInput.focus();
      }
    });

    /* 188 (#188) — the two layout-level behaviours that used to be `on*=` attributes,
       now data attributes read here: an enforced CSP with no 'unsafe-inline' refuses
       every inline handler, and a handler in markup is a handler no test reads.

       `data-submit-on-change` — the workspace switcher: choosing a workspace submits
       its form. `data-href` — a clickable row (the executions tables): a click anywhere
       on the row navigates, EXCEPT a click on a link or button inside it, which keeps
       its own target (the "spawned by" link used to stopPropagation for this). Both
       are delegated to the document so the rows htmx swaps in need no re-arming. */
    doc.body.addEventListener("change", function (evt) {
      var control = evt.target.closest && evt.target.closest("[data-submit-on-change]");
      if (control && control.form) control.form.submit();
    });
    doc.body.addEventListener("click", function (evt) {
      if (evt.defaultPrevented || evt.button !== 0 || evt.metaKey || evt.ctrlKey) return;
      var inner = evt.target.closest && evt.target.closest("a, button, input, select, textarea, label");
      var row = evt.target.closest && evt.target.closest("[data-href]");
      if (!row || (inner && row.contains(inner))) return;
      var href = row.getAttribute("data-href");
      if (href) window.location.href = href;
    });

    /* 079 §B — the avatar menu. Opening is a click on the avatar; closing is
       Escape, a click anywhere outside, or choosing an item. Arrow keys move
       within it without activating anything.

       Choosing closes (2026-09-13): the menu used to close only on an OUTSIDE
       click, so a theme change left it hanging over the page, and Settings /
       API keys — boosted navigations that swap only #app-main — left it open
       across the new screen (nothing on the settle path touched it; only the
       phone drawer closes there). htmx's own listener on the chosen button has
       already fired by the time this bubbles to body, so hiding the menu here
       cancels nothing: the PATCH, the boosted GET and the Log out POST all go.
       Focus returns to the trigger, the WAI-ARIA menu contract — otherwise a
       keyboard user is left inside a hidden subtree. */
    doc.body.addEventListener("click", function (evt) {
      var avatar = evt.target.closest && evt.target.closest("#app-avatar");
      if (avatar) {
        evt.stopPropagation();
        setMenuOpen(doc, !menuIsOpen(doc));
        return;
      }
      if (!menuIsOpen(doc)) return;
      var inside = !!(evt.target.closest && evt.target.closest(".app-user"));
      if (!inside) {
        setMenuOpen(doc, false);
        return;
      }
      if (menuSelection(evt.target)) {
        setMenuOpen(doc, false);
        var trigger = doc.getElementById("app-avatar");
        if (trigger && trigger.focus) trigger.focus();
      }
    });
    doc.addEventListener("keydown", function (evt) {
      /* 161: ⌘K / Ctrl+K toggles the palette of the copy that is displayed — focus
         plus open, or close when it is already the open one. preventDefault keeps the
         browser's own shortcut (history search, focused-addressbar search) out of the
         way: the field's placeholder has promised this chord since 079. */
      if ((evt.metaKey || evt.ctrlKey) && (evt.key === "k" || evt.key === "K")) {
        var shortcutRoot = visibleSearchRoot(doc);
        if (!shortcutRoot) {
          /* #159: in the 761–1100 band no palette copy is displayed; the chord drives
             the band's entry button — the same open path a click takes. Where the button
             is not displayed either (the anonymous shell, phone widths), the chord still
             does nothing, exactly as before. */
          var bandEntry = doc.getElementById(BAND_TOGGLE_ID);
          if (bandEntry && bandEntry.offsetParent !== null) {
            evt.preventDefault();
            bandEntry.click();
          }
          return;
        }
        evt.preventDefault();
        var shortcutInput = searchPart(shortcutRoot, "input");
        if (searchOpen(shortcutRoot)) {
          setSearchOpen(shortcutRoot, false);
          /* #159: the chord closing the revealed band search returns the bar to the
             entry button, with focus on it — the drawer's return-to-opener rule. */
          if (searchBandOpen(doc)) closeSearchBand(doc);
        } else {
          if (shortcutInput && shortcutInput.focus) shortcutInput.focus();
          setSearchOpen(shortcutRoot, true);
        }
        return;
      }
      /* 161: the palette is the top layer when open — Escape closes it before the
          drawer (110 §A) and the avatar menu get their turns, and focus returns to the
          input (the WAI-ARIA combobox contract). */
      if (evt.key === "Escape") {
        var paletteRoot = openSearchRoot(doc);
        if (paletteRoot) {
          setSearchOpen(paletteRoot, false);
          /* #159: the band's revealed search stands down with its palette, and focus
             returns to the control that remains — the entry button. */
          if (searchBandOpen(doc)) {
            closeSearchBand(doc);
            return;
          }
          var paletteInput = searchPart(paletteRoot, "input");
          if (paletteInput && paletteInput.focus) paletteInput.focus();
          return;
        }
      }
      /* 161: ↑/↓ walk the rows and Enter opens the active one — only while focus is
         inside a search root, so the rest of the app's typing never meets these keys.
         The walk moves the ACTIVE row, not focus (focus stays in the input); Enter
         clicks the row's anchor, which is the app's own boosted navigation. */
      var searchRoot = evt.target && evt.target.closest ? evt.target.closest("[data-search-root]") : null;
      if (searchRoot && searchOpen(searchRoot)) {
        if (evt.key === "ArrowDown" || evt.key === "ArrowUp") {
          evt.preventDefault();
          moveSearchActive(searchRoot, evt.key === "ArrowDown" ? 1 : -1);
          return;
        }
        if (evt.key === "Enter") {
          var active = activeSearchOption(searchRoot);
          if (active) {
            evt.preventDefault();
            active.click();
          }
        }
      }
      /* 110 §A: Escape closes the drawer first — it is the top layer when open. #554:
         either drawer, and Tab stays inside the open one. Escape also dismisses the
         compact menu's tooltip (WCAG 1.4.13), without consuming the key. */
      if (evt.key === "Escape") hideNavTip(doc);
      if (evt.key === "Escape" && openDrawer(doc)) {
        closeDrawers(doc);
        return;
      }
      if (containDrawerFocus(doc, evt)) return;
      if (!menuIsOpen(doc)) return;
      if (evt.key === "Escape") {
        setMenuOpen(doc, false);
        var avatar = doc.getElementById("app-avatar");
        if (avatar && avatar.focus) avatar.focus();
        return;
      }
      var moves = { ArrowDown: 1, ArrowUp: -1, Home: "first", End: "last" };
      if (Object.prototype.hasOwnProperty.call(moves, evt.key)) {
        evt.preventDefault();
        moveMenuFocus(doc, moves[evt.key]);
      }
    });

    /* 079 §B — the theme. The PATCH answers with an out-of-band swap of
       #theme-link and a toast; nothing else in the response describes the new
       state, so the shell reads the swapped href back and brings the icon, the
       Appearance segment, the swatches and <html data-theme> in line with it.
       Reading the href (rather than the value we asked for) is what makes a
       REFUSED theme write leave the controls where they were. */
    doc.body.addEventListener("htmx:afterSettle", function () {
      applyTheme(doc, activeTheme(doc));
    });

    // htmx 2's selfRequestsOnly rejects a boosted CROSS-ORIGIN request — but only
    // after the boost handler already preventDefaulted the click, so without this
    // bridge an external link inside #app-main (the rendered docs carry canonical
    // GitHub URLs) would silently die. Falling back to a plain navigation keeps
    // the link a link.
    doc.body.addEventListener("htmx:invalidPath", function (evt) {
      var elt = evt.detail && evt.detail.elt;
      var href = elt && elt.getAttribute && elt.getAttribute("href");
      if (href && /^https?:\/\//.test(href)) window.location.assign(href);
    });

    syncNavActive(doc, window.location.pathname);
    syncCrumbs(doc, window.location.pathname);
    // The menu's class is already on <html> (the pre-paint rail.js); this
    // brings the button's aria-expanded into line with the VISUAL state on the
    // first paint — and, deliberately, writes NO class: in the 761–1100 default
    // band the absence of a class IS the state, and the document must not
    // overwrite a decision the browser owns. (110 §A.)
    syncCollapseButton(doc, railVisuallyCollapsed(doc, window));
    // Same one-line sync for the drawers: closed on every load, openers' aria-expanded
    // matching. (No state change, so the focus choreography cannot fire.)
    setRailOpen(doc, railOpen(doc));
    setBrowserOpen(doc, browserOpen(doc));
    var phoneQuery = window.matchMedia ? window.matchMedia(PHONE_QUERY) : null;
    if (phoneQuery && phoneQuery.addEventListener) {
      phoneQuery.addEventListener("change", function (evt) {
        if (evt.matches || !releaseDrawers(doc)) return;
        var opener = doc.getElementById("browser-open");
        if (opener) opener.setAttribute("aria-expanded", String(!browserHidden(doc)));
      });
    }
    // The folder button's desktop state: expanded unless the user hid the browser.
    var browserOpener = doc.getElementById("browser-open");
    if (browserOpener && !browserOpen(doc)) browserOpener.setAttribute("aria-expanded", String(!browserHidden(doc)));
  }

  var api = {
    pendingHistoryMiss: function () { return pendingHistoryMiss ? pendingHistoryMiss.path : null; },
    isActiveSection: isActiveSection,
    syncNavActive: syncNavActive,
    applyBoostSwap: applyBoostSwap,
    showProgress: showProgress,
    hideProgress: hideProgress,
    createBusyTracker: createBusyTracker,
    createPendingTracker: createPendingTracker,
    boostedNavScope: boostedNavScope,
    submitControl: submitControl,
    showStatusPill: showStatusPill,
    hideStatusPill: hideStatusPill,
    markEntrance: markEntrance,
    PENDING_DELAY_MS: PENDING_DELAY_MS,
    PENDING_CLASS: PENDING_CLASS,
    PENDING_SCOPE_CLASS: PENDING_SCOPE_CLASS,
    PILL_ID: PILL_ID,
    PILL_ON_CLASS: PILL_ON_CLASS,
    ENTER_CLASS: ENTER_CLASS,
    ENTER_FALLBACK_MS: ENTER_FALLBACK_MS,
    SKELETON_DELAY_MS: SKELETON_DELAY_MS,
    NAVIGATION_PREPARE_START: NAVIGATION_PREPARE_START,
    NAVIGATION_PREPARE_END: NAVIGATION_PREPARE_END,
    SKELETON_CLASS: SKELETON_CLASS,
    BUSY_CLASS: BUSY_CLASS,
    init: init,
    setRailCollapsed: setRailCollapsed,
    railCollapsed: railCollapsed,
    syncCrumbs: syncCrumbs,
    themeFromHref: themeFromHref,
    activeTheme: activeTheme,
    applyTheme: applyTheme,
    swapTargetFor: swapTargetFor,
    historyEntryIsBodyShaped: historyEntryIsBodyShaped,
    setMenuOpen: setMenuOpen,
    menuIsOpen: menuIsOpen,
    menuSelection: menuSelection,
    MENU_SELECTION: MENU_SELECTION,
    clearFilters: clearFilters,
    moveMenuFocus: moveMenuFocus,
    MAIN_SELECTOR: MAIN_SELECTOR,
    SWAP_SPEC: SWAP_SPEC,
    RAIL_KEY: RAIL_KEY,
    COLLAPSED_CLASS: COLLAPSED_CLASS,
    EXPANDED_CLASS: EXPANDED_CLASS,
    RAIL_OPEN_CLASS: RAIL_OPEN_CLASS,
    BROWSER_OPEN_CLASS: BROWSER_OPEN_CLASS,
    BROWSER_HIDDEN_CLASS: BROWSER_HIDDEN_CLASS,
    BROWSER_HIDDEN_KEY: BROWSER_HIDDEN_KEY,
    BROWSER_VISIBILITY_EVENT: BROWSER_VISIBILITY_EVENT,
    PHONE_QUERY: PHONE_QUERY,
    setRailOpen: setRailOpen,
    railOpen: railOpen,
    setBrowserOpen: setBrowserOpen,
    browserOpen: browserOpen,
    setDrawerOpen: setDrawerOpen,
    openDrawer: openDrawer,
    closeDrawers: closeDrawers,
    releaseDrawers: releaseDrawers,
    containDrawerFocus: containDrawerFocus,
    browserHidden: browserHidden,
    setBrowserHidden: setBrowserHidden,
    revealBrowser: revealBrowser,
    hideBrowser: hideBrowser,
    showNavTip: showNavTip,
    hideNavTip: hideNavTip,
    railVisuallyCollapsed: railVisuallyCollapsed,
    syncCollapseButton: syncCollapseButton,
    DEFAULT_COLLAPSED_QUERY: DEFAULT_COLLAPSED_QUERY,
    searchRoots: searchRoots,
    searchPart: searchPart,
    visibleSearchRoot: visibleSearchRoot,
    searchOpen: searchOpen,
    openSearchRoot: openSearchRoot,
    setSearchOpen: setSearchOpen,
    searchOptions: searchOptions,
    activeSearchOption: activeSearchOption,
    setSearchActive: setSearchActive,
    moveSearchActive: moveSearchActive,
    resetSearchResults: resetSearchResults,
    closeAllSearchPalettes: closeAllSearchPalettes,
    SEARCH_ACTIVE_ID: SEARCH_ACTIVE_ID,
    SEARCH_OPEN_CLASS: SEARCH_OPEN_CLASS,
    setSearchBandOpen: setSearchBandOpen,
    searchBandOpen: searchBandOpen,
    closeSearchBand: closeSearchBand,
    searchBandActive: searchBandActive,
    BAND_OPEN_CLASS: BAND_OPEN_CLASS,
    BAND_TOGGLE_ID: BAND_TOGGLE_ID,
  };
  if (typeof module !== "undefined" && module.exports) module.exports = api; // node --test
  if (typeof window !== "undefined") {
    window.DpShell = api;
    if (document.readyState === "loading") {
      document.addEventListener("DOMContentLoaded", init);
    } else {
      init();
    }
  }
})();
