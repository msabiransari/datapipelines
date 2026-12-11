/*
 * dashboards-page.js (#10 L3b) — the board page's glue. The CSP allows no inline script, so
 * this FILE is the whole host: it reads the two data attributes the server wrote (the
 * dashboard id on the container; nothing else crosses into script data), boots the vendored
 * runtime with the first-party composite adapter and the session credential, and renders the
 * page's notification/refusal regions.
 *
 * Deliberately small: it owns NO protocol (the runtime does), NO chart rendering (the
 * adapters do), NO polling (the dock's History partial re-fetches itself over htmx). What it
 * owns is the page contract:
 *
 *   - init with session credentials and the concrete version in `data-dp-dashboard-version`.
 *     On a per-person board the first pick starts the runtime.
 *   - options.onNotification is the page's sink: notifications land in window.__dpPage AND,
 *     for a boot failure, in the refusal region the server pre-rendered.
 *   - options.onStreamEvent is the #473 dock's feed: the runtime's `scope: "dashboard"`
 *     summaries land in the activity dock (events-dock.js's log); everything else is ignored.
 *   - the #473 filters DRAWER at narrow widths (open/close/Escape, aria-expanded, focus in
 *     and back; closed when the Board tab is left) and the #473 activity DOCK (tabs, filters,
 *     clear, collapse). The dock's height is splitter.js's since #783 (`board-dock`, the
 *     editor's shared splitter), not this file's.
 *   - window.__dpPage is the page's test seam (window.__dp is the conformance host's): ready,
 *     error, code, notifications, instance, dock — the same shape, so a reader knows one.
 *
 * Disposal runs at history snapshot creation after navigation admission. The snapshot holds
 * inert shell markup; the persistent host replays this page mount against singleton libraries.
 * ONE history listener disposes the live instance and retains the runtime's refresh cancellation.
 * #473: the persistent shell never unloads the document, so every listener a mount puts on
 * `document` or `window` (the drawer's Escape, the drawer's resize close, the tab-leave observer) is
 * registered through that mount's `listen` and removed by its `teardown`, which the same
 * history listener runs — a board revisited in-shell holds exactly one set, never one per visit.
 * Listeners on the board's own elements leave with the swapped-out markup.
 */
(function () {
  "use strict";

  function mount(main) {
  var container = main && main.querySelector ? main.querySelector("#dp-board") : document.getElementById("dp-board");
  if (!container || container.__dpPageMounted) return;
  container.__dpPageMounted = true;
  // A previous board whose leave did not pass the history save (no snapshot was taken) still
  // owns document-level listeners: retire them before this mount registers its own.
  var previous = window.__dpPage;
  if (previous && typeof previous.teardown === "function") previous.teardown();
  var cleanups = [];
  var pageState = {
    ready: false,
    error: null,
    code: null,
    notifications: [],
    instance: null,
    dock: null,
    teardown: function () {
      while (cleanups.length > 0) {
        try {
          cleanups.pop()();
        } catch (e) {
          /* one failing cleanup must not keep the others */
        }
      }
    },
  };
  window.__dpPage = pageState;

  // Registers a listener this mount owns; `teardown` removes it. Returns its own remover for a
  // listener that ends earlier.
  function listen(target, type, handler) {
    target.addEventListener(type, handler);
    var removed = false;
    function remove() {
      if (removed) return;
      removed = true;
      target.removeEventListener(type, handler);
    }
    cleanups.push(remove);
    return remove;
  }

  var id = container.getAttribute("data-dp-dashboard-id");
  if (!id) return;
  var version = Number(container.getAttribute("data-dp-dashboard-version"));
  if (!Number.isSafeInteger(version) || version < 1) return;

  var runtime = window.DatapipelinesDashboard;
  if (!runtime) return;

  // The board's own region: every element lookup below is scoped to the main this mount owns.
  var scope = main && main.querySelector ? main : document;

  // The snapshot must never carry a mounted container: dispose BEFORE htmx saves history (each
  // chart's dispose removes its picture and drops its columns). One listener per document; a
  // failing dispose must not break the save. #473: it also runs the live mount's teardown (its
  // document/window listeners).
  if (!window.__dpBoardHistoryCleanup) {
  window.__dpBoardHistoryCleanup = true;
  document.body.addEventListener("htmx:beforeHistorySave", function () {
    if (window.__dpPage.instance) {
      try {
        window.__dpPage.instance.dispose();
      } catch (e) {
        /* the save proceeds either way */
      }
      window.__dpPage.instance = null;
    }
    if (typeof window.__dpPage.teardown === "function") window.__dpPage.teardown();
  });

  }

  /* ---- #473 — the filters drawer ----------------------------------------------------- */

  var filtersPanel = scope.querySelector("#dp-board-filters");
  var filtersTrigger = scope.querySelector("#dp-board-filters-trigger");
  var filtersClose = scope.querySelector("#dp-board-filters-close");
  var drawerOpen = false;

  function drawerSet(open, moveFocus) {
    if (!filtersPanel || !filtersTrigger || open === drawerOpen) return;
    drawerOpen = open;
    if (open) filtersPanel.classList.add("is-open");
    else filtersPanel.classList.remove("is-open");
    filtersTrigger.setAttribute("aria-expanded", String(open));
    if (moveFocus === false) return;
    // The focus moves WITH the surface: in to its first control, back to the trigger that
    // opened it. Focus must exist for this to mean anything — the try keeps a hostile DOM
    // from taking the page down.
    try {
      if (open) {
        (filtersClose || filtersPanel).focus();
      } else {
        filtersTrigger.focus();
      }
    } catch (e) {
      /* focus is best-effort */
    }
  }

  if (filtersTrigger && filtersClose && filtersPanel) {
    filtersTrigger.addEventListener("click", function () {
      drawerSet(!drawerOpen);
    });
    filtersClose.addEventListener("click", function () {
      drawerSet(false);
    });
    listen(document, "keydown", function (e) {
      if (e && e.key === "Escape") drawerSet(false);
    });
    // Back across the presentation boundary the panel is a column again and the trigger is
    // gone: an open drawer's state must not outlive it (aria-expanded="true" on a hidden
    // button, or a drawer that springs open on the next narrowing). The CSS owns the
    // breakpoint — the glue reads its effect (the toolbar's display), never a width of its own.
    var filtersToolbar = scope.querySelector(".dp-board-toolbar");
    function closeDrawerInColumn() {
      if (drawerOpen && filtersToolbar && window.getComputedStyle(filtersToolbar).display === "none") {
        drawerSet(false, false);
      }
    }
    listen(window, "resize", closeDrawerInColumn);
    // #492: widening the board by resizing the rail changes the container query without a
    // window resize. Observe the query container, and read the same CSS effect after layout.
    var filtersRegion = scope.querySelector(".dp-board-page");
    if (filtersRegion && typeof window.ResizeObserver === "function") {
      var filtersObserver = new window.ResizeObserver(closeDrawerInColumn);
      filtersObserver.observe(filtersRegion);
      cleanups.push(function () {
        filtersObserver.disconnect();
      });
    }
    // A history snapshot never carries an open drawer: the restored copy mounts closed.
    cleanups.push(function () {
      drawerSet(false, false);
    });
    // Leaving the Board tab closes the drawer without pulling focus into a hidden pane: the
    // workspace hides the pane through its `hidden` attribute.
    var boardPane = scope.querySelector("#dp-pane-board");
    if (boardPane && typeof window.MutationObserver === "function") {
      var paneObserver = new window.MutationObserver(function () {
        if (boardPane.hidden) drawerSet(false, false);
      });
      paneObserver.observe(boardPane, { attributes: true, attributeFilter: ["hidden"] });
      cleanups.push(function () {
        paneObserver.disconnect();
      });
    }
  }

  // No visible parameter (none declared, or every one hidden by the server's state) means no
  // panel and no Filters trigger: the page carries `data-dp-filters="none"` (the server renders
  // it so), the CSS reserves no column, and the board takes the width. The glue re-reads the
  // pane after every render the runtime makes (rows hide through their own display), and a
  // change re-fits the mounted charts once laid out — the board's width moved, not the window's.
  var boardPage = scope.querySelector(".dp-board-page");
  function syncFiltersPresence() {
    if (!boardPage || !filtersPanel) return;
    var rows = filtersPanel.querySelectorAll(".dp-dashboard-parameter, .dp-dashboard-action-control");
    var visible = false;
    for (var r = 0; r < rows.length && !visible; r++) {
      visible = !rows[r].hidden && rows[r].style.display !== "none";
    }
    var next = visible ? "some" : "none";
    if (boardPage.getAttribute("data-dp-filters") === next) return;
    boardPage.setAttribute("data-dp-filters", next);
    if (!visible) drawerSet(false, false);
    var refit = function () {
      if (!pageState.instance || typeof pageState.instance.resize !== "function") return;
      try {
        pageState.instance.resize();
      } catch (e) {
        /* a renderer's failed re-fit leaves the others laid out */
      }
    };
    if (typeof window.requestAnimationFrame === "function") window.requestAnimationFrame(refit);
    else setTimeout(refit, 0);
  }
  if (boardPage && filtersPanel && typeof window.MutationObserver === "function") {
    var filtersObserver = new window.MutationObserver(syncFiltersPresence);
    filtersObserver.observe(filtersPanel, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ["style", "hidden"],
    });
    cleanups.push(function () {
      filtersObserver.disconnect();
    });
  }
  syncFiltersPresence();

  /* ---- #473 — the activity dock ------------------------------------------------------- */

  // The dock's wiring: the log (events-dock.js) holds the events; `render` rebuilds the two
  // live lists from it (Events obeys the severity select, Errors is the severity=error view —
  // the kind select narrows both); the count badges and the omission foot are derived, never
  // incremented. Rows are built with textContent only. The tail follows while the reader sits
  // at the bottom and yields the moment they scroll up (the pipeline editor's contract).
  function wireDock() {
    var dock = scope.querySelector("#dp-board-dock");
    if (!dock || !window.DPDock) return null;
    var dockLog = window.DPDock.createDashboardEventLog({ limit: window.DPDock.DEFAULT_LIMIT });
    var body = dock.querySelector("[data-dp-dock-body]");
    var lists = {
      events: dock.querySelector('[data-dp-dock-list="events"]'),
      errors: dock.querySelector('[data-dp-dock-list="errors"]'),
    };
    var empties = {
      events: dock.querySelector('[data-dp-dock-empty="events"]'),
      errors: dock.querySelector('[data-dp-dock-empty="errors"]'),
    };
    var counts = {
      events: dock.querySelector('[data-dp-dock-count="events"]'),
      errors: dock.querySelector('[data-dp-dock-count="errors"]'),
    };
    var foot = dock.querySelector("[data-dp-dock-foot]");
    var severitySelect = dock.querySelector('[data-dp-dock-filter="severity"]');
    var kindSelect = dock.querySelector('[data-dp-dock-filter="kind"]');
    var stick = true;
    var touched = false;
    var autoCollapsed = false;
    var collapseButton = dock.querySelector("[data-dp-dock-collapse]");
    var collapseLabel = collapseButton ? collapseButton.querySelector("[data-dp-dock-collapse-label]") : null;
    var defaultObserver = null;

    function touchDock() {
      touched = true;
      autoCollapsed = false;
      if (defaultObserver) defaultObserver.disconnect();
    }

    function setCollapsed(collapsed) {
      if (collapsed) dock.setAttribute("data-dp-dock-collapsed", "");
      else dock.removeAttribute("data-dp-dock-collapsed");
      if (collapseButton) collapseButton.setAttribute("aria-expanded", String(!collapsed));
      // #842: the toggle names the action it performs; every caller passes through here.
      if (collapseLabel) collapseLabel.textContent = collapseButton.getAttribute(collapsed ? "data-dp-dock-label-collapsed" : "data-dp-dock-label-open");
    }

    function applyDockDefault() {
      var splitter = window.DpSplitter;
      var layout = scope.querySelector(".dp-board-layout");
      var head = dock.querySelector(".dp-board-dock-head");
      if (touched || !splitter || !boardPage || !layout || !head) return;
      // The region shared by board and dock is stable when the body folds. Subtract the
      // measured head (it wraps on short widths), border, gap and DEFAULT body height.
      // Never subtract the default from the board row alone: collapse has already grown it.
      if (boardPage.getBoundingClientRect().height <= 0) return;
      var css = window.getComputedStyle(boardPage);
      var dockCss = window.getComputedStyle(dock);
      var gap = parseFloat(css.rowGap);
      var sharedHeight = dock.getBoundingClientRect().bottom - layout.getBoundingClientRect().top;
      var boardIfOpen = sharedHeight - head.getBoundingClientRect().height - gap
        - parseFloat(dockCss.borderTopWidth) - parseFloat(dockCss.borderBottomWidth)
        - parseFloat(css.getPropertyValue("--dp-dock-pane-h"));
      var remembered = splitter.readStored(splitter.KEYS.boardDock);
      var state = splitter.dockDefault(boardIfOpen, parseFloat(css.getPropertyValue("--dp-board-auto-collapse-below")), remembered);
      if (state === splitter.COLLAPSED) {
        autoCollapsed = true;
        setCollapsed(true);
      } else if (autoCollapsed) {
        autoCollapsed = false;
        setCollapsed(false);
      } else if (!dock.hasAttribute("data-dp-dock-collapsed")) {
        setCollapsed(false);
      }
    }

    listen(dock, "dp:dock-resize", touchDock);
    // A deliberate board action is the editor's Run gesture: surface an automatic fold
    // so its outcome/refusal is readable, while preserving a fold the person chose.
    if (filtersPanel) listen(filtersPanel, "click", function (event) {
      var target = event.target;
      if (!target || typeof target.closest !== "function" || !target.closest(".dp-dashboard-action-control")) return;
      if (autoCollapsed) setCollapsed(false);
      touchDock();
    });
    applyDockDefault();
    if (boardPage && typeof window.ResizeObserver === "function") {
      defaultObserver = new window.ResizeObserver(applyDockDefault);
      defaultObserver.observe(boardPage);
      defaultObserver.observe(dock.querySelector(".dp-board-dock-head"));
      defaultObserver.observe(boardPage.querySelector(".dp-board-toolbar"));
      cleanups.push(function () { defaultObserver.disconnect(); });
    }

    function timeText(at) {
      var d = new Date(Number(at) || 0);
      if (isNaN(d.getTime())) return "";
      var pad = function (n) {
        return (n < 10 ? "0" : "") + n;
      };
      return pad(d.getHours()) + ":" + pad(d.getMinutes()) + ":" + pad(d.getSeconds());
    }

    function buildRow(event) {
      var li = document.createElement("li");
      li.className = "dp-board-event";
      var severity = window.DPDock.severityOf(event);
      var time = document.createElement("span");
      time.className = "dp-board-event-time";
      time.textContent = timeText(event.at);
      var marker = document.createElement("span");
      marker.className = "dp-board-event-severity";
      marker.setAttribute("data-dp-severity", severity);
      marker.textContent = severity;
      var kind = document.createElement("span");
      kind.className = "dp-board-event-kind";
      kind.textContent = window.DPDock.kindOf(event);
      var text = document.createElement("span");
      text.className = "dp-board-event-text";
      text.textContent = window.DPDock.formatEvent(event);
      li.appendChild(time);
      li.appendChild(marker);
      li.appendChild(kind);
      li.appendChild(text);
      if (event.refresh_id) {
        var rid = document.createElement("span");
        rid.className = "dp-board-event-id";
        rid.textContent = window.DPDock.shortId(event.refresh_id);
        li.appendChild(rid);
      }
      return li;
    }

    function fillList(listElement, emptyElement, filters) {
      if (!listElement) return 0;
      while (listElement.firstChild) listElement.removeChild(listElement.firstChild);
      var shown = 0;
      var all = dockLog.all();
      for (var i = 0; i < all.length; i++) {
        if (window.DPDock.matchesFilters(all[i], filters)) {
          listElement.appendChild(buildRow(all[i]));
          shown += 1;
        }
      }
      if (emptyElement) emptyElement.hidden = shown > 0;
      return shown;
    }

    function render() {
      var kind = kindSelect ? kindSelect.value : "";
      var eventsShown = fillList(lists.events, empties.events, {
        severity: severitySelect ? severitySelect.value : "",
        kind: kind,
      });
      var errorsShown = fillList(lists.errors, empties.errors, { severity: "error", kind: kind });
      if (counts.events) {
        counts.events.textContent = String(eventsShown);
        counts.events.setAttribute("data-dp-count-zero", eventsShown === 0 ? "true" : "false");
      }
      if (counts.errors) {
        counts.errors.textContent = String(errorsShown);
        counts.errors.setAttribute("data-dp-count-zero", errorsShown === 0 ? "true" : "false");
      }
      if (foot) {
        var dropped = dockLog.droppedTotal();
        foot.hidden = dropped === 0;
        if (dropped > 0) foot.textContent = "Older live events omitted: " + dropped + ".";
      }
    }

    // The tabs: one active pane, aria-selected on the tab — the workspace tab strip's shape.
    var tabs = dock.querySelectorAll("[data-dp-dock-tab]");
    var panes = dock.querySelectorAll("[data-dp-dock-pane]");
    function switchTab(name) {
      dock.setAttribute("data-dp-dock-active", name);
      for (var t = 0; t < tabs.length; t++) {
        tabs[t].setAttribute("aria-selected", tabs[t].getAttribute("data-dp-dock-tab") === name ? "true" : "false");
      }
      for (var p = 0; p < panes.length; p++) {
        panes[p].hidden = panes[p].getAttribute("data-dp-dock-pane") !== name;
      }
    }
    for (var t = 0; t < tabs.length; t++) {
      (function (tab) {
        tab.addEventListener("click", function () {
          touchDock();
          setCollapsed(false);
          switchTab(tab.getAttribute("data-dp-dock-tab"));
        });
      })(tabs[t]);
    }

    if (severitySelect) severitySelect.addEventListener("change", render);
    if (kindSelect) kindSelect.addEventListener("change", render);

    var clearButton = dock.querySelector("[data-dp-dock-clear]");
    if (clearButton) {
      clearButton.addEventListener("click", function () {
        // A VIEW action: the runtime keeps streaming; only this dock forgets.
        dockLog.clear();
        stick = true;
        render();
      });
    }

    if (collapseButton) {
      collapseButton.addEventListener("click", function () {
        touchDock();
        setCollapsed(!dock.hasAttribute("data-dp-dock-collapsed"));
      });
    }

    // #783: the dock's HEIGHT is no longer this page's — splitter.js sizes it (the editor's ONE
    // mechanism: `board-dock`, the root's `--dp-dock-pane-h`, remembered across navigation),
    // so the page-local drag, its 96–480 clamp and its teardown strip are gone.

    if (body && typeof body.addEventListener === "function") {
      body.addEventListener("scroll", function () {
        stick = body.scrollTop + body.clientHeight >= body.scrollHeight - 8;
      });
    }

    render();
    return {
      append: function (event) {
        // `at` is ARRIVAL time — the witness payload carries no clock of its own.
        var record = {};
        for (var key in event) {
          if (Object.prototype.hasOwnProperty.call(event, key)) record[key] = event[key];
        }
        record.at = Date.now();
        dockLog.add(record);
        render();
        if (stick && body) body.scrollTop = body.scrollHeight;
      },
      clear: function () {
        dockLog.clear();
        render();
      },
      render: render,
      size: function () {
        return dockLog.size();
      },
      dropped: function () {
        return dockLog.droppedTotal();
      },
    };
  }

  var dockApi = wireDock();
  pageState.dock = dockApi;

  // #476 — ONE poller for the page's refreshes panes. The dock's History tab and the
  // workspace's Refreshes tab render the same partial; each copy used to carry its own
  // `every 15s`, so two timers polled one read-only listing whenever both were mounted.
  // The partial now declares only the request (`hx-trigger="dp:refresh"`, a plain event:
  // the enforced CSP keeps htmx's allowEval off, so a trigger FILTER expression could never
  // condition a per-copy cadence on visibility), and this single timer decides who polls —
  // every 15s it pokes the copies the reader can actually see, and none when both are
  // hidden. htmx re-processes every swapped-in copy, so each tick lands on the element now
  // in the document; the timer is a teardown cleanup, so a boosted navigation takes it.
  var REFRESH_POLL_MS = 15000;
  if (typeof window.setInterval === "function" && window.htmx) {
    var refreshTimer = window.setInterval(function () {
      var panes = document.querySelectorAll(".dp-refreshes");
      for (var i = 0; i < panes.length; i++) {
        var pane = panes[i];
        if (!pane.closest("[hidden]")) window.htmx.trigger(pane, "dp:refresh");
      }
    }, REFRESH_POLL_MS);
    cleanups.push(function () {
      window.clearInterval(refreshTimer);
    });
  }

  function refusalRegion() {
    return document.getElementById("dp-board-refusal");
  }

  // The refusal state is the in-page answer to a board that cannot run: the server fills it
  // when the configuration read refused; the sink fills it when a later bootstrap step fails
  // (the runtime's `ready` rejection names the failing step and the family's code). Both put
  // a code and a sentence where the person is looking, never a blank pane.
  function showRefusal(code, message) {
    if (main && (!main.isConnected || main.querySelector("#dp-board") !== container)) return;
    var region = refusalRegion();
    if (!region) return;
    var text = document.getElementById("dp-board-refusal-message");
    var codeEl = document.getElementById("dp-board-refusal-code");
    if (text && message) text.textContent = message;
    if (codeEl && code) codeEl.textContent = code;
    region.hidden = false;
  }

  var clearSelection = null;
  function start(endUserId) {
    var instance = runtime.init({
      server: { baseUrl: "", credentials: "session" },
      dashboard: { id: id, version: version },
      container: container,
      parametersContainer: filtersPanel || undefined,
      endUserId: endUserId,
      adapterFactory: function (roots) {
        return runtime.adapters(roots.container, { parametersContainer: roots.parametersContainer });
      },
      host: {
        onSessionEnded: function () {
          if (clearSelection) {
            clearSelection();
            if (pageState.instance) pageState.instance.setEndUserId(null);
          }
          clearView();
        },
      },
      options: {
        onNotification: function (n) {
          pageState.notifications.push(n);
        },
        onStreamEvent: function (event) {
          if (!event || event.scope !== "dashboard") return;
          if (dockApi) dockApi.append(event);
        },
      },
    });
    pageState.instance = instance;
    return instance.ready;
  }

  function reportFailure(error) {
    pageState.error = error;
    pageState.code = error && error.code ? error.code : "bootstrap.failed";
    showRefusal(pageState.code, error && error.message ? error.message : "The board could not start.");
  }

  function clearView() {
    pageState.ready = false;
    pageState.error = null;
    pageState.code = null;
    pageState.notifications.length = 0;
    var refusal = refusalRegion();
    if (refusal) {
      refusal.hidden = true;
      document.getElementById("dp-board-refusal-message").textContent = "";
      document.getElementById("dp-board-refusal-code").textContent = "";
    }
    if (dockApi) dockApi.clear();
  }

  cleanups.push(function () {
    if (pageState.instance) pageState.instance.dispose();
    pageState.instance = null;
    syncFiltersPresence();
    clearView();
  });

  var viewAs = scope.querySelector("#dp-board-view-as");
  if (viewAs) {
    clearSelection = mountViewAs(viewAs, {
      id: id,
      version: version,
      listen: listen,
      select: function (value) {
        clearView();
        if (pageState.instance) {
          try {
            var switched = pageState.instance.setEndUserId(value);
            syncFiltersPresence();
            return switched;
          } catch (error) {
            if (!error || error.code !== "dashboard.disposed" || value === null) throw error;
          }
        }
        return value === null ? Promise.resolve(undefined) : start(value);
      },
      ready: function () { pageState.ready = true; },
      failure: reportFailure,
    });
    cleanups.push(function () {
      clearSelection();
      viewAs.querySelector("#dp-board-person").disabled = true;
    });
  } else {
    try {
      start().then(function () { pageState.ready = true; }, reportFailure);
    } catch (error) {
      reportFailure(error);
    }
  }
  }

  function mountViewAs(root, board) {
    var input = root.querySelector("#dp-board-person");
    var list = root.querySelector("#dp-board-people");
    var status = root.querySelector("[data-dp-person-status]");
    var banner = root.querySelector("[data-dp-viewing]");
    var label = root.querySelector("[data-dp-person-label]");
    var choose = root.querySelector("[data-dp-choose-person]");
    var stop = root.querySelector("[data-dp-view-as-stop]");
    var timer = null;
    var search = null;
    var requestNumber = 0;
    var viewNumber = 0;
    var rows = [];
    var active = -1;
    var selected = null;

    function highlight(index) {
      active = index;
      Array.from(list.children).forEach(function (option, i) {
        option.setAttribute("aria-selected", String(index === i));
      });
      if (index < 0) input.removeAttribute("aria-activedescendant");
      else input.setAttribute("aria-activedescendant", list.children[index].id);
    }

    function closeSearch() {
      requestNumber++;
      if (timer !== null) window.clearTimeout(timer);
      if (search) search.abort();
      timer = null;
      search = null;
      rows = [];
      list.replaceChildren();
      list.hidden = true;
      input.setAttribute("aria-expanded", "false");
      highlight(-1);
      status.textContent = "";
    }

    function showRows(data) {
      rows = data.end_users;
      list.replaceChildren();
      rows.forEach(function (row, index) {
        var option = root.ownerDocument.createElement("li");
        option.id = "dp-board-person-option-" + index;
        option.setAttribute("role", "option");
        option.textContent = row.display_value;
        list.appendChild(option);
      });
      list.hidden = rows.length === 0;
      input.setAttribute("aria-expanded", String(rows.length > 0));
      highlight(-1);
      status.textContent = data.truncated ? "More than 20 match. Keep typing." :
        rows.length === 0 ? "No match." : rows.length === 1 ? "1 match." : rows.length + " matches.";
    }

    async function find(term, number) {
      timer = null;
      search = new AbortController();
      try {
        var response = await window.fetch("/api/v1/dashboards/" + encodeURIComponent(board.id) + "/end-users/search", {
          method: "POST",
          credentials: "same-origin",
          headers: { "Content-Type": "application/json", "DP-CSRF-Token": window.DpCsrf.token() },
          body: JSON.stringify({ search: term, version: board.version }),
          signal: search.signal,
        });
        if (number !== requestNumber || window.DpSession.leaveIfSignedOut(response)) return;
        var data = await response.json();
        if (number !== requestNumber) return;
        if (response.ok) showRows(data);
        else status.textContent = (data.error && data.error.user_message) || "The lookup could not be completed.";
      } catch (error) {
        if (number === requestNumber) status.textContent = "The lookup could not be completed.";
      } finally {
        if (number === requestNumber) search = null;
      }
    }

    function pick(row) {
      closeSearch();
      input.value = "";
      input.focus();
      label.textContent = "Viewing as " + row.display_value;
      banner.hidden = false;
      choose.hidden = true;
      if (selected === row.value) return;
      selected = row.value;
      var number = ++viewNumber;
      function failed(error) {
        if (number === viewNumber) board.failure(error);
      }
      try {
        board.select(row.value).then(function () {
          if (number === viewNumber) board.ready();
        }, failed);
      } catch (error) {
        failed(error);
      }
    }

    function clear() {
      viewNumber++;
      selected = null;
      closeSearch();
      input.value = "";
      label.textContent = "";
      banner.hidden = true;
      choose.hidden = false;
    }

    board.listen(input, "input", function () {
      closeSearch();
      var term = input.value;
      if (Array.from(term).length < 2) return;
      var number = requestNumber;
      timer = window.setTimeout(function () { find(term, number); }, 250);
    });
    board.listen(input, "keydown", function (event) {
      if (event.key === "Escape") closeSearch();
      else if (event.key === "Enter" && active >= 0) pick(rows[active]);
      else if (event.key === "ArrowDown" && rows.length) highlight((active + 1) % rows.length);
      else if (event.key === "ArrowUp" && rows.length) highlight(active <= 0 ? rows.length - 1 : active - 1);
      else return;
      event.preventDefault();
    });
    board.listen(list, "click", function (event) {
      var index = Array.from(list.children).indexOf(event.target);
      if (index >= 0) pick(rows[index]);
    });
    board.listen(stop, "click", function () {
      clear();
      try {
        board.select(null).catch(board.failure);
      } catch (error) {
        board.failure(error);
      }
      input.focus();
    });
    input.disabled = false;
    return clear;
  }
  window.DashboardPageMount = mount;
  var main = document.getElementById("app-main");
  if (!window.DatapipelinesPageMountManaged && (!main || !main.querySelector("template[data-page-assets]"))) mount(main);
})();
