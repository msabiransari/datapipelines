/*
 * #1146 — the page's ONE answer to "has the session ended?" (ui-screens §5.1, the 401 bullet).
 *
 * An htmx request outside the API is answered `401` with `HX-Redirect`, and htmx navigates the
 * whole page itself (auth.md §8.2). Two kinds of request never get that header, and this file is
 * what moves the page for them:
 *
 *  - a script's own `fetch` — the pipeline editor's, the Schedules page's, the prepared navigation
 *    of a family link. Each calls `DpSession.leaveIfSignedOut(response)` on the answer before any
 *    other status handling and stops when it returns true. A `401` means the session ended. So
 *    does a request that was redirected to this origin's `/login` (a page `GET` with no session is
 *    answered `302 /login`, and `fetch` follows it): `?error=inactive` there lands on the inactive
 *    notice, anything else on the expired one.
 *  - an htmx request to the API (the API console's Unpublish), whose bytes never change: the
 *    `htmx:responseError` listener below sends a `401` there to the expired notice. It reads the
 *    status and nothing else; when the server did send `HX-Redirect`, htmx follows the header and
 *    never raises this event.
 *
 * The address assigned is always one of two constants. `response.url` is only COMPARED — same
 * origin, path exactly `/login`, `error` equal to `inactive` or not — never navigated to. A
 * deactivated account whose script call is refused `401` lands on the expired notice first; its
 * next sign-in attempt shows the inactive notice (the documented exception: no script parses an
 * error body to choose an address).
 *
 * Loaded once, in the `<head>` of layouts/default.html, so it exists before any page script runs
 * and lives across boosted navigation.
 */
(function () {
  "use strict";

  var EXPIRED = "/login?error=expired";
  var INACTIVE = "/login?error=inactive";
  var LOGIN_PATH = "/login";

  /** The landing for a redirected answer, or null when it did not end on this origin's /login. */
  function redirectLanding(response, origin) {
    var landed;
    try {
      landed = new URL(String(response.url), origin);
    } catch (e) {
      return null; // an address that cannot be read is not the login page
    }
    if (landed.origin !== origin || landed.pathname !== LOGIN_PATH) return null;
    return landed.searchParams.get("error") === "inactive" ? INACTIVE : EXPIRED;
  }

  /**
   * True — and the page is already leaving — when [response] says the session has ended; false,
   * with nothing assigned, for every other answer and for a missing one.
   */
  function leaveIfSignedOut(response) {
    if (!response) return false;
    var landing = null;
    if (response.status === 401) landing = EXPIRED;
    else if (response.redirected === true) landing = redirectLanding(response, window.location.origin);
    if (!landing) return false;
    window.location.assign(landing);
    return true;
  }

  /** D9: an htmx request answered 401 with no redirect header (only the API's answers). */
  function onResponseError(event) {
    var xhr = event && event.detail && event.detail.xhr;
    if (xhr && xhr.status === 401) window.location.assign(EXPIRED);
  }

  if (typeof document !== "undefined" && document && typeof document.addEventListener === "function") {
    document.addEventListener("htmx:responseError", onResponseError);
  }

  var api = { leaveIfSignedOut: leaveIfSignedOut };
  if (typeof module !== "undefined" && module.exports) module.exports = api; // node --test
  if (typeof window !== "undefined") window.DpSession = api;
})();
