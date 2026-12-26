import { pagePath } from "./tree/sidebar-state.mjs";
import { preparePage, mountPage } from "./page-assets.mjs";

// A family page or its overview (#556/#579–#582: the menu links /overview/<family>). An unmatched
// boosted GET carries no ticket, so a held response of it could still swap over a newer page.
const FAMILIES = /^\/(?:overview\/)?(?:pipelines|templates|dashboards|visualizations|parameter-sets)(?:\/|$)/;
// shell.js's busy pair (NAVIGATION_PREPARE_START/END): the bar counts a preparation like a request.
const PREPARE_START = "dp:navigation-prepare-start";
const PREPARE_END = "dp:navigation-prepare-end";
let generation = 0; let pending = null;
let finalPage = null;
function supersede() {
  generation += 1;
  pending?.abort();
  finalPage?.abort();
  finalPage = null;
}
let pendingHistoryVeto = null;
function releaseHistoryVeto() {
  pendingHistoryVeto?.removeAttribute("hx-history");
  pendingHistoryVeto = null;
}
function clearPage(anchor) {
  const main = document.getElementById("app-main");
  if (!main) return;
  // Clearing removes the section's history veto before htmx snapshots the outgoing URL.
  // Keep it on the swap target until the next document arrives so Back rechecks access.
  if (main.querySelector("[data-saved-pages]") && !main.hasAttribute("hx-history")) {
    main.setAttribute("hx-history", "false");
    pendingHistoryVeto = main;
  }
  // htmx requires the initiating anchor to remain connected until issueRequest.
  const keep = main.contains?.(anchor) ? anchor : null;
  if (keep) { keep.hidden = true; keep.removeAttribute("aria-current"); }
  main.replaceChildren(...(keep ? [keep] : []));
  document.body.dispatchEvent(new CustomEvent("dp:pages-clear"));
}
function pageFailure() {
  clearPage();
  notice(document.documentElement.dataset.pagesFailure);
}
function mountSample() {
  const frame = document.getElementById("app-main")?.querySelector("[data-saved-pages] iframe[data-saved-sample]");
  if (!frame || !frame.isConnected || !pagePath(location.pathname, document.documentElement.dataset.dpWorkspaceId)) return;
  const target = new URL(frame.dataset.savedSample, location.href);
  if (target.origin !== location.origin || target.pathname !== location.pathname + "/sample") return;
  frame.removeAttribute("data-saved-sample");
  frame.src = target.href;
}
const tickets = new WeakMap();
const requests = new WeakMap();
function notice(message) {
  let region = document.getElementById("dp-navigation-notice");
  if (!region) { region = document.createElement("div"); region.id = "dp-navigation-notice"; region.className = "ds-alert"; region.setAttribute("role", "alert"); document.getElementById("app-main")?.prepend(region); }
  region.textContent = message;
}

// htmx's documented asynchronous confirmation seam keeps its swap, focus and history ownership.
// A preparation GET validates the destination; the final boosted GET remains freshly authorized.
document.body.addEventListener("htmx:confirm", async event => {
  const detail = event.detail; const anchor = detail?.elt;
  const destinationURL = detail?.path ? new URL(detail.path, location.href) : null;
  if (detail?.verb !== "get" || anchor?.tagName !== "A" || destinationURL?.origin !== location.origin || !(FAMILIES.test(destinationURL.pathname) || pagePath(destinationURL.pathname, document.documentElement.dataset.dpWorkspaceId)) ||
      anchor.closest('[hx-boost="false"]')) return;
  event.preventDefault();
  supersede();
  const isPage = pagePath(destinationURL.pathname, document.documentElement.dataset.dpWorkspaceId);
  if (isPage) clearPage(anchor);
  const controller = new AbortController();
  pending = controller;
  const own = generation;
  document.body.dispatchEvent(new CustomEvent(PREPARE_START));
  try {
    const response = await fetch(detail.path, { signal: controller.signal, credentials: "same-origin", cache: "no-store", headers: { Accept: "text/html" } });
    if (own !== generation || controller.signal.aborted) return;
    if (window.DpSession.leaveIfSignedOut(response)) return;
    if (!response.ok || !response.headers.get("content-type")?.includes("text/html")) throw new Error("Could not open destination");
    const destination = new DOMParser().parseFromString(await response.text(), "text/html");
    const main = destination.getElementById("app-main");
    if (!main || destination.documentElement.dataset.dpWorkspaceId !== document.documentElement.dataset.dpWorkspaceId) throw new Error("Session or workspace changed. Reload to continue.");
    await preparePage(main, controller.signal);
    if (own !== generation || controller.signal.aborted) return;
    document.getElementById("dp-navigation-notice")?.remove();
    tickets.set(anchor, { own, isPage });
    detail.issueRequest(true);
  } catch (error) {
    if (own === generation && !controller.signal.aborted) {
      if (isPage) pageFailure(); else notice(error.message);
    }
  } finally {
    // After issueRequest: htmx's own request already holds the bar, so it never blinks off.
    document.body.dispatchEvent(new CustomEvent(PREPARE_END));
  }
});
document.body.addEventListener("htmx:beforeRequest", event => {
  const detail = event.detail;
  const ticket = tickets.get(detail?.elt);
  // Boosted navigation still targets body here; shell.js retargets it at beforeSwap.
  if (ticket === undefined && detail?.boosted) {
    supersede();
  }
  if (ticket && detail.xhr) {
    tickets.delete(detail.elt);
    requests.set(detail.xhr, ticket);
    if (ticket.isPage) finalPage = detail.xhr;
  }
});
document.body.addEventListener("htmx:beforeSwap", event => {
  const detail = event.detail;
  if (!detail?.boosted) return;
  const ticket = requests.get(detail.xhr);
  if (ticket && ticket.own !== generation) {
    detail.shouldSwap = false; event.preventDefault(); return;
  }
  if (!detail.shouldSwap || detail.isError) {
    if (ticket?.isPage) {
      detail.shouldSwap = false;
      event.preventDefault();
      if (!window.DpSession.leaveIfSignedOut(detail.xhr)) pageFailure();
    }
    return;
  }
  const destination = new DOMParser().parseFromString(detail.serverResponse, "text/html");
  if (!destination.getElementById("app-main") ||
      destination.documentElement.dataset.dpWorkspaceId !== document.documentElement.dataset.dpWorkspaceId) {
    detail.shouldSwap = false; event.preventDefault();
    if (ticket?.isPage) pageFailure(); else notice("Session or workspace changed. Reload to continue.");
  }
}, true);
document.body.addEventListener("htmx:afterSwap", event => {
  if (event.detail?.boosted) releaseHistoryVeto();
  const ticket = requests.get(event.detail?.xhr);
  if (ticket?.isPage && ticket.own === generation) {
    finalPage = null;
    mountSample();
  }
});
for (const name of ["htmx:sendError", "htmx:timeout"]) {
  document.body.addEventListener(name, event => {
    const ticket = requests.get(event.detail?.xhr);
    if (ticket?.isPage && ticket.own === generation) pageFailure();
  });
}
globalThis.addEventListener?.("popstate", supersede, true);
globalThis.addEventListener?.("pagehide", () => {
  supersede();
  if (document.getElementById("app-main")?.querySelector("[data-saved-pages]")) clearPage();
});
globalThis.addEventListener?.("pageshow", event => {
  if (event.persisted && pagePath(location.pathname, document.documentElement.dataset.dpWorkspaceId)) location.reload();
});
document.body.addEventListener("htmx:afterSettle", () => mountPage());
document.body.addEventListener("htmx:historyRestore", () => {
  releaseHistoryVeto();
  mountPage();
  mountSample();
});
mountPage();
mountSample();
