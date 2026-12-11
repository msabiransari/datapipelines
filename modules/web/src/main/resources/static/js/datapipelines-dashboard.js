/*
 * The Datapipelines dashboard client runtime (#10, the implementation spec's §10.1–§10.3; the design
 * record's §5.3–§5.6). One IIFE, ES2019, no dependencies: script evaluation registers
 * `window.DatapipelinesDashboard` and nothing else — the host calls `init` when its container and
 * adapter are ready.
 *
 * ## What the runtime owns
 * The four runtime routes' client half and NOTHING else: it never renders a chart (the adapters do),
 * never evaluates a parameter (the server does), never trusts a refresh id it did not mint, and never
 * lets a stale event touch the DOM. Host components make no dashboard network calls of their own
 * (record §5.5) — everything goes through here.
 *
 * ## Bootstrap (R22's four-step barrier)
 * validate the adapter and every occurrence's renderer → fetch the configuration → mount the layout and
 * await it → fetch the parameter state, render it and await it (an explicit no-op without a parameter
 * set) → mount the visualizations → invoke the initial actions. A failure at ANY step fails `ready`
 * before anything executes.
 *
 * ## Freshness (§5.3)
 * The latest refresh owns its targets PER INSTANCE. An event touches an occurrence only when its
 * `refresh_id` is that occurrence's owner; a finished old run cannot overwrite a newer view, and a
 * dashboard-level completion cannot clear an occurrence a newer run owns. Render acknowledgments and
 * completion frames pass through the same gate.
 *
 * ## The parameter lock (§5.6)
 * One gate per instance: while a parameter evaluation is pending, every action — button, programmatic,
 * initial — is refused, never queued. The lock carries an absolute deadline from
 * `timeouts.parameter_lock_seconds` that no response or host callback can extend; expiry publishes a
 * timeout outcome and releases the gate; a late response changes nothing and cannot unlock a newer
 * attempt.
 *
 * ## Transport
 * `fetch` POST + a streamed SSE read (native EventSource cannot send a JSON body), one stream per
 * refresh. Session mode sends cookies and the `DP-CSRF-Token` double-submit header on every POST;
 * proxy mode (`credentials: { proxyBaseUrl }`) sends the same paths under the proxy's base with
 * `credentials: "omit"` and NO csrf header — the proxy holds the key (the wire contract is documented
 * in dashboards.md and is what L5's reference proxy implements).
 *
 * ## Fixture mode (the visualization test preview, #353)
 * `server: { fixtures: { config, results } }` swaps the TRANSPORT and nothing else: the configuration
 * read answers `fixtures.config`, a refresh's stream answers one frame sequence per target from
 * `fixtures.results[name]` (stamped with the client's own refresh id, so the freshness gate judges it
 * exactly as a live refresh), and an abort answers at once. No `fetch` is issued in this mode — no
 * cookie, no csrf header, no `/api/v1` path — and init refuses `fixtures` beside a `baseUrl` or
 * `credentials`. The instance lifecycle, the adapters, the renderers and the layout are unchanged.
 */
(function () {
  "use strict";

  // #536 — how long a card keeps its green success border before the runtime settles it to ready
  // ("a few seconds", as long as the loud error accent below).
  var SUCCESS_SETTLE_MS = 3000;
  // #473 — how long a card keeps its loud error/abort accent before falling back to the quiet
  // issue border. The failure MESSAGE inside the card persists; only the loud border settles.
  var ERROR_ACCENT_MS = 3000;
  var MOUNTED_ATTRIBUTE = "data-datapipelines-dashboard";

  /** The occurrence states a parameter change marks stale (#542); error and abort keep their issue voice. */
  function carriesStaleMark(state) {
    return state === "in-progress" || state === "success" || state === "ready" || state === "no-data";
  }

  /** The adapter functions §10.3 requires — initialisation rejects an adapter missing any of them. */
  var REQUIRED_ADAPTER_FUNCTIONS = [
    "mountLayout",
    "mountVisualization",
    "renderParameters",
    "readSelections",
    "onEdit",
    "onCommit",
    "onAction",
    "renderData",
    "renderStatus",
    "notify",
    "resize",
    "dispose",
  ];

  /** #374 — the value-origin words the parameter form shows (record P26's `state.origin` wire values). */
  var ORIGIN_LABELS = {
    client: "your selection",
    default: "default",
    first: "first option",
    source: "from source",
    none: "no value",
  };

  /**
   * #1135 — a picker row error that carries no sentence: the embedded projection's fallback words
   * (RuntimeViews' EmbeddedParameterErrors.FALLBACK_SENTENCE), so a person never sees a bare code.
   */
  var PARAMETER_ERROR_FALLBACK =
    "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team.";

  /**
   * #473 — the card's failure sentences: fixed words for the wire's refresh-reason codes
   * (the runtime's reason catalogue), falling back to the code itself. A reason's raw
   * `message` is never rendered — the same rule the chip's text has always followed.
   */
  var STATUS_CODE_TEXT = {
    timeout: "The refresh took too long",
    budget_exceeded: "The refresh exceeded its data budget",
    source_unavailable: "A data source was unavailable",
    cancelled: "The refresh was cancelled",
    render_failed: "The visualization failed to render",
    aborted: "The refresh was stopped",
  };

  /**
   * #473 — a card's heading, first non-empty wins: the occurrence's authored
   * `presentation.title`, else the pinned visualization version's `display_name`,
   * else a renderer-level label from its stored config (the KPI's `label`), else
   * the occurrence name. The fallback exists so an unnamed card is never headless.
   */
  function cardHeading(occurrence) {
    var presentationTitle = occurrence && occurrence.presentation ? occurrence.presentation.title : null;
    if (presentationTitle && String(presentationTitle).trim()) return String(presentationTitle).trim();
    if (occurrence.display_name && String(occurrence.display_name).trim()) return String(occurrence.display_name).trim();
    var configLabel = occurrence && occurrence.config ? occurrence.config.label : null;
    if (configLabel && String(configLabel).trim()) return String(configLabel).trim();
    return occurrence.name;
  }

  /** #473 — a completion frame's per-target outcomes, reduced to the outcome WORDS (`ok`/`no-data`/`error`/`abort`). */
  function targetOutcomeSummary(targets) {
    var out = {};
    for (var name in targets) {
      if (Object.prototype.hasOwnProperty.call(targets, name)) {
        out[name] = targets[name] && targets[name].outcome ? String(targets[name].outcome) : "unknown";
      }
    }
    return out;
  }

  function isPlainObject(value) {
    return !!value && typeof value === "object" && !Array.isArray(value);
  }

  /** #369 — `"released"`, or the positive integer a draft preview names. Nothing else inits. */
  function isValidVersion(value) {
    if (value === "released") return true;
    return typeof value === "number" && isFinite(value) && value > 0 && value % 1 === 0;
  }

  function randomUuid() {
    var bytes = new Uint8Array(16);
    crypto.getRandomValues(bytes);
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    var hex = [];
    for (var i = 0; i < 256; i++) hex.push((i + 0x100).toString(16).substr(1));
    var out = "";
    for (var b = 0; b < 16; b++) {
      if (b === 4 || b === 6 || b === 8 || b === 10) out += "-";
      out += hex[bytes[b]];
    }
    return out;
  }

  function nowMillis() {
    return Date.now();
  }

  /** The canonical key of a wire value: option identity is the TYPED JSON value, never a DOM string. */
  function wireKey(value) {
    return JSON.stringify(value === undefined ? null : value);
  }

  /**
   * A free (INPUT) control's typed read: the DOM string is parsed toward the parameter's wire type
   * and an unparsable text travels AS TEXT — the server's validator (P28) is the authority and its
   * error lands on the row. BIGINTEGER/BIGDECIMAL travel as strings by wire contract. A BOOLEAN
   * INPUT never reaches this reader: its tri-state select is read in its own branch (null stays
   * null — a two-state read would conflate the unresolved value with false).
   */
  function typedInputRead(type, control) {
    return function () {
      var text = typeof control.value === "string" ? control.value : "";
      if (text === "") return null;
      if (type === "INTEGER" || type === "DECIMAL") {
        var parsed = Number(text);
        return text.trim() !== "" && isFinite(parsed) ? parsed : text;
      }
      return text; // STRING, DATE, TIME, TIMESTAMP, BINARY, BIGINTEGER, BIGDECIMAL
    };
  }

  /**
   * The runtime's one error type. `code` is a stable reason code (a `dashboard.*` wire code where one
   * exists); `retryable` says whether a Retry control makes sense; `details` carries paths — never
   * values (the 286/298 rule).
   */
  function DashboardError(code, message, details) {
    var error = new Error(message);
    error.name = "DashboardError";
    error.code = code;
    error.retryable = !!(details && details.retryable);
    error.details = details || {};
    return error;
  }

  function isDashboardError(value) {
    return !!value && value.name === "DashboardError";
  }

  // host-seam:begin
  /**
   * The client's ONE seam to the outside world (D1–D16): every request, reload, number/date format,
   * diagnostic line, link, frame and resize observer goes through here, so a host may provide its own
   * for each. The guard (`dashboard-host-seam-guard.test.mjs`) fails on a direct use of any of those
   * globals OUTSIDE this section. `host` is the init option (a plain object); `container` supplies the
   * element's own document and window (D14: the client works inside a frame it was not loaded in).
   *
   * The members are REC §4.3: `credentials`, `requestHeaders(request)`, `fetch(url, init)`,
   * `onSessionEnded(info)`, `reload()`, `locale`, `timeZone`, `formatNumber(value, spec)`,
   * `formatDate(value, spec)`, `onNotification(notification)`, `log(entry)`, `openLink(url, info)`.
   */
  var HOST_MEMBERS = [
    "credentials",
    "requestHeaders",
    "fetch",
    "onSessionEnded",
    "reload",
    "locale",
    "timeZone",
    "formatNumber",
    "formatDate",
    "onNotification",
    "log",
    "openLink",
  ];

  function hostSeam(host, container) {
    // R4 — the members are READ ONCE, here, at construction: a host that mutates its object after
    // `init` returns changes nothing the client already captured. The snapshot is a plain copy, so
    // every member below reads the value that was validated at init, never a later one.
    var hostObj = {};
    if (isPlainObject(host)) {
      for (var key in host) {
        if (Object.prototype.hasOwnProperty.call(host, key)) hostObj[key] = host[key];
      }
    }
    var ownerDoc =
      container && container.ownerDocument
        ? container.ownerDocument
        : typeof document !== "undefined"
          ? document
          : null;
    var ownerWindow = (ownerDoc && ownerDoc.defaultView) || (typeof window !== "undefined" ? window : null);

    // The locale and time zone. Absent, they stay undefined so `toLocale*` falls back to the browser's
    // own language and time zone — exactly the text today's files write (D2a).
    var locale = hostObj && typeof hostObj.locale === "string" && hostObj.locale !== "" ? hostObj.locale : undefined;
    var timeZone = hostObj && typeof hostObj.timeZone === "string" && hostObj.timeZone !== "" ? hostObj.timeZone : undefined;

    // D7 — a locale or time zone the browser refuses is init.invalid naming the member.
    if (locale) {
      try {
        new Intl.DateTimeFormat(locale);
      } catch (e) {
        throw DashboardError("init.invalid", "host.locale is not a language this browser reads", { member: "locale" });
      }
    }
    if (timeZone) {
      try {
        new Intl.DateTimeFormat(undefined, { timeZone: timeZone });
      } catch (e) {
        throw DashboardError("init.invalid", "host.timeZone is not a time zone this browser reads", { member: "timeZone" });
      }
    }

    // ---- log (D2b): where the client writes a diagnostic line today ----
    function log(entry) {
      if (typeof hostObj.log === "function") {
        // C1 — a throwing or rejecting log falls back to the console for THAT entry, so the
        // diagnostic is never lost, and warns once per instance.
        runHostHook(
          "log",
          function () {
            return hostObj.log(entry);
          },
          function () {
            defaultLog(entry);
          },
        );
        return;
      }
      defaultLog(entry);
    }

    function defaultLog(entry) {
      var level = entry && entry.level;
      var fn = level === "warn" ? "warn" : level === "error" ? "error" : "log";
      if (typeof console !== "undefined" && console && typeof console[fn] === "function") {
        try {
          console[fn](entry);
        } catch (e) {
          /* isolated */
        }
      }
    }

    var failedHooks = {};
    /** C1 — one `host.hook_failed` warning per hook per instance, written to the DEFAULT console. */
    function warnHookFailed(name) {
      if (failedHooks[name]) return;
      failedHooks[name] = true;
      if (typeof console !== "undefined" && console && typeof console.warn === "function") {
        try {
          console.warn({ level: "warn", code: "host.hook_failed", message: "the host hook '" + name + "' failed" });
        } catch (e) {
          /* isolated */
        }
      }
    }

    /** R4 — the marker a synchronously-throwing host callback returns, so a caller tells "threw" from "returned undefined". */
    var HOOK_THREW = {};

    /** Runs a default ([fallback]) in isolation: a default that throws must not throw into the runtime. */
    function runDefault(fallback) {
      if (typeof fallback !== "function") return;
      try {
        fallback();
      } catch (e) {
        /* isolated */
      }
    }

    /**
     * C1 — runs the host callback [name] once. A synchronous throw, OR a returned thenable that
     * rejects, warns once per hook per instance (`host.hook_failed`) and runs [fallback], the
     * documented default, for THAT call (no fallback = the default is no action). A rejection is
     * always handled here, so no rejected host promise escapes unhandled — the synchronous
     * `try/catch` cannot see an async rejection. Returns the callback's value, or [HOOK_THREW].
     */
    function runHostHook(name, fn, fallback) {
      var result;
      try {
        result = fn();
      } catch (e) {
        warnHookFailed(name);
        runDefault(fallback);
        return HOOK_THREW;
      }
      if (result && (typeof result === "object" || typeof result === "function")) {
        var then;
        try {
          then = result.then;
        } catch (e) {
          warnHookFailed(name);
          runDefault(fallback);
          return HOOK_THREW;
        }
        if (typeof then === "function") {
          Promise.resolve(result).then(null, function () {
            warnHookFailed(name);
            runDefault(fallback);
          });
        }
      }
      return result;
    }

    // ---- the default number/date formatters (host absent): exactly today's text ----
    function defaultFormatNumber(value, spec) {
      var style = spec && spec.style;
      if (style === "integer") return Math.round(Number(value)).toLocaleString(locale);
      if (style === "percent") return (Number(value) * 100).toLocaleString(locale) + "%";
      if (style === "currency") {
        return Number(value).toLocaleString(locale, { style: "currency", currency: (spec && spec.currency) || "USD" });
      }
      return Number(value).toLocaleString(locale);
    }

    var DATE_ONLY = /^(\d{4})-(\d{2})-(\d{2})$/;
    function dateOnlyDay(value) {
      var match = typeof value === "string" ? DATE_ONLY.exec(value) : null;
      if (!match) return null;
      var year = Number(match[1]);
      var month = Number(match[2]) - 1;
      var day = Number(match[3]);
      var date = new Date(0);
      date.setUTCFullYear(year, month, day);
      if (date.getUTCFullYear() !== year || date.getUTCMonth() !== month || date.getUTCDate() !== day) return null;
      return date;
    }

    function defaultFormatDate(value, spec) {
      var style = spec && spec.style;
      if (style === "datetime") {
        // R3 — an INSTANT is formatted in the host's time zone (an absent time zone is the
        // browser's own, exactly today's text). A calendar date below is its own day in UTC, never moved.
        return timeZone
          ? new Date(value).toLocaleString(locale, { timeZone: timeZone })
          : new Date(value).toLocaleString(locale);
      }
      var only = dateOnlyDay(value);
      if (only) return only.toLocaleDateString(locale, { timeZone: "UTC" });
      if (timeZone) return new Date(value).toLocaleDateString(locale, { timeZone: timeZone });
      return new Date(value).toLocaleDateString(locale);
    }

    function formatNumber(value, spec) {
      if (typeof hostObj.formatNumber === "function") {
        // C1 — a throw, a non-string (a promise included: a format is synchronous) or a rejection
        // uses the default for this call and warns once; the default is applied here, synchronously,
        // so the rejection handler has no second default to run.
        var text = runHostHook(
          "formatNumber",
          function () {
            return hostObj.formatNumber(value, spec);
          },
          null,
        );
        if (text !== HOOK_THREW && typeof text === "string") return text;
        warnHookFailed("formatNumber");
      }
      return defaultFormatNumber(value, spec);
    }

    function formatDate(value, spec) {
      if (typeof hostObj.formatDate === "function") {
        // C1 — a throw, a non-string (a promise included: a format is synchronous) or a rejection
        // uses the default for this call and warns once; the default is applied here, synchronously,
        // so the rejection handler has no second default to run.
        var text = runHostHook(
          "formatDate",
          function () {
            return hostObj.formatDate(value, spec);
          },
          null,
        );
        if (text !== HOOK_THREW && typeof text === "string") return text;
        warnHookFailed("formatDate");
      }
      return defaultFormatDate(value, spec);
    }

    // ---- reload ----
    function reload() {
      if (typeof hostObj.reload === "function") {
        // C1 — a throw, or a rejection of the promise it returns, reloads the browser's way for
        // this call (the documented default) and warns once.
        runHostHook(
          "reload",
          function () {
            return hostObj.reload();
          },
          defaultReload,
        );
        return;
      }
      defaultReload();
    }

    function defaultReload() {
      if (typeof location !== "undefined" && location && typeof location.reload === "function") location.reload();
    }

    // ---- openLink (D15): the client draws no link today; the hook exists so the first one cannot bypass the host ----
    function openLink(url, info) {
      if (typeof hostObj.openLink === "function") {
        // C1 — a throw or a rejection follows the link the default way for this call and warns once.
        runHostHook(
          "openLink",
          function () {
            return hostObj.openLink(url, info);
          },
          function () {
            defaultOpenLink(url, info);
          },
        );
        return;
      }
      defaultOpenLink(url, info);
    }

    function defaultOpenLink(url, info) {
      var win = ownerWindow;
      var newTab = info && info.newTab === true;
      if (newTab && win && typeof win.open === "function") {
        win.open(url, "_blank", "noopener");
        return;
      }
      if (typeof location !== "undefined" && location && typeof location.assign === "function") location.assign(url);
    }

    // ---- notify (D16): `host.onNotification` and `options.onNotification` are one hook; both given is init.invalid ----
    // `legacy` is `options.onNotification`, the hook's second name: at most one of the two exists
    // (init refuses both), and either fails the same way. C1 — the default is no action, so a throw
    // or a rejection only warns, once per instance, under the hook's name `onNotification`.
    function notify(notification, legacy) {
      var hook =
        typeof hostObj.onNotification === "function"
          ? hostObj.onNotification
          : typeof legacy === "function"
            ? legacy
            : null;
      if (!hook) return;
      runHostHook(
        "onNotification",
        function () {
          return hook(notification);
        },
        null,
      );
    }

    // ---- frames and resize observers (D14), from the container's own window ----
    function frame(callback) {
      if (ownerWindow && typeof ownerWindow.requestAnimationFrame === "function") {
        ownerWindow.requestAnimationFrame(callback);
        return;
      }
      setTimeout(callback, 0);
    }

    function observeResize(target, callback) {
      var ResizeObserverType = ownerWindow && ownerWindow.ResizeObserver;
      if (typeof ResizeObserverType === "function") return new ResizeObserverType(callback);
      return null;
    }

    // ---- send: the one request path (D3–D5) ----
    function makeHeaderRefused(name) {
      return DashboardError("host.header_refused", "the host asked to set a header the client will not send", {
        header: name,
      });
    }

    function makeHookFailed(name) {
      return DashboardError("host.hook_failed", "the host hook '" + name + "' failed", { hook: name });
    }

    function readCsrfCookie() {
      if (typeof document === "undefined" || !document) return "";
      var source = document.cookie || "";
      var match = source.match(/(?:^|;\s*)dp_csrf=([^;]*)/);
      if (!match) return "";
      try {
        return decodeURIComponent(match[1]);
      } catch (e) {
        return match[1];
      }
    }

    /** Calls [fn]; a throw or a rejection becomes `host.hook_failed` naming [name]. */
    function callHook(name, fn) {
      var result;
      try {
        result = fn();
      } catch (e) {
        return Promise.reject(makeHookFailed(name));
      }
      return Promise.resolve(result).then(
        function (value) {
          return value;
        },
        function () {
          throw makeHookFailed(name);
        },
      );
    }

    function callFetch(url, init, stream) {
      if (typeof hostObj.fetch !== "function") {
        if (typeof fetch === "function") return fetch(url, init);
        return Promise.reject(DashboardError("transport.network", "no fetch is available to this page"));
      }
      return callHook("fetch", function () {
        return hostObj.fetch(url, init);
      }).then(function (resolved) {
        // R4 — a host-provided fetch is validated at the boundary: an answer that is not an object
        // with a readable `text` (every route reads `text()`), or a stream without a readable body,
        // fails the request with host.hook_failed naming `fetch` — never a downstream TypeError.
        if (!resolved || typeof resolved !== "object") throw makeHookFailed("fetch");
        if (typeof resolved.text !== "function") throw makeHookFailed("fetch");
        if (stream && (!resolved.body || typeof resolved.body.getReader !== "function")) throw makeHookFailed("fetch");
        return resolved;
      });
    }

    /**
     * Builds and sends ONE request. `baseInit` carries the client's own headers, body, signal and
     * keepalive; the seam adds credentials (session: the CSRF cookie; relay: [relayCredentials]),
     * merges `requestHeaders`'s result (a `dp-`/`Accept`/`Content-Type` name, or a non-string value,
     * refuses the request with `host.header_refused` — nothing is sent), then calls `host.fetch` or the
     * browser's fetch. `kind` is `config`, `parameters`, `refresh` or `abort`.
     */
    function send(kind, url, baseInit, opts) {
      var headers = {};
      var base = (baseInit && baseInit.headers) || {};
      for (var k in base) {
        if (Object.prototype.hasOwnProperty.call(base, k)) headers[k] = base[k];
      }
      var credentials;
      if (opts && opts.session) {
        credentials = "same-origin";
        if (baseInit && (baseInit.method === "POST" || baseInit.method === "PUT")) headers["DP-CSRF-Token"] = readCsrfCookie();
      } else {
        credentials = typeof hostObj.credentials === "string" ? hostObj.credentials : "same-origin";
      }
      var init = { method: baseInit && baseInit.method, headers: headers, credentials: credentials };
      if (baseInit && baseInit.body !== undefined) init.body = baseInit.body;
      if (baseInit && baseInit.signal !== undefined) init.signal = baseInit.signal;
      if (baseInit && baseInit.keepalive !== undefined) init.keepalive = baseInit.keepalive;

      var requestInfo = { kind: kind, method: init.method, url: url };
      // R1 — the caller's admission, asked IMMEDIATELY before the sender is called: a request whose
      // lifecycle attempt ended while it waited (on the header hook, or a microtask) is refused with
      // the caller's error, and nothing is sent.
      var admit = opts && typeof opts.admit === "function" ? opts.admit : null;
      function admittedFetch() {
        var refusal = admit ? admit() : null;
        if (refusal) return Promise.reject(refusal);
        return callFetch(url, init, opts && opts.stream === true);
      }
      if (typeof hostObj.requestHeaders !== "function") return admittedFetch();
      return callHook("requestHeaders", function () {
        return hostObj.requestHeaders(requestInfo);
      }).then(function (extra) {
        if (!extra || typeof extra !== "object" || Array.isArray(extra)) throw makeHookFailed("requestHeaders");
        if (extra) {
          for (var name in extra) {
            if (!Object.prototype.hasOwnProperty.call(extra, name)) continue;
            var lower = String(name).toLowerCase();
            var value = extra[name];
            if (lower.indexOf("dp-") === 0 || lower === "accept" || lower === "content-type") {
              throw makeHeaderRefused(name);
            }
            if (typeof value !== "string") throw makeHeaderRefused(name);
            headers[name] = value;
          }
        }
        return admittedFetch();
      });
    }

    /** D9 — the sign-in ended: the host's hook if present; else the runtime publishes the default. */
    function sessionEnded(info) {
      // C1 — the default (the `host.session_ended` notification) is ALWAYS published by the
      // runtime beside the hook, so a throw or a rejection only warns, once per instance.
      if (typeof hostObj.onSessionEnded === "function") {
        var result = runHostHook(
          "onSessionEnded",
          function () {
            return hostObj.onSessionEnded(info);
          },
          null,
        );
        return result !== HOOK_THREW;
      }
      return false;
    }

    return {
      send: send,
      sessionEnded: sessionEnded,
      reload: reload,
      formatNumber: formatNumber,
      formatDate: formatDate,
      notify: notify,
      openLink: openLink,
      log: log,
      frame: frame,
      observeResize: observeResize,
      _proxyCredentials: function () {
        return typeof hostObj.credentials === "string" ? hostObj.credentials : "same-origin";
      },
      _hasHostNotification: typeof hostObj.onNotification === "function",
    };
  }
  // host-seam:end

  /**
   * D2 — the `host` option's shape, read once at init. An unknown member is refused with `init.invalid`
   * naming it (a misspelt hook must not be silently ignored), and so is a wrong type. `credentials`
   * applies to proxy mode only (D3).
   */
  function validateHost(host, sessionMode) {
    if (host === undefined || host === null) return {};
    if (!isPlainObject(host)) throw DashboardError("init.invalid", "host must be an object", { member: "host" });
    // Capture once BEFORE validation: accessors must not supply one value to validation and another
    // to the seam. Both public entry points use this validated snapshot, including the alias check.
    var supplied = host;
    host = {};
    for (var key in supplied) {
      if (Object.prototype.hasOwnProperty.call(supplied, key)) {
        if (HOST_MEMBERS.indexOf(key) === -1) {
          throw DashboardError("init.invalid", "unknown host option '" + key + "'", { member: key });
        }
        host[key] = supplied[key];
      }
    }
    var value = host.credentials;
    if (value !== undefined) {
      if (sessionMode) {
        throw DashboardError("init.invalid", "host.credentials applies to proxy mode only", { member: "credentials" });
      }
      if (value !== "same-origin" && value !== "include" && value !== "omit") {
        throw DashboardError("init.invalid", "host.credentials is 'same-origin', 'include' or 'omit'", { member: "credentials" });
      }
    }
    var fnMembers = [
      "requestHeaders",
      "fetch",
      "onSessionEnded",
      "reload",
      "formatNumber",
      "formatDate",
      "onNotification",
      "log",
      "openLink",
    ];
    for (var i = 0; i < fnMembers.length; i++) {
      var name = fnMembers[i];
      if (host[name] !== undefined && typeof host[name] !== "function") {
        throw DashboardError("init.invalid", "host." + name + " must be a function", { member: name });
      }
    }
    if (host.locale !== undefined && typeof host.locale !== "string") {
      throw DashboardError("init.invalid", "host.locale must be a string", { member: "locale" });
    }
    if (host.timeZone !== undefined && typeof host.timeZone !== "string") {
      throw DashboardError("init.invalid", "host.timeZone must be a string", { member: "timeZone" });
    }
    return host;
  }

  /** Settles with `promise` inside `ms`, else rejects with `errorFactory()` — the deadline never extends. */
  function withDeadline(promise, ms, errorFactory) {
    return new Promise(function (resolve, reject) {
      var timer = setTimeout(function () {
        reject(errorFactory());
      }, ms);
      promise.then(
        function (value) {
          clearTimeout(timer);
          resolve(value);
        },
        function (reason) {
          clearTimeout(timer);
          reject(reason);
        },
      );
    });
  }

  /**
   * The SSE line protocol over a fetch body: `event:` + `id:` + `data:` frames separated by blank
   * lines, `:` comment lines carrying `heartbeat` and `revoked`. Partial chunks are buffered; a frame
   * is emitted only whole.
   */
  function SseParser(onFrame, onComment) {
    var buffer = "";
    function dispatch(raw) {
      var event = "message";
      var data = "";
      var lines = raw.split("\n");
      for (var i = 0; i < lines.length; i++) {
        var line = lines[i];
        if (line.charAt(0) === ":") {
          if (onComment) onComment(line.slice(1).replace(/^ /, ""));
          continue;
        }
        if (line.indexOf("event:") === 0) event = line.slice(6).replace(/^ /, "");
        else if (line.indexOf("data:") === 0) data += (data ? "\n" : "") + line.slice(5).replace(/^ /, "");
      }
      if (data !== "") {
        try {
          onFrame(event, JSON.parse(data));
        } catch (e) {
          // A frame that is not JSON is dropped whole — never half a frame; the stream's own end
          // and the deadlines surface the fault.
        }
      }
    }
    return {
      push: function (chunk) {
        buffer += chunk;
        var index;
        while ((index = buffer.indexOf("\n\n")) !== -1) {
          dispatch(buffer.slice(0, index));
          buffer = buffer.slice(index + 2);
        }
      },
    };
  }

  /**
   * One mounted dashboard. Everything below is instance-scoped: two instances share no state, no
   * ownership map and no DOM (record acceptance 1).
   */
  function DashboardInstance(initOptions, env) {
    this._init = {
      container: initOptions.container,
      parametersContainer: initOptions.parametersContainer,
      dashboard: initOptions.dashboard,
      parameterSet: initOptions.parameterSet,
    };
    this._env = env;
    this._seam = env.seam;
    this._disposed = false;
    this._bootstrapped = false;
    this._instanceId = env.uuid();
    this._adapter = initOptions.adapter;
    this._adapterFactory = initOptions.adapterFactory;
    this._mountRoots = null;
    this._endUserId = initOptions.endUserId;
    this._identityStopped = false;
    this._settlePick = null;
    this._requests = new Set();
    this._server = initOptions.server;
    this._fixtures = initOptions.server.fixtures || null;
    this._options = initOptions.options || {};
    this._config = null;
    this._parameters = null;
    this._baseline = null;
    this._lock = null;
    // #548 — the action availability last handed to the adapter; undefined until the first publish.
    this._gatePublished = undefined;
    // #374 — the parameters-only entry (initParameters): a parameter SET is evaluated by id and version, with no
    // dashboard configuration behind it. `_generation` numbers every attempt so a superseded one is nameable.
    this._parametersOnly = false;
    this._generation = 0;
    // #550 — numbers the commits that mark occurrences stale; a refresh records the number it was sent
    // under, so the freshness gate can tell a refresh for an older selection from one for the current.
    this._selectionGeneration = 0;
    this._refreshes = {};
    this._streams = {};
    this._occurrences = {};
    this._notifications = {};
    this._callbacks = { edit: [], commit: [], action: [] };
    this._suspended = false;
    this._retrying = null;
    // R1 — the lifecycle EPOCH: every suspension and the disposal start a new one. A continuation
    // (a held answer, a header hook, a renderer handle, a bootstrap step) records the epoch it began
    // in and is admitted only while that epoch is current, so an attempt from before a retry can
    // never resume work after it, whatever the booleans say by then.
    this._epoch = 0;
    // R1 — settles the in-flight recovery when a suspension or the disposal abandons it, without
    // waiting for the transport it is held on.
    this._cancelRecovery = null;
    // D9 — an explicit recovery re-bootstraps; the flag tells the bootstrap to restart one refresh
    // for a button-only board (no initial action) that a suspension interrupted.
    this._recovering = false;
    // D9 — the session-ended callback and its expiry notification fire ONCE per instance, however
    // many 401s arrive across a suspension and its retries.
    this._sessionEndedPublished = false;
    // D9 — the stable `ready`: one deferred, created once, so the reference a caller takes
    // immediately after init is the promise the retry resolves and the disposal rejects.
    this._ready = null;
    this._readyCompleted = false;
    this._readyResolve = null;
    this._readyReject = null;
    // D9 — whether the layout (step 2) is already mounted, so a recovery re-bootstrap never mounts it twice.
    this._layoutMounted = false;
    this._pagehideHandler = null;
    this._pagehideTarget = null;
    this._registerPagehide();
  }

  /** D9 — the one deferred `ready`; resolved by a completed bootstrap, rejected by disposal. */
  DashboardInstance.prototype._ensureReady = function () {
    if (this._ready) return this._ready;
    var self = this;
    this._ready = new Promise(function (resolve, reject) {
      self._readyResolve = resolve;
      self._readyReject = reject;
    });
    // `ready` is the instance's own lifecycle signal; a caller that never awaits it must not trip an
    // unhandled rejection, so the lifecycle rejection is marked handled here (an awaiting caller still
    // receives it — a `.catch` here returns a NEW promise, it does not settle the original).
    this._ready.catch(function () {});
    return this._ready;
  };

  DashboardInstance.prototype._resolveReady = function () {
    this._readyCompleted = true;
    if (this._readyResolve) this._readyResolve(undefined);
  };

  DashboardInstance.prototype._rejectReady = function (error) {
    if (this._readyReject) this._readyReject(error);
  };

  /** D13 — one `pagehide` listener per instance, on the container's own window. */
  DashboardInstance.prototype._registerPagehide = function () {
    var container = this._init.container;
    var doc = container && container.ownerDocument ? container.ownerDocument : null;
    var win = (doc && doc.defaultView) || null;
    if (!win || typeof win.addEventListener !== "function") return;
    var self = this;
    var handler = function (event) {
      if (event && event.persisted === true) return; // kept for return (bfcache): no abort
      self._pagehideAbort();
    };
    this._pagehideHandler = handler;
    this._pagehideTarget = win;
    win.addEventListener("pagehide", handler);
  };

  /** D13 — the page is leaving for good: abort every running refresh with `keepalive`, never dispose. */
  DashboardInstance.prototype._pagehideAbort = function () {
    var self = this;
    // D9 — no sends while the session is suspended: its streams are already closed and its refreshes
    // are dead, so nothing is aborted.
    if (this._suspended) return;
    var refreshIds = Object.keys(this._refreshes);
    for (var i = 0; i < refreshIds.length; i++) {
      var refresh = this._refreshes[refreshIds[i]];
      if (!refresh.ended) {
        self._callEvenDisposed(self._abortPath(refresh.id), { instance_id: self._instanceId }, undefined, true).catch(function () {});
      }
    }
  };

  DashboardInstance.prototype._unregisterPagehide = function () {
    if (this._pagehideTarget && this._pagehideHandler && typeof this._pagehideTarget.removeEventListener === "function") {
      this._pagehideTarget.removeEventListener("pagehide", this._pagehideHandler);
    }
    this._pagehideHandler = null;
    this._pagehideTarget = null;
  };

  DashboardInstance.prototype._fail = function (code, message, details) {
    return DashboardError(code, message, details);
  };

  /** §10.2: resolves after the four-step barrier; rejects with the failing step's error. */
  Object.defineProperty(DashboardInstance.prototype, "ready", {
    get: function () {
      return this._ready || Promise.reject(this._fail("dashboard.disposed", "the instance is disposed"));
    },
  });

  /** Proxy mode swaps the base and drops the credential machinery (dashboards.md, the wire contract). */
  DashboardInstance.prototype._proxyMode = function () {
    return isPlainObject(this._server.credentials);
  };

  DashboardInstance.prototype._baseUrl = function () {
    var base = this._proxyMode() ? this._server.credentials.proxyBaseUrl : this._server.baseUrl;
    return String(base || "").replace(/\/$/, "");
  };

  // #369 — the draft preview's named version: `"released"` (or nothing) rides no query; a
  // positive integer rides `?version=N` on EVERY runtime path this instance builds.
  DashboardInstance.prototype._versionQuery = function () {
    var version = this._init.dashboard.version;
    return typeof version === "number" && isFinite(version) && version > 0 && version % 1 === 0
      ? "?version=" + version
      : "";
  };

  /** The controller's ONE runtime segment: /api/v1/dashboards/{id}/runtime/<segment> (+ ?version=N). */
  DashboardInstance.prototype._runtimePath = function (segment) {
    return "/api/v1/dashboards/" + encodeURIComponent(this._init.dashboard.id) + "/runtime/" + segment + this._versionQuery();
  };

  DashboardInstance.prototype._configPath = function () {
    return this._runtimePath("config");
  };

  DashboardInstance.prototype._parametersPath = function () {
    return this._runtimePath("parameters");
  };

  /** #383 — the parameters-only instance's stream route: the OBSERVED evaluation (rest-api §21.5). */
  DashboardInstance.prototype._parameterSetEvaluationsPath = function () {
    return "/api/v1/parameter-sets/" + encodeURIComponent(this._init.parameterSet.id) + "/evaluations";
  };

  /**
   * The stream route. The board refreshes ride the dashboard runtime's visualization stream; a parameters-only
   * instance streams the OBSERVED evaluation instead — the same decision `_parametersPath` makes, in the same
   * place, so the route choice lives with the other route choices and `_openStream`'s one caller is untouched.
   */
  DashboardInstance.prototype._streamPath = function () {
    if (this._parametersOnly) return this._parameterSetEvaluationsPath();
    return this._runtimePath("visualizations");
  };

  DashboardInstance.prototype._abortPath = function (refreshId) {
    return this._runtimePath("refreshes/" + encodeURIComponent(refreshId) + "/abort");
  };

  DashboardInstance.prototype._renderTimeoutMs = function () {
    var option = this._options.renderTimeoutMs;
    var fromServer = this._config && this._config.timeouts ? this._config.timeouts.render_seconds : null;
    if (typeof option === "number" && option > 0) return option;
    return fromServer ? fromServer * 1000 : 20000;
  };

  /** The one fetch the runtime issues (§5.1: fetch POST; GET for the config). */
  DashboardInstance.prototype._call = function (path, body, accept) {
    if (this._disposed) return Promise.reject(this._fail("dashboard.disposed", "the instance is disposed"));
    if (this._suspended) return Promise.reject(this._fail("session.ended", "the session ended; recover before sending"));
    return this._callEvenDisposed(path, body, accept);
  };

  /** R1 — whether a continuation that began in [epoch] may still act: not disposed, not suspended, same epoch. */
  DashboardInstance.prototype._live = function (epoch) {
    return !this._disposed && !this._suspended && this._epoch === epoch;
  };

  /** R1 — a new lifecycle epoch: every continuation of the previous one is obsolete from here. */
  DashboardInstance.prototype._endEpoch = function (error) {
    this._epoch++;
    this._settleRecovery();
    if (this._settlePick) this._settlePick(error);
  };

  /**
   * R1 — the in-flight recovery is abandoned (a suspension or the disposal): its promise settles NOW
   * (fulfilled: the abandoned attempt is not a failure the caller must handle), its flags clear, and
   * the bootstrap it started is left to discover the new epoch at its next admission point.
   */
  DashboardInstance.prototype._settleRecovery = function () {
    var cancel = this._cancelRecovery;
    this._cancelRecovery = null;
    this._retrying = null;
    this._recovering = false;
    if (cancel) cancel();
  };

  /** D9 — a 401 on config, parameters, refresh or abort suspends the instance exactly once. */
  DashboardInstance.prototype._suspendSession = function (error, kind) {
    if (this._disposed || this._suspended) return;
    this._suspended = true;
    this._endEpoch(error);
    if (this._adapterFactory) this._retireMount(false);
    var streamIds = Object.keys(this._streams);
    for (var i = 0; i < streamIds.length; i++) this._streams[streamIds[i]].close();
    // D9 — every running refresh is dead: its stream is closed and its abort must never be sent.
    var refreshIds = Object.keys(this._refreshes);
    for (var r = 0; r < refreshIds.length; r++) {
      var refresh = this._refreshes[refreshIds[r]];
      if (!refresh.ended) refresh.ended = true;
    }
    // D9 — invalidate the outstanding parameter attempt: a response held across the 401 must never
    // mount, render or commit (the lock is released and the attempt finished here, so its late
    // success passes no admission point). A parameters-only attempt whose stream was cut here must
    // SETTLE: the bootstrap/recovery awaiting it would otherwise hang on a promise nobody rejects.
    if (this._lock) {
      var lock = this._lock;
      lock.finished = true;
      this._clearLockTimer(lock);
      this._closeParameterStream(lock, "suspended");
      if (lock.reject) {
        lock.reject(this._fail("session.ended", "the session ended; recover before sending"));
      }
      this._setGate({ _lock: null }, false);
    }
    var names = Object.keys(this._occurrences);
    for (var n = 0; n < names.length; n++) {
      var occurrence = this._occurrences[names[n]];
      if (occurrence && carriesStaleMark(occurrence.status)) {
        occurrence.stale = true;
        this._renderOccurrenceStatus(names[n], { state: occurrence.status, stale: true, reason: null, refreshId: null });
      }
    }
    // The action gate is CLOSED while suspended: refresh, reset and every action refuse to send.
    this._setGate({}, true);
    var info = { status: 401, code: error && error.code, kind: kind || null };
    // D9 — one session-ended callback AND one deduplicated expiry notification, ONCE per instance
    // (however many 401s arrive across a suspension and its retries); a custom onSessionEnded adds
    // its own side effect, it never replaces the notification.
    if (!this._sessionEndedPublished) {
      this._sessionEndedPublished = true;
      if (this._seam) this._seam.sessionEnded(info);
      this._publishNotification({
        scope: "session",
        severity: "error",
        code: "host.session_ended",
        message: "the session ended; sign in again and retry",
        retryable: false,
        recover: null,
        sessionEnded: true,
        dedupe: "host.session_ended",
      });
    }
  };

  /** D9 — the explicit retry after the session ended: reload the configuration and start again. */
  DashboardInstance.prototype._recoverSession = function () {
    var self = this;
    if (this._retrying) return this._retrying;
    this._suspended = false;
    this._recovering = true;
    this._config = null;
    var cancel;
    var abandoned = new Promise(function (resolve) {
      cancel = resolve;
    });
    this._cancelRecovery = cancel;
    var attempt = this._parametersOnly ? this._bootstrapParameters() : this._bootstrap();
    // R1 — the recovery settles when its bootstrap does OR when a suspension/disposal abandons it
    // (`_settleRecovery`), never later: a transport that never answers cannot hold it. The abandoned
    // bootstrap still runs to its next admission point, where the new epoch stops it.
    var retrying = Promise.race([attempt, abandoned]).then(
      function () {
        if (self._retrying === retrying) {
          self._recovering = false;
          self._retrying = null;
          self._cancelRecovery = null;
        }
        return undefined;
      },
      function (error) {
        if (self._retrying === retrying) {
          self._recovering = false;
          self._retrying = null;
          self._cancelRecovery = null;
        }
        throw error;
      },
    );
    this._retrying = retrying;
    return retrying;
  };

  /** The dispose path's best-effort abort: the disposed check cannot veto it (it must not be awaited). */
  DashboardInstance.prototype._callEvenDisposed = function (path, body, accept, keepalive) {
    if (this._fixtures) return this._fixtureCall(path);
    var self = this;
    var url = this._baseUrl() + path;
    var headers = { Accept: accept || "application/json" };
    var init = { method: body === undefined ? "GET" : "POST", headers: headers };
    if (body !== undefined) {
      headers["Content-Type"] = "application/json";
      init.body = JSON.stringify(body);
    }
    if (keepalive === true) init.keepalive = true;
    var kind = this._abortPathKind(path);
    var request = null;
    if (kind === "parameters" && this._endUserId !== undefined) headers["DP-End-User-Id"] = this._endUserId;
    if (this._adapterFactory && kind !== "abort" && typeof AbortController === "function") {
      request = new AbortController();
      this._requests.add(request);
      init.signal = request.signal;
    }
    var started = this._env.now();
    var epoch = this._epoch;
    return Promise.resolve()
      .then(function () {
        return self._seam.send(kind, url, init, { session: !self._proxyMode(), admit: self._admission(epoch) });
      })
      .then(
        function (response) {
          return self._consume(response, started, kind, epoch);
        },
        function (reason) {
          if (isDashboardError(reason) && reason.code && reason.code.indexOf("host.") === 0) throw reason;
          if (isDashboardError(reason) && reason.cancelled === true) throw reason;
          throw self._fail("transport.network", "the server could not be reached", {
            retryable: true,
            cause: String(reason),
          });
        },
      )
      .finally(function () {
        if (request) self._requests.delete(request);
      });
  };

  /**
   * R1 — the seam's admission for a request issued in [epoch]: asked immediately before the sender
   * is called. A later epoch (a suspension or the disposal happened while the request waited, e.g.
   * on an asynchronous `requestHeaders`), or a suspended session, refuses it — nothing is sent. The
   * disposal's own abort is issued AFTER its epoch began, so it is admitted.
   */
  DashboardInstance.prototype._admission = function (epoch) {
    var self = this;
    return function () {
      if (self._epoch === epoch && !self._suspended) return null;
      var refusal = self._disposed
        ? self._fail("dashboard.disposed", "the instance is disposed")
        : self._fail("session.ended", "the session ended; recover before sending");
      refusal.cancelled = true;
      return refusal;
    };
  };

  /** The `kind` a request carries into the host's `requestHeaders` hook (D2). */
  DashboardInstance.prototype._abortPathKind = function (path) {
    var route = path.split("?")[0];
    if (/\/abort$/.test(route)) return "abort";
    if (/\/parameters$/.test(route)) return "parameters";
    return "config";
  };

  /** Envelope handling: §4's shape on error, the payload on success; a 409 stale is marked; a 401 suspends (D9). */
  DashboardInstance.prototype._consume = function (response, started, kind, epoch) {
    var self = this;
    return Promise.resolve(response.text()).then(function (text) {
      if (self._adapterFactory && epoch !== self._epoch) {
        throw self._fail("parameters.superseded", "the request belongs to a retired dashboard mount");
      }
      var payload = null;
      if (text) {
        try {
          payload = JSON.parse(text);
        } catch (e) {
          payload = null;
        }
      }
      if (response.ok) return payload && payload.data !== undefined ? payload.data : payload;
      // D11 — a non-envelope (or non-JSON) error answer is transport.bad_answer, never a guessed code.
      // A malformed answer is still a failure the host's diagnostic must see, so it is logged too.
      if (
        payload === null ||
        typeof payload !== "object" ||
        !payload.error ||
        typeof payload.error !== "object" ||
        typeof payload.error.code !== "string"
      ) {
        var badAnswer = self._fail("transport.bad_answer", "the server answered with an unreadable error", {
          status: response.status,
          durationMs: self._env.now() - started,
        });
        // Session expiry follows the status even when a hop rewrites or removes the envelope.
        if (response.status === 401 && (epoch === undefined || epoch === self._epoch)) self._suspendSession(badAnswer, kind);
        self._logDiagnostic(badAnswer);
        throw badAnswer;
      }
      var code = payload.error.code;
      var details = { status: response.status, durationMs: self._env.now() - started };
      if (payload.error.details) details.server = payload.error.details;
      // D10 — Retry-After (whole seconds, or an HTTP date turned into seconds from now), never negative, capped at 3600.
      if (response.status === 429 || response.status === 503) {
        var retryAfter = readRetryAfter(response, self._env.now());
        if (retryAfter !== null) details.retryAfterSeconds = retryAfter;
      }
      var error = self._fail(code, payload.error.message ? payload.error.message : code, details);
      // D11 — the technical text and the person's text travel apart; the display projection picks later.
      error.userMessage = typeof payload.error.user_message === "string" ? payload.error.user_message : null;
      // A 429 is retryable — except the never-admissible saturated refusal (#771): the server's
      // own details say retrying cannot succeed until an operator raises the named setting, so
      // the flag tells that truth to any consumer (the visible offer is decided downstream).
      var retryable = response.status >= 500 || response.status === 429;
      if (retryable && details.server && details.server.reason === "never_admissible") retryable = false;
      error.retryable = retryable;
      if (response.status === 409 && code === "dashboard.runtime.configuration_stale") {
        error.configurationStale = true;
      }
      // R1 — a 401 answering a request of an OBSOLETE epoch (sent before a suspension the client
      // has since recovered from) does not suspend the current lifecycle; it still fails its caller.
      if (response.status === 401 && (epoch === undefined || epoch === self._epoch)) self._suspendSession(error, kind);
      // D11 — the host's diagnostic: the technical text AND the person's text, both, once, to host.log.
      // A display sink gets the projection; the log keeps the two texts apart for the host.
      self._logDiagnostic(error);
      throw error;
    });
  };

  /** D11 — one diagnostic record per HTTP failure: `{ level, code, message, userMessage, retryAfterSeconds, status, details }`. */
  DashboardInstance.prototype._logDiagnostic = function (error) {
    var code = isDashboardError(error) ? error.code : "transport.failed";
    var details = error && error.details ? error.details : null;
    var retryAfter = details && typeof details.retryAfterSeconds === "number" ? details.retryAfterSeconds : null;
    this._seam.log({
      level: "error",
      code: code,
      message: error && typeof error.message === "string" ? error.message : code,
      userMessage: error && typeof error.userMessage === "string" ? error.userMessage : null,
      retryAfterSeconds: retryAfter,
      status: details && typeof details.status === "number" ? details.status : null,
      details: details,
    });
  };

  /** D10 — the `Retry-After` header of a 429/503: whole seconds, or an HTTP date; null when absent. */
  function readRetryAfter(response, now) {
    var header = null;
    try {
      header = response && typeof response.headers === "object" && response.headers.get ? response.headers.get("Retry-After") : null;
    } catch (e) {
      header = null;
    }
    if (typeof header !== "string" || header === "") return null;
    var trimmed = header.trim();
    // Whole seconds (possibly negative): never negative, capped at 3600 (D10).
    if (/^-?\d+$/.test(trimmed)) {
      return Math.max(0, Math.min(3600, Math.floor(Number(trimmed))));
    }
    var date = Date.parse(header);
    if (!isFinite(date)) return null;
    var fromNow = Math.ceil((date - now) / 1000);
    return Math.max(0, Math.min(3600, fromNow));
  }

  /** D11/D15 — the display projection of an error's text. Relay mode shows the person's text or the
   * fixed safe fallback, never the technical text; session mode keeps its baseline (`sessionMessage`,
   * else the caller's fixed sentence). `relayFallback` is the path's fixed sentence, used by the
   * relay when the person's text is absent. */
  DashboardInstance.prototype._displayText = function (error, relayFallback, sessionMessage) {
    if (!this._proxyMode()) {
      return sessionMessage !== undefined ? sessionMessage : relayFallback;
    }
    var userMessage = error && error.userMessage;
    if (typeof userMessage === "string" && userMessage.trim() !== "") return userMessage;
    return relayFallback;
  };

  /**
   * The stream call: POST, then read the body as SSE. `onFrame` sees every whole frame; the returned
   * handle closes the READ (the refresh runs on server-side) and never throws.
   */
  DashboardInstance.prototype._openStream = function (body, handlers, kind) {
    if (this._fixtures) return this._fixtureStream(body, handlers);
    var self = this;
    var url = this._baseUrl() + this._streamPath();
    var headers = { "Content-Type": "application/json", Accept: "text/event-stream" };
    if (kind === "refresh" && this._endUserId !== undefined) headers["DP-End-User-Id"] = this._endUserId;
    var init = { method: "POST", headers: headers }; // the seam's send adds DP-CSRF-Token in session mode
    init.body = JSON.stringify(body);
    var closed = false;
    var controller = typeof AbortController === "function" ? new AbortController() : null;
    if (controller) init.signal = controller.signal;

    var parse = SseParser(
      function (event, payload) {
        if (!closed) handlers.onFrame(event, payload);
      },
      function (comment) {
        if (!closed && comment === "revoked") handlers.onRevoked();
        else if (!closed) handlers.onComment && handlers.onComment(comment);
      },
    );

    function fail(reason) {
      if (!closed) {
        var error = isDashboardError(reason) ? reason : self._fail("transport.network", "the stream failed", { retryable: true });
        if (handlers.onStartFailure) handlers.onStartFailure(error);
        handlers.onFailure(error);
      }
    }

    var epoch = this._epoch;
    var settled = Promise.resolve()
      .then(function () {
        return self._seam.send(kind || "refresh", url, init, {
          session: !self._proxyMode(),
          stream: true,
          admit: self._admission(epoch),
        });
      })
      .then(function (response) {
        if (!response.ok) {
          return self._consume(response, self._env.now(), kind || "refresh", epoch).then(
            function () {
              throw self._fail("transport.stream", "the stream refused");
            },
            function (error) {
              throw error;
            },
          );
        }
        if (!response.body || typeof response.body.getReader !== "function") {
          throw self._fail("transport.stream", "streaming is unavailable in this browser", { retryable: true });
        }
        var reader = response.body.getReader();
        if (!closed && handlers.onStart) handlers.onStart();
        var decoder = new TextDecoder();
        function pump() {
          return reader.read().then(function (chunk) {
            if (closed) {
              try {
                reader.cancel();
              } catch (e) {
                /* already gone */
              }
              return undefined;
            }
            if (chunk.done) {
              handlers.onEnd();
              return undefined;
            }
            parse.push(decoder.decode(chunk.value, { stream: true }));
            return pump();
          });
        }
        return pump();
      })
      .catch(fail);

    var handle = {
      closed: false,
      lastByteAt: self._env.now(),
      close: function () {
        if (closed) return;
        closed = true;
        handle.closed = true;
        if (handle.watchdogTimer) self._env.clearTimeout(handle.watchdogTimer);
        if (controller) {
          try {
            controller.abort();
          } catch (e) {
            /* closing twice is nothing */
          }
        }
      },
      settled: settled,
    };
    return handle;
  };

  // ------------------------------------------------------------------------------------ stream watchdog (D12)

  /** The served `timeouts.heartbeat_seconds`, else 15; never under 10 s (D12). */
  DashboardInstance.prototype._heartbeatSeconds = function () {
    var configured = this._config && this._config.timeouts ? this._config.timeouts.heartbeat_seconds : null;
    var value = typeof configured === "number" && isFinite(configured) ? configured : 15;
    return Math.max(10, value);
  };

  /** D12 — a frame OR a comment resets a stream's stall clock. */
  DashboardInstance.prototype._touchStream = function (stream, now) {
    if (stream && !stream.closed) stream.lastByteAt = now;
  };

  /** D12 — arms the stall watchdog for one open stream. Fixture mode opens no stream and arms nothing. */
  DashboardInstance.prototype._armWatchdog = function (stream, kind, subject) {
    if (this._fixtures) return;
    var self = this;
    var period = this._heartbeatSeconds() * 1000;
    function tick() {
      if (self._disposed || stream.closed) return;
      if (self._env.now() - stream.lastByteAt >= 3 * period) {
        self._onStall(stream, kind, subject);
        return;
      }
      stream.watchdogTimer = self._env.setTimeout(tick, period);
    }
    stream.watchdogTimer = self._env.setTimeout(tick, period);
  };

  /**
   * D12 — a stream that delivered no byte (frame or comment) for three heartbeats: close the read, post
   * the abort (a refresh), mark the cards stale and publish `transport.stalled`.
   */
  DashboardInstance.prototype._onStall = function (stream, kind, subject) {
    var seconds = 3 * this._heartbeatSeconds();
    var message =
      "No data arrived for " + seconds + " seconds. Something between this page and the dashboard service is holding or cutting the stream.";
    stream.close();
    if (kind === "refresh") {
      var refresh = this._refreshes[subject];
      if (!refresh || refresh.ended) return;
      if (refresh.startFailed) refresh.startFailed(this._fail("transport.stalled", message, { retryable: true }));
      this._interrupt(subject, "transport.stalled", message, { retryable: true, recover: "retry" });
      this._callEvenDisposed(this._abortPath(subject), { instance_id: this._instanceId }, undefined, true).catch(function () {});
      return;
    }
    this._publishNotification({
      scope: "parameters",
      severity: "error",
      code: "transport.stalled",
      message: message,
      retryable: true,
      recover: "retry",
    });
  };

  // ------------------------------------------------------------------------------ fixture transport

  /** Fixture mode's answer to the three calls (§ Fixture mode above): config, abort — anything else is refused. */
  DashboardInstance.prototype._fixtureCall = function (path) {
    if (path === this._configPath()) return Promise.resolve(JSON.parse(JSON.stringify(this._fixtures.config)));
    if (/\/abort$/.test(path)) return Promise.resolve(null);
    return Promise.reject(this._fail("fixtures.unsupported", "the fixture transport answers no " + path));
  };

  /**
   * Fixture mode's stream: the frames a live refresh would send for the same targets — `refresh_started`, then per
   * target its data (`{bindings, rows}`), its empty state (no rows) or its refusal (`{error}`), then
   * `refresh_completed` — each carrying THIS refresh's id, delivered asynchronously like a read.
   */
  DashboardInstance.prototype._fixtureStream = function (body, handlers) {
    var results = this._fixtures.results || {};
    var names = body.scope === "targets" ? body.targets : (this._config.visualizations || []).map(function (v) {
      return v.name;
    });
    var id = body.refresh_id;
    var closed = false;
    var frames = [["refresh_started", { refresh_id: id, targets: names, sources: [], deadline_at: null }]];
    var outcomes = {};
    names.forEach(function (name) {
      var result = results[name] || { rows: 0 };
      if (result.error) {
        frames.push(["visualization_status", { refresh_id: id, name: name, type: "visualization", state: "error", stage: "transform", reason: result.error }]);
        outcomes[name] = { outcome: "error", stage: "transform", reason: result.error };
      } else if (result.rows > 0) {
        frames.push(["visualization_data", { refresh_id: id, name: name, type: "visualization", bindings: result.bindings || {}, rows: result.rows, bytes: 0 }]);
        outcomes[name] = { outcome: "ok" };
      } else {
        frames.push(["visualization_status", { refresh_id: id, name: name, type: "visualization", state: "no-data" }]);
        outcomes[name] = { outcome: "no-data" };
      }
    });
    frames.push(["refresh_completed", { refresh_id: id, status: "COMPLETED", targets: outcomes }]);
    var settled = Promise.resolve().then(function () {
      frames.forEach(function (frame) {
        if (!closed) handlers.onFrame(frame[0], frame[1]);
      });
      if (!closed) handlers.onEnd();
    });
    return {
      close: function () {
        closed = true;
      },
      settled: settled,
    };
  };

  // ---------------------------------------------------------------------------------------- bootstrap

  /**
   * R22's barrier, each step awaited and recorded. Resolves `ready`; rejects with the failing step's
   * error — before anything executes (the initial actions are the last step). D9: a session that ends
   * during the barrier leaves `ready` PENDING (the retry completes it; disposal rejects it).
   */
  DashboardInstance.prototype._bootstrap = function (pick) {
    var self = this;
    var steps = [];
    this._readySteps = steps;
    this._ensureReady();

    // The ATTEMPT settles whatever the outcome (success, a recoverable session-end, or a fatal
    // failure); `ready` (the deferred) settles only on success or disposal. The recovery awaits this
    // attempt, so a re-suspension does not strand the retry on a still-pending `ready`.
    // R1 — the epoch this attempt belongs to; every admission point below asks `_live(epoch)`, so an
    // attempt from before a suspension stops there even after a retry has cleared the suspension.
    var epoch = this._epoch;
    var attempt = (async function () {
      try {
        // Step 0 — the adapter was validated synchronously in init (§10.3).
        steps.push("adapter_validated");

        // Step 1 — the configuration; every occurrence's renderer is checked BEFORE any execution.
        var config = self._config || await self._call(self._configPath());
        // D9/R1 — a held config answer that resolves AFTER the session ended, the instance was
        // disposed, or a retry began a newer attempt is DISCARDED before it is stored: it never
        // replaces the current configuration and mounts nothing; ready stays as it is.
        if (!self._live(epoch)) return;
        self._config = config;
        steps.push("config_fetched");
        if (self._identityStopped && (!config || config.requires_end_user_id !== false)) return;
        self._checkRenderers();
        if (self._adapterFactory && !self._adapter) self._mountAdapter();

        // Step 2 — the layout, awaited (once: a recovery re-bootstrap must not mount it twice).
        if (!self._layoutMounted) {
          await withDeadline(
            Promise.resolve(self._adapter.mountLayout(self._config.layout || {})),
            self._renderTimeoutMs(),
            function () {
              return self._fail("render.layout_timeout", "the host did not mount the layout in time");
            },
          );
          if (!self._live(epoch)) return;
          self._layoutMounted = true;
        }
        steps.push("layout_mounted");

        // #543 — optional for existing hosts; explicit controls exist even without a parameter set.
        if (typeof self._adapter.renderActionControls === "function") {
          var controls = [];
          (self._config.action_controls || []).forEach(function (control) {
            if (!control || control.parameter !== undefined) return;
            var action = (self._config.actions || []).find(function (candidate) {
              return candidate && candidate.name === control.action && candidate.type === "refresh";
            });
            if (!action) {
              self._publishNotification({
                scope: "actions", severity: "warning", code: "actions.unknown",
                message: "no such action", retryable: false, recover: null,
              });
              return;
            }
            controls.push({
              name: control.name, label: control.label, action: action.name,
              scope: action.scope === "targets" ? "targets" : "all",
              targets: action.scope === "targets" ? action.targets || [] : [],
            });
          });
          self._adapter.renderActionControls(controls);
        }
        // #548 — the buttons begin unavailable (`actions.not_ready`); every later gate write republishes.
        self._syncGate();

        // Step 3 — the parameter state (an explicit no-op without a parameter set), awaited.
        var parameterSet = self._config.parameter_set;
        if (parameterSet && parameterSet.name) {
          var evaluated = await self._evaluateParameters("bootstrap");
          if (!self._live(epoch)) return;
          steps.push("parameters_rendered");
          self._setGate({ _parameters: evaluated });
          self._baseline = { selections: self._snapshotSelections(evaluated), revision: evaluated.parameter_revision };
        } else {
          steps.push("parameters_rendered");
        }

        // The visualizations' placeholders — the adapter mounts each occurrence's renderer.
        await self._mountOccurrences();
        if (!self._live(epoch)) return;
        steps.push("visualizations_mounted");

        // Step 4 — the initial actions, once and only once everything above held.
        self._setGate({ _bootstrapped: true });
        var initial = (self._config.actions || []).filter(function (action) {
          return action && action.initial === true;
        });
        var starts = [];
        for (var i = 0; i < initial.length && self._live(epoch); i++) {
          starts.push(self._invokeAction(initial[i].name, { via: "initial" }, !!pick));
        }
        // D9 — a recovery of a button-only board (no initial action) still restarts exactly one
        // refresh, so the board a suspension interrupted is live again. An initial action already
        // did that job, so nothing extra fires when one exists.
        if ((pick || self._recovering || self._endUserId !== undefined) && initial.length === 0 && self._live(epoch)) {
          var start = self._refresh({ scope: "all", targets: [] }, !!pick);
          if (pick) starts.push(start);
          else start.catch(function () {});
        }
        if (pick) await Promise.all(starts);
        if (!self._live(epoch)) return;
        steps.push("initial_actions_invoked");
        self._resolveReady();
        if (pick) pick();
      } catch (error) {
        if (self._disposed) return;
        // D9 — a session ended during bootstrap stays PENDING: no half-mounted board, but no
        // disposal either; the explicit retry completes the bootstrap (and resolves the SAME ready).
        if (self._suspended) return;
        // R1 — the failure of an OBSOLETE attempt (a newer one owns the instance) is not published
        // and disposes nothing.
        if (self._epoch !== epoch) return;
        if (self._adapterFactory && self._readyCompleted) {
          if (!isDashboardError(error)) error = self._fail("bootstrap.failed", "the dashboard could not be mounted");
          self._endEpoch(error);
          self._retireMount(true);
          return;
        }
        if (self._adapterFactory && !isDashboardError(error)) {
          error = self._fail("bootstrap.failed", "the dashboard could not be mounted");
        }
        if (pick) pick(error);
        // The bootstrap's failure is PUBLISHED (record §5.4: a blocking error stays discoverable, with
        // its recovery) and then disposes the instance: no half-mounted board. The host also reads the
        // rejection from `ready`; a retry is a NEW init on a clean container.
        var stale = isDashboardError(error) && error.configurationStale === true;
        self._rejectReady(error);
        self._publishNotification({
          scope: "bootstrap",
          severity: "error",
          code: isDashboardError(error) ? error.code : "bootstrap.failed",
          error: error,
          // D11 — the relay's fallback is the fixed sentence; the session's baseline is the server's
          // own message (as before this lane). The relay projects the person's text when there is one.
          message: "the dashboard could not be mounted",
          sessionMessage: isDashboardError(error) && typeof error.message === "string" && error.message
            ? error.message
            : "the dashboard could not be mounted",
          retryable: !!(isDashboardError(error) && error.retryable),
          recover: stale ? "reload" : isDashboardError(error) && error.retryable ? "retry" : null,
          configurationStale: stale,
        });
        if (!stale) self._dispose("bootstrap_failed"); // the stale notification disposes on publish
      }
    })();

    return attempt;
  };

  /**
   * #374 — the parameters-only barrier: the same ordered steps minus the dashboard's (no configuration read, no
   * renderer judgement, no occurrences, no actions). The layout is mounted (the composite builds `container` there), then
   * the FIRST evaluation — selections `{}` — is awaited and rendered. Resolves `ready`; a failure is published
   * VERBATIM (the server's code and message) and disposes the instance, exactly as the board's bootstrap does.
   */
  DashboardInstance.prototype._bootstrapParameters = function () {
    var self = this;
    var steps = [];
    this._readySteps = steps;
    // The lock window a parameter attempt is given: the option, else the dashboard runtime's own default.
    var lockSeconds = this._options.parameterLockSeconds;
    this._config = {
      timeouts: { parameter_lock_seconds: typeof lockSeconds === "number" && lockSeconds > 0 ? lockSeconds : 30 },
      parameter_set: { name: this._init.parameterSet.id },
      layout: {},
      visualizations: [],
      actions: [],
    };
    this._ensureReady();
    var epoch = this._epoch;

    var attempt = (async function () {
      try {
        steps.push("adapter_validated");
        if (!self._layoutMounted) {
          await withDeadline(Promise.resolve(self._adapter.mountLayout({})), self._renderTimeoutMs(), function () {
            return self._fail("render.layout_timeout", "the host did not mount the layout in time");
          });
          if (!self._live(epoch)) return;
          self._layoutMounted = true;
        }
        steps.push("layout_mounted");
        var evaluated = await self._evaluateParameters("bootstrap");
        if (!self._live(epoch)) return;
        steps.push("parameters_rendered");
        self._setGate({ _parameters: evaluated });
        self._baseline = { selections: self._snapshotSelections(evaluated), revision: evaluated.parameter_revision };
        self._setGate({ _bootstrapped: true });
        self._resolveReady();
      } catch (error) {
        if (self._disposed) return;
        // D9 — the session ended during bootstrap: `ready` stays pending until an explicit retry
        // completes the bootstrap (the SAME promise), or disposal rejects it.
        if (self._suspended) return;
        if (self._epoch !== epoch) return; // R1 — an obsolete attempt's failure changes nothing

        self._rejectReady(error);
        self._publishNotification({
          scope: "bootstrap",
          severity: "error",
          code: isDashboardError(error) ? error.code : "bootstrap.failed",
          error: error,
          message: "the parameter set could not be evaluated",
          sessionMessage: isDashboardError(error) && typeof error.message === "string" && error.message
            ? error.message
            : "the parameter set could not be evaluated",
          retryable: !!(isDashboardError(error) && error.retryable),
          recover: isDashboardError(error) && error.retryable ? "retry" : null,
        });
        self._dispose("bootstrap_failed");
      }
    })();
    return attempt;
  };

  /** Adapter validation (§10.3): a missing function is refused at registration — synchronously, in init. */
  function validateAdapter(adapter) {
    if (!isPlainObject(adapter)) {
      throw DashboardError("adapter.invalid", "init requires an adapter object");
    }
    for (var i = 0; i < REQUIRED_ADAPTER_FUNCTIONS.length; i++) {
      var name = REQUIRED_ADAPTER_FUNCTIONS[i];
      if (typeof adapter[name] !== "function") {
        throw DashboardError("adapter.missing_function", "the adapter is missing the required function '" + name + "'", {
          missing: name,
        });
      }
    }
  }

  /**
   * The renderer check (§10.4): every occurrence's renderer must be a kind the adapter side registered, at the
   * major version it declared. It fails here — before any execution. (Record 2026-11-14 §4.11: the chart kind
   * needs nothing from the host, so no kind judges its own occurrences and no bundle is judged.)
   */
  DashboardInstance.prototype._checkRenderers = function () {
    var renderers = this._env.renderers;
    var visualizations = this._config.visualizations || [];
    for (var i = 0; i < visualizations.length; i++) {
      var occurrence = visualizations[i];
      var renderer = occurrence.renderer;
      if (!renderer || typeof renderer.kind !== "string") {
        throw this._fail("renderer.unsupported", "a visualization names no renderer", { name: occurrence.name });
      }
      var implementation = renderers[renderer.kind];
      if (!implementation) {
        throw this._fail("renderer.unsupported", "no adapter is registered for renderer kind '" + renderer.kind + "'", {
          kind: renderer.kind,
          name: occurrence.name,
        });
      }
      if (String(renderer.version) !== String(implementation.version)) {
        throw this._fail(
          "renderer.version_mismatch",
          "renderer '" + renderer.kind + "' needs major " + renderer.version + "; the adapter provides " + implementation.version,
          { kind: renderer.kind, name: occurrence.name },
        );
      }
    }
  };

  // --------------------------------------------------------------------------------------- parameters

  /**
   * The evaluate response's shape is the WRITER's (EvaluateResponseJson): every parameter is a flat
   * object — the stored definition's fields (`name`, `label`, `type`, `presentation`, …) beside
   * `dependents` and `state` — and the value lives at `state.value` in its WIRE type (a JSON number
   * for INTEGER, a string for BIGDECIMAL, an array for a MULTI, null unresolved). `values` at the
   * response's top level is the same payload keyed by name.
   */
  DashboardInstance.prototype._snapshotSelections = function (evaluated) {
    var out = {};
    var parameters = (evaluated && evaluated.parameters) || [];
    for (var i = 0; i < parameters.length; i++) {
      var parameter = parameters[i];
      if (parameter && parameter.name) {
        var value = parameter.state ? parameter.state.value : undefined;
        out[parameter.name] = value === undefined ? null : value;
      }
    }
    return out;
  };

  /**
   * One parameter attempt (§8.2): the FULL selections — the server's current state with the host's
   * committed values — under `intent`. The lock is acquired before the call and released only by the
   * accepted response (applied and rendered), its deadline, or disposal — never by a late timer.
   * The deadline is the ABSOLUTE clock: both admission points re-read it, so an overdue response
   * or render is refused even when the timer's callback has not run yet.
   */
  DashboardInstance.prototype._evaluateParameters = function (intent) {
    if (this._lock) {
      // #374 — a parameter SET's form SUPERSEDES: the person's newest selection is the one worth answering, and a
      // refused change would be a lost one. The pending attempt is finished here, so its response (n) arriving after
      // this one (n+1) was minted passes neither admission point and changes nothing. A dashboard keeps the refusal.
      if (!this._parametersOnly) {
        return Promise.reject(this._fail("parameters.locked", "a parameter evaluation is already pending"));
      }
      var prior = this._lock;
      prior.finished = true;
      this._clearLockTimer(prior);
      // #383 — the supersede also CLOSES the prior attempt's stream (the AbortController fires; the server's
      // disconnect grace then aborts the evaluation — the owner's §11.7 ruling over the spec's "never cancels").
      this._closeParameterStream(prior, "superseded");
      // #548 — not published: the next statement acquires n+1's lock, so "available" here is never a real state.
      this._setGate({ _lock: null }, false);
    }
    var self = this;
    var startedAt = this._env.now();
    var lockSeconds =
      this._config && this._config.timeouts && this._config.timeouts.parameter_lock_seconds
        ? this._config.timeouts.parameter_lock_seconds
        : 30;
    var attempt = {
      intent: intent,
      generation: ++this._generation,
      startedAt: startedAt,
      deadline: startedAt + lockSeconds * 1000,
      finished: false,
      timer: null,
      // #383 — the observed evaluation's identity, minted per attempt and never stored: every frame carries it and
      // a frame of ANY other id is dropped before it can touch state or DOM.
      evaluationId: null,
      stream: null,
      streamClosed: false,
      resolve: null,
      reject: null,
    };
    this._setGate({ _lock: attempt });
    attempt.timer = this._env.setTimeout(function () {
      self._lockExpired(attempt);
    }, attempt.deadline - startedAt);

    if (this._parametersOnly) {
      // The OBSERVED evaluation's body (rest-api §21.5): the version ALWAYS present, the WHOLE selection set
      // (P27), a fresh v4 evaluation_id per attempt and the instance id for diagnostics. The first render submits `{}`.
      attempt.evaluationId = this._env.uuid();
      return this._streamEvaluateParameters(attempt, {
        version: this._init.parameterSet.version,
        selections: this._committedSelections(),
        evaluation_id: attempt.evaluationId,
        instance_id: this._instanceId,
      });
    }
    var request = {
      configuration_id: this._config.configuration_id,
      instance_id: this._instanceId,
      selections: this._committedSelections(),
      intent: intent,
    };
    return this._call(this._parametersPath(), request).then(function (evaluated) {
      // A response arriving after its attempt expired (or was superseded) changes nothing (§5.6).
      if (attempt.finished) {
        throw self._fail("parameters.superseded", "a late parameter response after its deadline changes nothing");
      }
      // The ABSOLUTE clock is the authority, not the timer's callback: a continuation that runs
      // after the deadline but BEFORE the delayed timer fires expires the attempt here (release,
      // notification, exactly once), and the overdue response never reaches the adapter.
      if (self._env.now() > attempt.deadline) {
        self._lockExpired(attempt);
        throw self._fail("parameters.superseded", "a late parameter response after its deadline changes nothing");
      }
      return self._acceptParameterResponse(attempt, evaluated);
    });
  };

  /**
   * #383 — a parameters-only attempt as an OBSERVED evaluation (rest-api §21.5): the stream POST opens with the
   * attempt's id and the frames drive it; `evaluation_completed`'s response resolves the attempt through the SAME
   * admission path the plain evaluate used (`_acceptParameterResponse` — byte-identical semantics, the E2E proves
   * the server's side, this path proves the page applies it). The attempt owns its stream; the supersede, the
   * deadline and disposal close it, and the server's disconnect grace then aborts the evaluation.
   */
  DashboardInstance.prototype._streamEvaluateParameters = function (attempt, body) {
    var self = this;
    return new Promise(function (resolve, reject) {
      attempt.resolve = resolve;
      attempt.reject = reject;
      attempt.stream = self._openStream(
        body,
        {
          onFrame: function (event, payload) {
            self._touchStream(attempt.stream, self._env.now());
            self._onParameterFrame(attempt, event, payload);
          },
          onComment: function () {
            self._touchStream(attempt.stream, self._env.now());
          },
          onRevoked: function () {
            self._onParameterStreamRevoked(attempt);
          },
          onEnd: function () {
            self._onParameterStreamEnd(attempt);
          },
          onFailure: function (error) {
            self._onParameterStreamFailure(attempt, error);
          },
        },
        "parameters",
      );
      self._armWatchdog(attempt.stream, "parameters", attempt);
    });
  };

  /**
   * The host's optional witness (`options.onStreamEvent`): every frame and stream fact, once,
   * isolated — the handler cannot block or throw into the runtime. Two vocabularies share the
   * hook (#473): `initParameters`'s parameter-attempt frames (`evaluation_id`, `event`,
   * `name`, `applied`, …) and the board's `scope: "dashboard"` summaries — raw refresh frames
   * (codes/states/outcome words only, never rows, bindings or raw error payloads), the card's
   * rendered/stale client facts, abort intents, and the deduped notifications. A frame of an
   * unknown or already-retired refresh is recorded with `applied: false`.
   */
  DashboardInstance.prototype._streamEvent = function (info) {
    var host = this._options.onStreamEvent;
    if (typeof host !== "function") return;
    var result;
    try {
      result = host(info);
    } catch (e) {
      /* the host's handler failing is the host's business */
      return;
    }
    if (result && typeof result.then === "function") {
      Promise.resolve(result).catch(function () {});
    }
  };

  /** Closes the attempt's stream once, announcing the close (the AbortController firing is a fact the page logs). */
  DashboardInstance.prototype._closeParameterStream = function (attempt, reason) {
    if (!attempt.stream || attempt.streamClosed) return;
    attempt.streamClosed = true;
    this._streamEvent({ evaluation_id: attempt.evaluationId, event: "stream_closed", reason: reason, applied: false });
    attempt.stream.close();
  };

  /**
   * One stream frame of a parameters-only attempt. The SUPERSEDE rule (§6.2, the plant-7 defence): a frame whose
   * `evaluation_id` is not the CURRENT attempt's is dropped before any state or DOM change — the current attempt
   * is the lock's, so a frame of an attempt the deadline released (its stream not yet closed) or of a superseded
   * generation changes nothing. The page's graph states are the page's business: this path ends the attempt on
   * the terminal frames and hands every applied frame to the host's witness.
   */
  DashboardInstance.prototype._onParameterFrame = function (attempt, event, payload) {
    if (this._disposed) return;
    var lock = this._lock;
    var currentId = lock && lock.evaluationId ? lock.evaluationId : null;
    var applied = currentId !== null && !!payload && payload.evaluation_id === currentId;
    this._streamEvent({
      evaluation_id: payload ? payload.evaluation_id : null,
      event: event,
      name: payload ? payload.parameter : undefined,
      code: payload && payload.code ? payload.code : undefined,
      detail: payload && payload.detail ? payload.detail : undefined,
      response: event === "evaluation_completed" && payload ? payload.response : undefined,
      applied: applied,
    });
    if (!applied) return; // dropped BEFORE any state or DOM change
    if (event === "evaluation_completed") {
      this._completeParameterStream(attempt, payload.response);
      return;
    }
    if (event === "evaluation_failed") {
      this._failParameterStream(attempt, payload.code);
    }
  };

  /**
   * The terminal frame on success: close the stream (nothing follows a terminal frame), then the plain path's
   * admission — the absolute clock first (an overdue completion expires the attempt and changes nothing), else
   * the response resolves through `_acceptParameterResponse` exactly as the plain evaluate's did.
   */
  DashboardInstance.prototype._completeParameterStream = function (attempt, response) {
    var self = this;
    this._closeParameterStream(attempt, "terminal");
    if (attempt.finished) return;
    if (this._env.now() > attempt.deadline) {
      this._lockExpired(attempt);
      if (attempt.reject) {
        attempt.reject(self._fail("parameters.superseded", "a late parameter response after its deadline changes nothing"));
      }
      return;
    }
    this._acceptParameterResponse(attempt, response).then(attempt.resolve, attempt.reject);
  };

  /**
   * The terminal frame on failure: the attempt ends with the catalogued code — the plain path's refusal shape
   * (the host shows the code verbatim). The applied state is unchanged and stays shown; the lock holds until its
   * deadline (or the next attempt's supersede), so a half-known state is never submitted silently.
   */
  DashboardInstance.prototype._failParameterStream = function (attempt, code) {
    this._closeParameterStream(attempt, "terminal");
    if (attempt.reject) {
      attempt.reject(this._fail(code || "parameters.failed", code || "the parameter evaluation failed"));
    }
  };

  /** The stream ended WITHOUT a terminal frame — the dashboards §6.6 transport-failure path: content is retained, the lock is released by the deadline, never earlier. */
  DashboardInstance.prototype._onParameterStreamEnd = function (attempt) {
    if (this._disposed || attempt.finished || this._lock !== attempt) return;
    this._closeParameterStream(attempt, "ended");
    this._publishNotification({
      scope: "parameters",
      severity: "error",
      code: "transport.disconnected",
      message: "the connection to the evaluation was lost",
      retryable: true,
      recover: "retry",
    });
  };

  /** The authority guard cut the READ (`: revoked`): the runtime's revoked notice — content kept, retry offered. */
  DashboardInstance.prototype._onParameterStreamRevoked = function (attempt) {
    if (this._disposed || attempt.finished || this._lock !== attempt) return;
    this._closeParameterStream(attempt, "revoked");
    this._publishNotification({
      scope: "parameters",
      severity: "error",
      code: "stream.revoked",
      message: "the session lost its authority to read this evaluation",
      retryable: true,
      recover: "retry",
    });
  };

  /** The stream failed at the transport (or the POST was refused): the attempt rejects; the host's notification path shows it. */
  DashboardInstance.prototype._onParameterStreamFailure = function (attempt, error) {
    if (this._disposed || attempt.finished || this._lock !== attempt) return;
    this._closeParameterStream(attempt, "failed");
    if (attempt.reject) attempt.reject(error);
  };

  /** Every parameter's current value, hidden and disabled included (D23). */
  DashboardInstance.prototype._committedSelections = function () {
    var state = this._parameters ? this._snapshotSelections(this._parameters) : {};
    var committed = null;
    try {
      committed = this._adapter.readSelections();
    } catch (e) {
      committed = null;
    }
    if (committed && typeof committed === "object") {
      for (var name in committed) {
        if (Object.prototype.hasOwnProperty.call(committed, name) && Object.prototype.hasOwnProperty.call(state, name)) {
          state[name] = committed[name];
        }
      }
    }
    return state;
  };

  /**
   * The accepted response (§5.6's order, corrected 2026-09-30): the gate releases only AFTER the
   * host has applied the state — the lock, its deadline and the attempt's timer stay LIVE through
   * the asynchronous `renderParameters`. Before any runtime state changes, the attempt is
   * re-validated: liveness, its finished flag (the deadline may have fired mid-render), LOCK
   * OWNERSHIP (a newer attempt may hold it) and the ABSOLUTE clock (a render that resolved after
   * the deadline commits nothing — L3a-c). A late render — after timeout, replacement or
   * disposal — changes nothing and releases nothing it does not own. A synchronous throw and a
   * rejected render promise follow the same bounded path: the attempt terminates exactly once, the
   * gate releases, and a recoverable host-render failure is published.
   */
  DashboardInstance.prototype._acceptParameterResponse = function (attempt, evaluated) {
    var self = this;
    var render;
    try {
      render = Promise.resolve(this._adapter.renderParameters(evaluated));
    } catch (error) {
      render = Promise.reject(error);
    }
    return render.then(
      function () {
        if (self._disposed || attempt.finished || self._lock !== attempt) {
          throw self._fail("parameters.superseded", "a late parameter render changes nothing");
        }
        // The absolute deadline again, at the COMMIT: a render that resolved after the deadline
        // installs nothing and clears no newer lock — the attempt expires here (release,
        // notification, exactly once) and the timer becomes a no-op. An arrival exactly AT the
        // deadline is still admitted; strictly after it, the attempt is superseded.
        if (self._env.now() > attempt.deadline) {
          self._lockExpired(attempt);
          throw self._fail("parameters.superseded", "a late parameter render changes nothing");
        }
        attempt.finished = true;
        self._clearLockTimer(attempt);
        self._setGate({ _lock: null, _parameters: evaluated });
        self._baseline = { selections: self._snapshotSelections(evaluated), revision: evaluated.parameter_revision };
        // #374 — the form's failure notice is a STATE, not an event: an applied response retires it, so the same
        // failure twice in a row (with a success between) is shown twice rather than deduplicated into silence.
        if (self._parametersOnly) self._notifications = {};
        self._publishNotification({
          scope: "parameters",
          severity: "info",
          code: "parameters.applied",
          message: "parameter state applied",
          retryable: false,
          recover: null,
          dedupe: "parameters.applied",
        });
        return evaluated;
      },
      function (error) {
        if (!attempt.finished && self._lock === attempt) {
          attempt.finished = true;
          self._clearLockTimer(attempt);
          self._setGate({ _lock: null });
          self._publishNotification({
            scope: "parameters",
            severity: "error",
            code: "parameters.render_failed",
            message: "the host failed to render the parameter state",
            retryable: true,
            recover: "retry",
          });
        }
        throw isDashboardError(error)
          ? error
          : self._fail("parameters.render_failed", "the host failed to render the parameter state");
      },
    );
  };

  /**
   * The deadline expired — by the timer's callback OR an admission check's absolute-clock reading,
   * whichever notices first: release, publish, exactly once (a second caller is a no-op) — never
   * awaiting it (§5.6).
   */
  DashboardInstance.prototype._lockExpired = function (attempt) {
    if (attempt.finished) return;
    attempt.finished = true;
    if (this._lock === attempt) this._setGate({ _lock: null });
    // #383 — the expired attempt's stream closes with it: the deadline releases the lock and stops the frames
    // (the evaluation itself runs on server-side; the grace governs its abort, as for every disconnect).
    this._closeParameterStream(attempt, "expired");
    this._publishNotification({
      scope: "parameters",
      severity: "error",
      code: "parameters.lock_timeout",
      message: "the parameter evaluation did not finish in time; submission stays blocked until the state is valid",
      retryable: true,
      recover: "retry",
    });
  };

  DashboardInstance.prototype._clearLockTimer = function (attempt) {
    if (attempt.timer) {
      this._env.clearTimeout(attempt.timer);
      attempt.timer = null;
    }
  };

  /**
   * The one gate (§5.6): refused while a parameter attempt is pending — never queued — and refused
   * while the applied state is INVALID (the writer answers `valid: false` when any parameter
   * carries an error): submission stays blocked until the state is valid again, which a commit's
   * re-evaluation restores.
   */
  DashboardInstance.prototype._requireActionGate = function () {
    var code = this._gateRefusal();
    if (code) throw this._fail(code, GATE_REFUSAL_MESSAGES[code]);
  };

  var GATE_REFUSAL_MESSAGES = {
    "dashboard.disposed": "the instance is disposed",
    "actions.locked": "an action is refused while a parameter evaluation is pending",
    "actions.not_ready": "the instance is not ready",
    "parameters.invalid": "the parameter state is invalid; submission stays blocked until it is valid again",
    "session.ended": "the session ended; recover before sending",
  };

  /**
   * #548 — the gate's refusal code in its order, or null when it is open. `_requireActionGate` throws from it and
   * `_syncGate` publishes from it, so what a button shows and what a press is told cannot diverge. An in-flight
   * refresh is not an input: it never closes the gate (refreshes claim occurrences newest-wins).
   */
  DashboardInstance.prototype._gateRefusal = function () {
    if (this._disposed) return "dashboard.disposed";
    if (this._suspended) return "session.ended";
    if (this._lock) return "actions.locked";
    if (!this._bootstrapped) return "actions.not_ready";
    if (this._parameters && this._parameters.valid === false) return "parameters.invalid";
    return null;
  };

  /**
   * #548 — the ONE writer of the gate's four inputs (a source scan pins it): assigns whichever of `_lock`,
   * `_parameters`, `_bootstrapped`, `_disposed` the fields carry, then republishes the availability unless
   * `publish === false` (disposal tears the adapter down; a supersede re-locks in its next statement).
   */
  DashboardInstance.prototype._setGate = function (fields, publish) {
    var own = Object.prototype.hasOwnProperty;
    if (own.call(fields, "_lock")) this._lock = fields._lock;
    if (own.call(fields, "_parameters")) this._parameters = fields._parameters;
    if (own.call(fields, "_bootstrapped")) this._bootstrapped = fields._bootstrapped;
    if (own.call(fields, "_disposed")) this._disposed = fields._disposed;
    if (publish !== false) this._syncGate();
  };

  /**
   * #548 — hands the optional `renderActionAvailability({ available, reason })` hook the gate's state when its
   * reason changed since the last call. A disposed instance publishes nothing; a throwing hook is isolated and
   * reported (record §5.4), never silently swallowed — the gate itself is unaffected.
   */
  DashboardInstance.prototype._syncGate = function () {
    if (this._disposed) return;
    var reason = this._gateRefusal();
    if (reason === this._gatePublished) return;
    this._gatePublished = reason;
    if (!this._adapter || typeof this._adapter.renderActionAvailability !== "function") return;
    try {
      this._adapter.renderActionAvailability({ available: reason === null, reason: reason });
    } catch (e) {
      this._publishNotification({
        scope: "actions",
        severity: "warning",
        code: "actions.availability_failed",
        message: "the host's action availability handler failed",
        retryable: false,
        recover: null,
      });
    }
  };

  // ---------------------------------------------------------------------------------------- refreshes

  /**
   * The authorized programmatic action (§10.2) — gated exactly like a button. `scope: "all"` claims
   * every occurrence; `scope: "targets"` claims the named ones only. A fresh v4 refresh id is minted
   * here and nowhere else.
   */
  DashboardInstance.prototype.refresh = function (options) {
    return this._refresh(options, false);
  };

  DashboardInstance.prototype._refresh = function (options, waitForStart) {
    var self = this;
    try {
      this._requireActionGate();
    } catch (error) {
      return Promise.reject(error);
    }
    var scope = options && options.scope ? options.scope : "all";
    var targets = options && options.targets ? options.targets.slice() : [];
    if (scope !== "all" && scope !== "targets") {
      return Promise.reject(this._fail("actions.invalid_scope", "scope is 'all' or 'targets'"));
    }
    if (scope === "targets" && targets.length === 0) {
      return Promise.reject(this._fail("dashboard.validation.empty_targets", "scope targets names no occurrence"));
    }
    var known = {};
    (this._config.visualizations || []).forEach(function (occurrence) {
      known[occurrence.name] = occurrence;
    });
    for (var i = 0; i < targets.length; i++) {
      if (!known[targets[i]]) {
        return Promise.reject(
          this._fail("dashboard.validation.target_not_visualization", "'" + targets[i] + "' is no visualization occurrence", {
            target: targets[i],
          }),
        );
      }
    }
    var names = scope === "all" ? Object.keys(known) : targets;
    var refreshId = this._env.uuid();
    this._refreshes[refreshId] = {
      id: refreshId,
      targets: names,
      ended: false,
      abortAcked: false,
      abortRequested: false,
      selectionGeneration: this._selectionGeneration,
    };
    this._claimOccurrences(refreshId, names);

    var body = {
      configuration_id: this._config.configuration_id,
      instance_id: this._instanceId,
      refresh_id: refreshId,
      parameter_revision: this._parameters ? this._parameters.parameter_revision : 0,
      selections: this._committedSelections(),
      scope: scope,
      targets: scope === "targets" ? targets : [],
    };

    this._renderOccurrenceStatuses(names, { state: "in-progress", stale: false, reason: null, refreshId: refreshId });
    var started;
    var startFailed;
    var completion = waitForStart ? new Promise(function (resolve, reject) {
      started = function () { resolve(refreshId); };
      startFailed = reject;
    }) : Promise.resolve(refreshId);
    this._refreshes[refreshId].startFailed = startFailed;
    this._streams[refreshId] = this._openStream(
      body,
      {
        onStart: started,
        onStartFailure: startFailed,
        onFrame: function (event, payload) {
          self._touchStream(self._streams[refreshId], self._env.now());
          self._onFrame(event, payload);
        },
        onComment: function () {
          self._touchStream(self._streams[refreshId], self._env.now());
        },
        onRevoked: function () {
          self._onRevoked(refreshId);
        },
        onEnd: function () {
          self._onStreamEnd(refreshId);
        },
        onFailure: function (error) {
          self._onStreamFailure(refreshId, error);
        },
      },
      "refresh",
    );
    this._armWatchdog(this._streams[refreshId], "refresh", refreshId);
    return completion;
  };

  /** Ownership: the NEWEST refresh for an occurrence wins; the old owner keeps only its other targets. */
  DashboardInstance.prototype._claimOccurrences = function (refreshId, names) {
    for (var i = 0; i < names.length; i++) {
      var occurrence = this._occurrences[names[i]];
      if (!occurrence) continue;
      occurrence.owner = refreshId;
      occurrence.stale = false;
    }
  };

  /** The freshness gate: an event touches an occurrence only through its CURRENT owner. */
  DashboardInstance.prototype._owns = function (name, refreshId) {
    var occurrence = this._occurrences[name];
    return !!occurrence && occurrence.owner === refreshId;
  };

  /**
   * #550 — the second freshness condition, on top of ownership: a refresh is current for an occurrence
   * unless a commit marked the occurrence after the refresh was sent. An older selection's refresh may
   * still render its result, but its statuses never clear the mark.
   */
  DashboardInstance.prototype._current = function (name, refreshId) {
    var occurrence = this._occurrences[name];
    var refresh = this._refreshes[refreshId];
    return !(occurrence && refresh && refresh.selectionGeneration < occurrence.markedAt);
  };

  DashboardInstance.prototype._renderOccurrenceStatuses = function (names, status) {
    for (var i = 0; i < names.length; i++) this._renderOccurrenceStatus(names[i], status);
  };

  DashboardInstance.prototype._renderOccurrenceStatus = function (name, status) {
    var occurrence = this._occurrences[name];
    if (!occurrence) return;
    // #550 — every frame handler renders through here, so this is the one place the rule lives.
    var stale = status.stale === true || (carriesStaleMark(status.state) && !this._current(name, status.refreshId));
    occurrence.status = status.state;
    occurrence.stale = stale;
    try {
      this._adapter.renderStatus({ name: name, type: "visualization" }, {
        state: status.state,
        stale: stale,
        reason: status.reason || null,
      });
    } catch (e) {
      // A throwing status hook is isolated (record §5.4) and reported on the runtime-owned path.
      this._publishNotification({
        scope: name,
        severity: "warning",
        code: "render.status_failed",
        message: "the host's status handler failed",
        retryable: false,
        recover: null,
      });
    }
    // #473 — the witness's render outcomes: the two card facts NO wire frame carries. A rendered
    // visualization is confirmed only here (the render is asynchronous); staleness is the client's
    // freshness gate. Everything else a card shows arrives as a frame the _onFrame witness already
    // recorded — this must not double-report it.
    if (status.state === "success") {
      this._streamEvent({ scope: "dashboard", event: "visualization_rendered", name: name, refresh_id: status.refreshId || null, applied: true });
    } else if (status.state === "ready" && stale) {
      this._streamEvent({ scope: "dashboard", event: "visualization_stale", name: name, refresh_id: status.refreshId || null, applied: true });
    }
  };

  /**
   * The frames (§8.3). Every payload carries `refresh_id`; data/status frames carry the occurrence
   * name and are judged against ownership; a frame for an unknown refresh is another instance's.
   */
  DashboardInstance.prototype._onFrame = function (event, payload) {
    if (this._disposed) return;
    var refreshId = payload && payload.refresh_id;
    var refresh = this._refreshes[refreshId];
    // #473 — the witness sees EVERY frame once, before any ownership gate: a frame of an unknown
    // refresh (another instance's) or of a run this instance already retired is recorded with
    // applied=false and can never alter state. The summary carries codes, states, stages, names and
    // per-target outcome WORDS only — never rows, bindings, SQL, or a raw error payload.
    if (event === "visualization_data") {
      this._streamEvent({
        scope: "dashboard",
        event: event,
        name: payload ? payload.name : undefined,
        refresh_id: refreshId || null,
        applied: !!(refresh && !refresh.ended),
      });
    } else {
      this._streamEvent({
        scope: "dashboard",
        event: event,
        name: payload ? payload.name : undefined,
        state: payload ? payload.state : undefined,
        code: payload && payload.error && payload.error.code ? payload.error.code : undefined,
        stage: payload ? payload.stage : undefined,
        status: event === "refresh_completed" && payload ? payload.status : undefined,
        outcomes: event === "refresh_completed" && payload && payload.targets ? targetOutcomeSummary(payload.targets) : undefined,
        refresh_id: refreshId || null,
        applied: !!(refresh && !refresh.ended),
      });
    }
    if (!refresh) return;
    if (event === "refresh_started") {
      refresh.deadline = payload.deadline_at || null;
      return;
    }
    if (event === "source_started" || event === "source_completed") return;
    if (event === "source_failed") {
      var reason = payload.error || {};
      this._publishNotification({
        scope: "sources",
        severity: "error",
        code: reason.code ? reason.code : "source.failed",
        message: "a source failed",
        retryable: true,
        recover: "retry",
        refreshId: refreshId,
      });
      return;
    }
    if (event === "visualization_status") {
      this._onVisualizationStatus(refreshId, payload);
      return;
    }
    if (event === "visualization_data") {
      this._onVisualizationData(refreshId, payload);
      return;
    }
    if (event === "refresh_completed") {
      this._onRefreshCompleted(refresh, payload);
    }
  };

  DashboardInstance.prototype._onVisualizationStatus = function (refreshId, payload) {
    var name = payload.name;
    if (!this._owns(name, refreshId)) return; // a newer run owns it
    var state = payload.state;
    if (state === "no-data") {
      if (this._occurrences[name].emptyRenderFailed === refreshId) return;
      this._renderOccurrenceStatus(name, { state: "no-data", stale: false, reason: null, refreshId: refreshId });
      this._renderEmpty(name, refreshId);
      return;
    }
    if (state === "error" || state === "abort") {
      this._renderOccurrenceStatus(name, {
        state: state,
        stale: false,
        reason: payload.reason || (payload.stage ? { stage: payload.stage } : null),
        refreshId: refreshId,
      });
      return;
    }
    this._renderOccurrenceStatus(name, { state: "in-progress", stale: false, reason: null, refreshId: refreshId });
  };

  DashboardInstance.prototype._onVisualizationData = function (refreshId, payload) {
    var self = this;
    var name = payload.name;
    if (!this._owns(name, refreshId)) return;
    var occurrence = this._occurrences[name];
    if (!occurrence || !occurrence.renderer) return;
    var renderer = occurrence.renderer;
    this._supersedeRenderWarnings(name, refreshId);
    this._renderOccurrenceStatus(name, { state: "in-progress", stale: false, reason: null, refreshId: refreshId });
    var render;
    try {
      render = Promise.resolve(
        renderer.renderData({ name: name, type: "visualization", occurrence: occurrence.occurrence }, payload.rows, payload.bindings || {}),
      );
    } catch (error) {
      // A renderer that throws instead of rejecting is the same failure: it must not escape the frame loop.
      render = Promise.reject(error);
    }
    withDeadline(render, this._renderTimeoutMs(), function () {
      return self._fail("render.timeout", "the renderer did not acknowledge in time");
    }).then(
      function (acknowledged) {
        if (self._disposed || !self._owns(name, refreshId)) return; // a late acknowledgment cannot publish (§5.3)
        // A renderer acknowledges with "rendered" | "no-data", or (the chart kind) {outcome, warnings}.
        var outcome = acknowledged && typeof acknowledged === "object" ? acknowledged.outcome : acknowledged;
        var warnings = acknowledged && typeof acknowledged === "object" && Array.isArray(acknowledged.warnings) ? acknowledged.warnings : [];
        if (outcome === "no-data") {
          occurrence.emptied = refreshId; // the renderer drew this refresh's empty state itself
          self._renderOccurrenceStatus(name, { state: "no-data", stale: false, reason: null, refreshId: refreshId });
        } else {
          self._renderOccurrenceStatus(name, { state: "success", stale: false, reason: null, refreshId: refreshId });
          self._scheduleSuccessSettle(name, refreshId);
        }
        self._publishRenderWarnings(name, refreshId, warnings);
      },
      function (error) {
        if (self._disposed || !self._owns(name, refreshId)) return;
        var code = isDashboardError(error) ? error.code : "render.failed";
        // Record 2026-11-14 §4.3: an engine refusal carries its code's fixed sentence; the card shows it as text and
        // the code reported stays render.failed. A refusal is the chart's answer, not a fault: no console line.
        var refusal = engineRefusal(error);
        if (refusal === null && code === "render.failed") {
          // Renderer messages can quote bound values. Bound the text and stack, and never log the
          // error object (which can retain a figure, bindings or row data).
          self._seam.log({
            level: "error",
            code: code,
            message: "[Datapipelines dashboard] renderer failure " +
              name +
              " " +
              code +
              (self._endUserId === undefined
                ? " " + String(error && error.message ? error.message : "renderer rejected without a message").slice(0, 300) +
                  " " + String(error && error.stack ? error.stack : "")
                    .split("\n")
                    .slice(0, 4)
                    .map(function (line) { return line.slice(0, 300); })
                    .join("\n")
                : ""),
          });
        }
        self._renderOccurrenceStatus(name, {
          state: "error",
          stale: false,
          reason: refusal === null ? { code: code } : refusalReason(code, refusal),
          refreshId: refreshId,
        });
        self._publishNotification({
          scope: name,
          severity: "error",
          code: "render.failed",
          message: "the visualization could not be rendered",
          retryable: false,
          recover: null,
          refreshId: refreshId,
        });
      },
    );
  };

  /** `success` is brief (§5.4): it settles back to `ready` without a new adapter status event. */
  DashboardInstance.prototype._scheduleSuccessSettle = function (name, refreshId) {
    var self = this;
    this._env.setTimeout(function () {
      var occurrence = self._occurrences[name];
      if (!occurrence || self._disposed) return;
      if (occurrence.status === "success" && occurrence.owner === refreshId) {
        occurrence.status = "ready";
        try {
          self._adapter.renderStatus({ name: name, type: "visualization" }, { state: "ready", stale: occurrence.stale, reason: null });
        } catch (e) {
          /* isolated */
        }
      }
    }, SUCCESS_SETTLE_MS);
  };

  /**
   * Record 2026-11-06 §5.2 — a zero-row refresh sends no data frame, only `no-data`. For a renderer with an empty
   * state of its own (the chart kind's `renderEmpty`: the no-marks option, the previous refresh's marks gone), an
   * OWNED no-data draws it once per refresh; the callers check ownership before calling. A no-data the renderer
   * already attempted for this refresh (`emptied`) is not drawn twice, and a failed attempt stays an error.
   */
  DashboardInstance.prototype._renderEmpty = function (name, refreshId) {
    var self = this;
    var occurrence = this._occurrences[name];
    var renderer = occurrence && occurrence.renderer;
    if (!renderer || typeof renderer.renderEmpty !== "function" || !refreshId) return;
    if (occurrence.emptied === refreshId) return;
    occurrence.emptied = refreshId;
    this._supersedeRenderWarnings(name, refreshId);
    var emptied;
    try {
      emptied = Promise.resolve(renderer.renderEmpty());
    } catch (error) {
      emptied = Promise.reject(error);
    }
    // #860 R3 — the empty draw is a render like any other: the same render deadline bounds it, and a
    // rejection or a timeout drives the SAME error status + notification a hung renderData drives —
    // a never-acknowledging renderEmpty must not leave the card saying no-data while nothing drew.
    withDeadline(emptied, this._renderTimeoutMs(), function () {
      return self._fail("render.timeout", "the renderer did not acknowledge in time");
    }).then(
      function (acknowledged) {
        if (self._disposed || !self._owns(name, refreshId)) return;
        var warnings = acknowledged && typeof acknowledged === "object" && Array.isArray(acknowledged.warnings) ? acknowledged.warnings : [];
        self._publishRenderWarnings(name, refreshId, warnings);
      },
      function (error) {
        if (self._disposed || !self._owns(name, refreshId)) return;
        occurrence.emptyRenderFailed = refreshId;
        var code = isDashboardError(error) ? error.code : "render.failed";
        self._renderOccurrenceStatus(name, {
          state: "error",
          stale: false,
          reason: { code: code },
          refreshId: refreshId,
        });
        self._publishNotification({
          scope: name,
          severity: "error",
          code: "render.failed",
          message: "the visualization could not be rendered",
          retryable: false,
          recover: null,
          refreshId: refreshId,
        });
      },
    );
  };

  /**
   * Render warnings (record 2026-11-06 §5.2): `{scope: "render", severity: "warning", code, name, refreshId}`, each
   * code ONCE per occurrence per refresh. The renderer supplies codes and fixed sentences only — never document text
   * or a bound value.
   */
  DashboardInstance.prototype._publishRenderWarnings = function (name, refreshId, warnings) {
    var occurrence = this._occurrences[name];
    if (!occurrence || !warnings.length) return;
    var record = occurrence.renderWarnings;
    if (!record || record.refreshId !== refreshId) record = occurrence.renderWarnings = { refreshId: refreshId, keys: [] };
    for (var i = 0; i < warnings.length; i++) {
      var warning = warnings[i];
      if (!warning || typeof warning.code !== "string" || typeof warning.message !== "string") continue;
      // chart.token-refused names its token (look contract §3.7): one warning per refused token.
      var key = "render:" + name + ":" + refreshId + ":" + warning.code + (typeof warning.token === "string" ? ":" + warning.token : "");
      if (record.keys.indexOf(key) !== -1) continue;
      record.keys.push(key);
      this._publishNotification({
        scope: "render",
        severity: "warning",
        code: warning.code,
        message: warning.message,
        name: name,
        refreshId: refreshId,
        retryable: false,
        recover: null,
        dedupe: key,
      });
    }
  };

  /** The longest refusal sentence the card shows; the engine's are one short sentence (record §4.3). */
  var REFUSAL_SENTENCE_MAX = 300;

  /**
   * The engine refusal a renderer's rejection carries (record 2026-11-14 §4.3): `error.refusal = {code, sentence}`
   * with a `chart.` code and its fixed sentence, else null. Any other rejection keeps the generic sentence.
   */
  function engineRefusal(error) {
    var refusal = error && typeof error === "object" ? error.refusal : null;
    if (!refusal || typeof refusal !== "object") return null;
    if (typeof refusal.code !== "string" || !/^chart\.[a-z0-9_.-]+$/.test(refusal.code)) return null;
    if (typeof refusal.sentence !== "string" || refusal.sentence === "" || refusal.sentence.length > REFUSAL_SENTENCE_MAX) return null;
    return { code: refusal.code, sentence: refusal.sentence };
  }

  /**
   * The reasons this runtime built from an engine refusal. The card shows a reason's `sentence` only for one of these:
   * a reason that arrived on the wire, or from anywhere else, never puts its own words on the card (#473's rule).
   */
  var REFUSAL_REASONS = typeof WeakSet === "function" ? new WeakSet() : null;

  function refusalReason(code, refusal) {
    var reason = { code: code, refusal: refusal.code, sentence: refusal.sentence };
    if (REFUSAL_REASONS !== null) REFUSAL_REASONS.add(reason);
    return reason;
  }

  /** The next refresh's data frame (or empty state) supersedes the previous refresh's render warnings. */
  DashboardInstance.prototype._supersedeRenderWarnings = function (name, refreshId) {
    var occurrence = this._occurrences[name];
    var record = occurrence && occurrence.renderWarnings;
    if (!record || record.refreshId === refreshId) return;
    for (var i = 0; i < record.keys.length; i++) delete this._notifications[record.keys[i]];
    occurrence.renderWarnings = null;
  };

  DashboardInstance.prototype._onRefreshCompleted = function (refresh, payload) {
    refresh.ended = true;
    this._closeStream(refresh.id);
    var targets = payload.targets || {};
    for (var i = 0; i < refresh.targets.length; i++) {
      var name = refresh.targets[i];
      if (!this._owns(name, refresh.id)) continue; // a newer run owns it — completion cannot clear it
      var occurrence = this._occurrences[name];
      var outcome = targets[name] || {};
      // The REAL wire's target outcomes (RefreshJob's TargetOutcome): "ok" | "no-data" | "error" |
      // "abort". "ok" — the server delivered the data — behaves like a data frame already applied:
      // completion must not clobber the state the data frame set (or is about to set, the render
      // being asynchronous). A delivered "rendered" is tolerated for older fixtures, never sent.
      if (outcome.outcome === "ok" || outcome.outcome === "rendered") {
        // A target the server reports ok was never server-aborted (an aborted target's outcome is
        // "abort"): an abort chip still standing at completion is this client's own optimistic render
        // from an abort whose confirmation never decided it (#356) — the terminal frame's truth
        // restores the delivered state.
        if (occurrence && occurrence.status === "abort") {
          this._renderOccurrenceStatus(name, { state: "success", stale: false, reason: null, refreshId: refresh.id });
          this._scheduleSuccessSettle(name, refresh.id);
        }
        continue;
      }
      if (outcome.outcome === "no-data") {
        if (occurrence.emptyRenderFailed === refresh.id) continue;
        this._renderOccurrenceStatus(name, { state: "no-data", stale: false, reason: null, refreshId: refresh.id });
        this._renderEmpty(name, refresh.id);
      } else if (outcome.outcome === "abort") {
        this._renderOccurrenceStatus(name, { state: "abort", stale: false, reason: outcome.reason || null, refreshId: refresh.id });
      } else if (outcome.outcome) {
        this._renderOccurrenceStatus(name, {
          state: "error",
          stale: false,
          reason: outcome.reason || (outcome.stage ? { stage: outcome.stage } : null),
          refreshId: refresh.id,
        });
      }
    }
    if (payload.status && payload.status !== "COMPLETED") {
      this._publishNotification({
        scope: "refresh",
        severity: payload.status === "FAILED" ? "error" : "warning",
        code: "refresh." + String(payload.status).toLowerCase(),
        message: "the refresh ended " + payload.status,
        retryable: payload.status !== "ABORTED",
        recover: payload.status === "ABORTED" ? null : "retry",
        refreshId: refresh.id,
      });
    } else {
      this._publishNotification({
        scope: "refresh",
        severity: "info",
        code: "refresh.completed",
        message: "the refresh completed",
        retryable: false,
        recover: null,
        dedupe: "refresh.completed." + refresh.id,
        refreshId: refresh.id,
      });
    }
  };

  /** The authority guard cut the READ; the refresh runs on — content kept, nothing spins. */
  DashboardInstance.prototype._onRevoked = function (refreshId) {
    var refresh = this._refreshes[refreshId];
    if (!refresh || refresh.ended) return;
    this._interrupt(refreshId, "stream.revoked", "the session lost its authority to read this refresh");
  };

  /** The stream ended WITHOUT `refresh_completed` — a transport failure (§8.3, D45). */
  DashboardInstance.prototype._onStreamEnd = function (refreshId) {
    var refresh = this._refreshes[refreshId];
    if (!refresh || refresh.ended) return;
    this._interrupt(refreshId, "transport.disconnected", "the connection to the refresh was lost");
  };

  DashboardInstance.prototype._onStreamFailure = function (refreshId, error) {
    var refresh = this._refreshes[refreshId];
    if (!refresh || refresh.ended) return;
    var server = error && error.details && error.details.server;
    if (server && server.reason === "never_admissible") {
      // #771 — a never-admissible refusal cannot succeed on retry: the board offers NO recovery,
      // and the message is the runtime's own fixed sentence naming the configuration key — never
      // the error body's (§5.4's sentence rule; the key is the one server value it carries).
      var key = server.key ? String(server.key) : "an unnamed setting";
      this._interrupt(
        refreshId,
        error.code || "transport.status_429",
        "this dashboard needs more executions per refresh than this instance admits (" +
          key +
          "); retrying cannot succeed until an operator raises that setting",
        { retryable: false, recover: null },
      );
      return;
    }
    this._interrupt(refreshId, error && error.code ? error.code : "transport.network", "the refresh stream failed", undefined, error);
  };

  /**
   * Connection loss (D45): retain content, report the interruption for the still-pending targets,
   * offer Retry. Completed targets stay completed; nothing restarts or replays automatically.
   * `outcome` is optional (#771): absent, or `{retryable: true}`, the interruption keeps the
   * Retry offer; only a refusal that cannot succeed on retry passes `{retryable: false,
   * recover: null}` — no other caller does. `error` (D11) carries the person's text and the
   * Retry-After delay into the notification and projects the DISPLAY text.
   */
  DashboardInstance.prototype._interrupt = function (refreshId, code, message, outcome, error) {
    var refresh = this._refreshes[refreshId];
    if (!refresh || refresh.ended) return;
    refresh.ended = true;
    this._closeStream(refreshId);
    var pending = [];
    for (var i = 0; i < refresh.targets.length; i++) {
      var name = refresh.targets[i];
      var occurrence = this._occurrences[name];
      if (!occurrence || occurrence.owner !== refreshId) continue;
      // An "abort" chip is a target still waiting for the server's word (#356: the click no longer ends the
      // refresh), so a dropped stream lists it as pending with the rest — never a chip stuck on "abort".
      if (occurrence.status === "in-progress" || occurrence.status === "success" || occurrence.status === "abort") {
        occurrence.status = "ready";
        occurrence.stale = true;
        try {
          this._adapter.renderStatus({ name: name, type: "visualization" }, { state: "ready", stale: true, reason: null });
        } catch (e) {
          /* isolated */
        }
        pending.push(name);
      }
    }
    this._publishNotification({
      scope: "refresh",
      severity: "error",
      code: code,
      message: message,
      error: error,
      retryable: !outcome || outcome.retryable !== false,
      recover: !outcome || outcome.recover === undefined ? "retry" : outcome.recover,
      refreshId: refreshId,
      pending: pending,
    });
  };

  // ------------------------------------------------------------------------------------------- abort

  /**
   * §8.4: an authenticated intent keyed by the refresh id. The POST is asynchronous and its answer is
   * the honesty boundary (#356): a 202 means explicit cancellation was recorded (`abortAcked`), a 404
   * means it was NOT — the chips say so ("abort not confirmed") and the terminal frame, or the
   * stream's end, decides what really happened. The stream stays open either way: the server's own
   * terminal frame is the truth this runtime renders, never its own click.
   */
  DashboardInstance.prototype.abort = function (refreshId) {
    var refresh = this._refreshes[refreshId];
    if (!refresh || refresh.ended || refresh.abortRequested) return Promise.resolve({ abort_requested: false });
    refresh.abortRequested = true;
    // #473 — the click is a client fact the wire never sends: the dock records the intent, and the
    // acked / not-acked outcome follows (acked here; not-acked as the `abort.not_acked` notification).
    this._streamEvent({ scope: "dashboard", event: "abort_requested", refresh_id: refreshId, applied: true });
    for (var i = 0; i < refresh.targets.length; i++) {
      var name = refresh.targets[i];
      if (this._owns(name, refreshId)) {
        this._renderOccurrenceStatus(name, {
          state: "abort",
          stale: false,
          reason: { code: "abort.requested" },
          refreshId: refreshId,
        });
      }
    }
    var self = this;
    var epoch = this._epoch;
    return this._call(this._abortPath(refreshId), { instance_id: this._instanceId }).then(
      function () {
        if (!self._live(epoch)) return { abort_requested: false };
        refresh.abortAcked = true;
        self._streamEvent({ scope: "dashboard", event: "abort_acked", refresh_id: refreshId, applied: true });
        return { abort_requested: true };
      },
      function (error) {
        if (!self._live(epoch)) return { abort_requested: false };
        // Not recorded: the chips carry the honest reason and the intent may be asked again. A 404
        // (another person's or a finished refresh) publishes nothing — the finished-refresh idempotence;
        // any other failure is reported as the unconfirmed abort it is.
        if (!error || !error.details || error.details.status !== 404) {
          self._publishNotification({
            scope: "refresh",
            severity: "warning",
            code: "abort.not_acked",
            message: "the abort could not be confirmed",
            retryable: false,
            recover: null,
            refreshId: refreshId,
          });
        }
        if (!refresh.ended) {
          refresh.abortRequested = false;
          for (var j = 0; j < refresh.targets.length; j++) {
            var target = refresh.targets[j];
            if (self._owns(target, refreshId)) {
              self._renderOccurrenceStatus(target, {
                state: "abort",
                stale: false,
                reason: { code: "abort.not_confirmed" },
                refreshId: refreshId,
              });
            }
          }
        }
        return { abort_requested: false };
      },
    );
  };

  // -------------------------------------------------------------------------------------- interaction

  /** The runtime wraps the adapter's registration: every callback carries the identity quartet. */
  DashboardInstance.prototype._wrapCallbacks = function () {
    var self = this;
    var adapter = this._adapter;
    var epoch = this._epoch;
    ["edit", "commit", "action"].forEach(function (kind) {
      var capitalized = kind.charAt(0).toUpperCase() + kind.slice(1);
      var register = adapter["on" + capitalized];
      register.call(adapter, function (payload) {
        if (self._disposed) return; // disposal invalidates pending callbacks (record §5.3)
        if (self._adapterFactory && !self._live(epoch)) return;
        if (kind === "action") {
          self._invokeAction(payload && payload.action, { via: "control" });
          return;
        }
        var enriched = {
          instanceId: self._instanceId,
          name: payload && payload.name,
          type: payload && payload.type,
          refreshId: (payload && payload.refreshId) || null,
        };
        var listeners = self._callbacks[kind].slice();
        for (var i = 0; i < listeners.length; i++) {
          if (self._adapterFactory && !self._live(epoch)) return;
          listeners[i](enriched, payload);
        }
        if (kind === "commit" && (!self._adapterFactory || self._live(epoch))) self._onCommitted(enriched);
      });
    });
  };

  /** The host's own listeners for edit/commit callbacks (the runtime's, not the adapter's). */
  DashboardInstance.prototype.on = function (kind, callback) {
    if (kind !== "edit" && kind !== "commit" && kind !== "action") {
      throw this._fail("listener.unknown_kind", "listeners are 'edit', 'commit' and 'action'");
    }
    this._callbacks[kind].push(callback);
    return this;
  };

  /**
   * A committed change (record §4.5): classify parent/leaf from the server metadata. A parent change
   * re-evaluates the set; a leaf change marks occurrences stale without a refresh. An action bound to
   * the control (D42) fires from the commit gesture only, through the gate.
   */
  DashboardInstance.prototype._onCommitted = function (enriched) {
    if (!this._parameters) return;
    var name = enriched.name;
    if (!name) return;
    var parents = this._parameters.parents || [];
    var bound = this._boundActionFor(name);
    // An invalid state is also a reason to re-evaluate: the commit's fresh selections are the way
    // back to a valid state (§5.6 — submission stays blocked until then).
    var invalid = this._parameters.valid === false;
    // #374 — a parameter SET re-evaluates on EVERY commit: the whole selection set goes to the server whatever
    // changed (P27), and an INPUT's own validation answer arrives the same way a parent's re-resolution does.
    if (this._parametersOnly) {
      this._safeEvaluate(null, "parent_change");
      return;
    }
    if (parents.indexOf(name) !== -1 || bound || invalid) {
      // #497 (owner ruling 2026-10-10) — a commit on an invalid state still carries its bound
      // action: `_safeEvaluate` fires it only when the retry comes back valid.
      this._safeEvaluate(bound ? bound.action : null, invalid ? "retry" : "parent_change", name);
      return;
    }
    this._markStale(name);
  };

  DashboardInstance.prototype._boundActionFor = function (parameterName) {
    var controls = (this._config.action_controls || []).filter(function (control) {
      return control && control.parameter === parameterName;
    });
    return controls[0] || null;
  };

  /** The parameter re-evaluation outside the caller's stack; errors reach the runtime-owned path. */
  DashboardInstance.prototype._safeEvaluate = function (actionName, intent, parameterName) {
    var self = this;
    var epoch = this._epoch;
    var previous = this._snapshotSelections(this._parameters);
    (async function () {
      try {
        await self._evaluateParameters(intent || "parent_change");
      } catch (error) {
        if (!self._live(epoch)) return;
        if (isDashboardError(error) && (error.code === "parameters.superseded" || error.code === "parameters.locked")) return;
        // D9 — a 401 here already published the session-ended notification; no second signal.
        if (self._suspended) return;
        self._publishNotification({
          scope: "parameters",
          severity: "error",
          code: error && error.code ? error.code : "parameters.failed",
          // D11 — the relay's fallback is the fixed sentence; the session's baseline is the
          // parameter-set form's server message, the board's fixed sentence (as before this lane).
          error: error,
          message: "the parameter evaluation failed",
          sessionMessage: self._parametersOnly && error && typeof error.message === "string" && error.message
            ? error.message
            : "the parameter evaluation failed",
          retryable: !!(error && error.retryable),
          recover: "retry",
          configurationStale: !!(error && error.configurationStale),
        });
        return;
      }
      if (!self._live(epoch)) return;
      if (parameterName && !self._parametersOnly) {
        // Mark only after the accepted state has been applied. Re-resolved dependents can
        // invalidate other groups too; equal scalar/list values do not widen the scope.
        self._markStale(parameterName);
        var current = self._snapshotSelections(self._parameters);
        Object.keys(current).forEach(function (name) {
          if (name !== parameterName && JSON.stringify(previous[name]) !== JSON.stringify(current[name])) {
            self._markStale(name);
          }
        });
      }
      // A retry that is still invalid fires nothing (the gate would only refuse it aloud).
      var retryStillInvalid = intent === "retry" && self._parameters && self._parameters.valid === false;
      if (actionName && !retryStillInvalid) self._invokeAction(actionName, { via: "parameter_binding" });
    })();
  };

  /** Actions: the dashboard's own refresh actions (§3.2), fired through the gate. */
  DashboardInstance.prototype._invokeAction = function (actionName, meta, waitForStart) {
    var self = this;
    var epoch = this._epoch;
    var action = null;
    (this._config.actions || []).forEach(function (candidate) {
      if (candidate && candidate.name === actionName) action = candidate;
    });
    if (!action || action.type !== "refresh") {
      this._publishNotification({
        scope: "actions",
        severity: "warning",
        code: "actions.unknown",
        message: "no such action",
        retryable: false,
        recover: null,
      });
      return;
    }
    return (async function () {
      try {
        var scope = action.scope === "targets" ? "targets" : "all";
        await self._refresh({ scope: scope, targets: scope === "targets" ? action.targets || [] : [] }, waitForStart);
      } catch (error) {
        if (!self._live(epoch)) return;
        self._publishNotification({
          scope: "actions",
          severity: "error",
          code: error && error.code ? error.code : "actions.failed",
          message: "the action could not start a refresh",
          retryable: !!(error && error.retryable),
          recover: error && error.code === "actions.locked" ? null : "retry",
        });
        if (waitForStart) throw error;
      }
    })();
  };

  /** A parameter change invalidates affected occurrences even without a new refresh (§5.3). */
  DashboardInstance.prototype._markAllStale = function () {
    this._markStale();
  };

  /** D41: a declared scope covers its groups' occurrence members, including nested groups. */
  DashboardInstance.prototype._markStale = function (parameterName) {
    var scopes = this._config.parameter_scopes || {};
    var scoped = parameterName && Object.prototype.hasOwnProperty.call(scopes, parameterName);
    var affected = Object.create(null);
    if (scoped) {
      var groups = Object.create(null);
      (this._config.groups || []).forEach(function (group) { groups[group.name] = group.members || []; });
      var visited = Object.create(null);
      var pending = scopes[parameterName].slice();
      while (pending.length) {
        var member = pending.pop();
        if (visited[member]) continue;
        visited[member] = true;
        if (groups[member]) pending = pending.concat(groups[member]);
        else affected[member] = true;
      }
    }
    var generation = ++this._selectionGeneration;
    var names = Object.keys(this._occurrences);
    for (var i = 0; i < names.length; i++) {
      if (scoped && !affected[names[i]]) continue;
      var occurrence = this._occurrences[names[i]];
      // #550 — recorded whatever the state: an abort chip that a running refresh later restores to
      // success is showing the old selection's data too.
      occurrence.markedAt = generation;
      // An empty result is about the old selection too. Ready cards need no request owner;
      // error/abort keep their issue voice rather than acquiring a parameter-change mark.
      if (carriesStaleMark(occurrence.status)) {
        occurrence.stale = true;
        try {
          this._adapter.renderStatus({ name: names[i], type: "visualization" }, {
            state: occurrence.status,
            stale: true,
            reason: null,
          });
        } catch (e) {
          /* isolated */
        }
      }
    }
  };

  // ----------------------------------------------------------------------------------- notifications

  /**
   * Notifications (record §5.4): structured, instance-scoped, deduplicated per outcome; old attempts
   * never replace a newer attempt's message. Delivered to BOTH the adapter and the init's
   * `onNotification`; recovery intents come back through `recover`.
   */
  DashboardInstance.prototype._publishNotification = function (notification) {
    if (this._disposed) return;
    var epoch = this._epoch;
    // D11 — a notification built from an error projects the DISPLAY text (relay: the person's text or
    // the fixed sentence, never the technical text; session: each path's text as before this lane —
    // `sessionMessage` when the caller gives one, else its fixed sentence) and keeps the person's text
    // and the Retry-After delay beside it, whatever the caller's fixed `message` was.
    var error = notification.error;
    var message = notification.message;
    var userMessage = notification.userMessage;
    var retryAfterSeconds = notification.retryAfterSeconds;
    if (error !== undefined && error !== null) {
      message = this._displayText(error, notification.message, notification.sessionMessage);
      if (userMessage === undefined && error.userMessage !== undefined) userMessage = error.userMessage;
      if (
        retryAfterSeconds === undefined &&
        error.details &&
        typeof error.details.retryAfterSeconds === "number"
      ) {
        retryAfterSeconds = error.details.retryAfterSeconds;
      }
    }
    var enriched = {
      instanceId: this._instanceId,
      scope: notification.scope,
      severity: notification.severity,
      code: notification.code,
      message: message,
      retryable: notification.retryable === true,
      recover: notification.recover || null,
      refreshId: notification.refreshId || null,
      // The occurrence a render warning belongs to (record 2026-11-06 §5.2); null for every other notification.
      name: typeof notification.name === "string" ? notification.name : null,
      pending: notification.pending || null,
      configurationStale: notification.configurationStale === true,
      retryAfterSeconds: typeof retryAfterSeconds === "number" ? retryAfterSeconds : null,
      userMessage: typeof userMessage === "string" ? userMessage : null,
      sessionEnded: notification.sessionEnded === true,
      at: this._env.now(),
    };
    var key = notification.dedupe || notification.code + ":" + notification.scope;
    var previous = this._notifications[key];
    this._notifications[key] = enriched;
    if (
      previous &&
      previous.code === enriched.code &&
      previous.message === enriched.message &&
      previous.recover === enriched.recover
    ) {
      return; // deduplicated — the same outcome twice in a row is one message
    }
    try {
      if (this._adapter) this._adapter.notify(enriched);
    } catch (e) {
      // A throwing notify must not strand the lock or its siblings (record §5.4).
    }
    if (this._epoch !== epoch) return;
    // D16/C1 — `host.onNotification` and its second name `options.onNotification` are ONE hook,
    // called through the seam, which warns once per instance on a throw or a rejection.
    var options = this._options;
    var legacy =
      typeof options.onNotification === "function"
        ? function (n) {
            return options.onNotification(n);
          }
        : null;
    if (this._seam) this._seam.notify(enriched, legacy);
    if (this._epoch !== epoch) return;
    // #473 — the witness rides the SAME deduped, enriched record the other sinks get: failures,
    // connection losses, abort outcomes and recovery offers reach the dock exactly once. The
    // message is the runtime's own fixed sentence — never a raw error body.
    this._streamEvent({
      scope: "dashboard",
      event: "notification",
      severity: enriched.severity,
      code: enriched.code,
      message: enriched.message,
      recover: enriched.recover,
      pending: enriched.pending,
      refresh_id: enriched.refreshId,
      applied: true,
    });
    if (enriched.configurationStale && this._epoch === epoch) {
      // 409: the client reloads — nothing further happens on this instance.
      this._dispose("configuration_stale");
    }
  };

  /** Recovery: the ONLY way a notification's Retry re-enters the runtime (§5.4). */
  DashboardInstance.prototype.recover = function (intent) {
    if (this._disposed) return Promise.reject(this._fail("dashboard.disposed", "the instance is disposed"));
    if (intent === "retry") {
      // D9 — an in-flight recovery (or a suspended instance) coalesces onto the one retry, so
      // overlapping calls never start two refreshes.
      if (this._suspended || this._retrying) return this._recoverSession();
      if (this._adapterFactory && !this._adapter) return this._recoverSession();
      return this.refresh({ scope: "all", targets: [] });
    }
    if (intent === "reload") {
      this._seam.reload();
      return Promise.resolve(undefined);
    }
    return Promise.reject(this._fail("recover.unknown_intent", "recovery intents are 'retry' and 'reload'"));
  };

  // ---------------------------------------------------------------------------------- reset and resize

  /**
   * Reset (§5.8, round one's dashboard-wide scope): restore the parameter state behind the rendered
   * view — the last APPLIED server state — clearing the staleness uncommitted edits introduced,
   * without executing sources or emitting actions. Pre-existing stale/error states other than the
   * edit-staleness stand.
   */
  DashboardInstance.prototype.reset = function () {
    try {
      this._requireActionGate();
    } catch (error) {
      return Promise.reject(error);
    }
    if (!this._baseline) return Promise.resolve(undefined);
    var self = this;
    var restored = this._baselineRenderable();
    var stateAtStart = this._parameters;
    var render;
    try {
      // `restore: true` (#497) tells the composite this is the applied state again, not a new
      // answer: no rejected INPUT text it was holding survives the reset.
      render = Promise.resolve(this._adapter.renderParameters(restored, { restore: true }));
    } catch (error) {
      render = Promise.reject(error);
    }
    return render.then(function () {
      // Ownership: if an evaluation was accepted while the reset's render ran, the NEWER applied
      // state owns the board — the baseline's values must not clobber its revision.
      if (self._disposed || self._parameters !== stateAtStart) return undefined;
      self._setGate({ _parameters: Object.assign({}, self._parameters, { parameters: restored.parameters }) });
      return undefined;
    });
  };

  /** The applied state with the baseline's values in place of any uncommitted edits. */
  DashboardInstance.prototype._baselineRenderable = function () {
    var evaluated = this._parameters;
    if (!evaluated) return null;
    var copy = JSON.parse(JSON.stringify(evaluated));
    var baseline = this._baseline.selections;
    for (var i = 0; i < copy.parameters.length; i++) {
      var parameter = copy.parameters[i];
      var name = parameter && parameter.name;
      if (name && Object.prototype.hasOwnProperty.call(baseline, name) && parameter.state) {
        parameter.state.value = baseline[name];
      }
    }
    return copy;
  };

  DashboardInstance.prototype.resize = function () {
    if (this._disposed) return;
    var names = Object.keys(this._occurrences);
    for (var i = 0; i < names.length; i++) {
      var renderer = this._occurrences[names[i]].renderer;
      if (renderer && typeof renderer.resize === "function") {
        try {
          renderer.resize();
        } catch (e) {
          /* isolated */
        }
      }
    }
    try {
      this._adapter.resize();
    } catch (e) {
      /* isolated */
    }
  };

  // ----------------------------------------------------------------------------------------- disposal

  /**
   * Disposal (record §5.4/§5.5): instance-owned streams closed, timers cleared, pending callbacks
   * invalidated, renderers released, the container unmarked. A late event, response or timer after
   * disposal changes NOTHING.
   */
  DashboardInstance.prototype.dispose = function () {
    this._dispose("host");
  };

  DashboardInstance.prototype._dispose = function (reason) {
    if (this._disposed) return;
    // R1 — disposal is a new, terminal epoch: every held continuation is obsolete and the in-flight
    // recovery settles now. The aborts posted below are issued in this epoch, so they are admitted.
    this._endEpoch();
    this._unregisterPagehide();
    if (this._adapterFactory) {
      this._setGate({ _disposed: true }, false);
      this._retireMount(true);
      this._endUserId = undefined;
      this._config = null;
    }
    var refreshIds = Object.keys(this._refreshes);
    for (var i = 0; i < refreshIds.length; i++) {
      var refresh = this._refreshes[refreshIds[i]];
      if (!refresh.ended) {
        refresh.ended = true;
        // D9 — no sends while the session is suspended: its streams are already closed and nothing
        // is running, so no abort is posted. Otherwise best-effort server cancellation, never awaited
        // (§5.6: cleanup never waits). D13: keepalive so the browser completes it after the page is gone.
        if (!this._suspended) {
          this._callEvenDisposed(this._abortPath(refresh.id), { instance_id: this._instanceId }, undefined, true).catch(function () {});
        }
      }
    }
    var streamIds = Object.keys(this._streams);
    for (var s = 0; s < streamIds.length; s++) this._streams[streamIds[s]].close();
    this._streams = {};
    if (this._lock) {
      // #383 — a parameters-only attempt's stream closes with the instance (the page left; the grace decides).
      this._closeParameterStream(this._lock, "disposed");
      this._clearLockTimer(this._lock);
      this._lock.finished = true;
      this._setGate({ _lock: null }, false);
    }
    var names = Object.keys(this._occurrences);
    for (var n = 0; n < names.length; n++) {
      var renderer = this._occurrences[names[n]].renderer;
      if (renderer && typeof renderer.dispose === "function") {
        try {
          renderer.dispose();
        } catch (e) {
          /* isolated */
        }
      }
    }
    try {
      if (this._adapter) this._adapter.dispose();
    } catch (e) {
      /* isolated */
    }
    this._setGate({ _disposed: true }, false);
    if (this._init.container && this._init.container.removeAttribute) {
      this._init.container.removeAttribute(MOUNTED_ATTRIBUTE);
    }
    this._occurrences = {};
    this._callbacks = { edit: [], commit: [], action: [] };
    // D9 — disposal is terminal: a pending (suspended) `ready` rejects here, so the caller's
    // reference never hangs. A settled `ready` (mounted) is untouched by the rejected call.
    if (this._readyReject) this._readyReject(this._fail("dashboard.disposed", "disposed during bootstrap"));
    else if (!this._ready) this._ready = Promise.reject(this._fail("dashboard.disposed", "disposed during bootstrap"));
  };

  /** Start one adapter generation with two independently detachable paint roots. */
  DashboardInstance.prototype._mountAdapter = function () {
    var host = this._init.container;
    var filters = this._init.parametersContainer || host;
    var doc = host.ownerDocument;
    var roots = {
      container: doc.createElement("div"),
      parametersContainer: doc.createElement("div"),
    };
    this._mountRoots = roots;
    try {
      var factory = this._adapterFactory;
      this._adapter = factory({ container: roots.container, parametersContainer: roots.parametersContainer });
      validateAdapter(this._adapter);
      filters.appendChild(roots.parametersContainer);
      host.appendChild(roots.container);
      this._wrapCallbacks();
    } catch (error) {
      this._retireMount(false);
      throw this._fail("init.invalid", "adapterFactory could not supply a dashboard adapter");
    }
  };

  /** Detach both roots before cancellation or teardown can reach a host callback. */
  DashboardInstance.prototype._retireMount = function (abortRefreshes) {
    var roots = this._mountRoots;
    this._mountRoots = null;
    if (roots) {
      [roots.container, roots.parametersContainer].forEach(function (root) {
        if (root.parentNode) root.parentNode.removeChild(root);
      });
    }
    var adapter = this._adapter;
    var occurrences = this._occurrences;
    var streams = this._streams;
    var refreshes = this._refreshes;
    var requests = this._requests;
    this._adapter = null;
    this._occurrences = {};
    this._refreshes = {};
    this._streams = {};
    this._notifications = {};
    this._baseline = null;
    this._requests = new Set();
    this._layoutMounted = false;
    this._gatePublished = undefined;
    if (this._lock) {
      this._lock.finished = true;
      this._clearLockTimer(this._lock);
    }
    this._setGate({ _lock: null, _parameters: null, _bootstrapped: false }, false);
    Object.values(streams).forEach(function (stream) { stream.close(); });
    var retired = this._fail("parameters.superseded", "the refresh belongs to a retired dashboard mount");
    Object.values(refreshes).forEach(function (refresh) {
      if (refresh.startFailed) refresh.startFailed(retired);
    });
    requests.forEach(function (request) { request.abort(); });
    if (abortRefreshes && !this._suspended) {
      var self = this;
      Object.values(refreshes).forEach(function (refresh) {
        if (!refresh.ended && !refresh.abortRequested) {
          self._callEvenDisposed(self._abortPath(refresh.id), { instance_id: self._instanceId }, undefined, true).catch(function () {});
        }
      });
    }
    Object.values(occurrences).forEach(function (occurrence) { disposeMount(occurrence.renderer); });
    disposeMount(adapter);
  };

  function disposeMount(mount) {
    try {
      if (mount && typeof mount.dispose === "function") Promise.resolve(mount.dispose()).catch(function () {});
    } catch (error) {
      /* A teardown failure cannot retain a retired mount. */
    }
  }

  function validateEndUserId(value) {
    if (typeof value !== "string" || value.length < 1 || value.length > 256 || /[^\x21-\x7e]/.test(value)) {
      throw DashboardError("init.invalid", "endUserId must be 1 to 256 visible ASCII characters");
    }
  }

  /** Change the selected session identity. Stop clears synchronously and does not await a restart. */
  DashboardInstance.prototype.setEndUserId = function (value) {
    if (this._disposed) throw this._fail("dashboard.disposed", "the instance is disposed");
    if (!this._adapterFactory) throw this._fail("init.invalid", "endUserId requires a session dashboard adapter factory");
    if (value !== null) validateEndUserId(value);
    if (this._suspended && value !== null) throw this._fail("session.ended", "the session ended; recover before sending");
    var next = value === null ? undefined : value;
    if (this._endUserId === next) return Promise.resolve(undefined);

    this._endEpoch();
    var epoch = this._epoch;
    this._endUserId = next;
    this._identityStopped = value === null;
    if (value !== null) this._config = null;
    this._retireMount(true);
    if (!this._live(epoch)) return Promise.resolve(undefined);
    if (value === null) {
      this._bootstrap();
      return Promise.resolve(undefined);
    }
    var self = this;
    return new Promise(function (resolve, reject) {
      function settled(error) {
        if (self._settlePick !== settled) return;
        self._settlePick = null;
        if (error) reject(error);
        else resolve(undefined);
      }
      self._settlePick = settled;
      self._bootstrap(settled);
    });
  };

  DashboardInstance.prototype._closeStream = function (refreshId) {
    var stream = this._streams[refreshId];
    if (stream) {
      stream.close();
      delete this._streams[refreshId];
    }
  };

  // ---------------------------------------------------------------------------------------- mounting

  /** The adapter mounts each occurrence's renderer (§10.3) and answers a per-occurrence handle. */
  DashboardInstance.prototype._mountOccurrences = function () {
    var self = this;
    var epoch = this._epoch;
    var visualizations = (this._config && this._config.visualizations) || [];
    var mounts = visualizations.map(function (occurrence) {
      // D9 — idempotent: a recovery re-bootstrap mounts only the occurrences a prior run did not.
      if (self._occurrences[occurrence.name]) return Promise.resolve(undefined);
      return Promise.resolve().then(function () {
        if (!self._live(epoch)) return undefined;
        return self._adapter.mountVisualization(occurrence, occurrence.renderer, {
          number: self._seam.formatNumber,
          date: self._seam.formatDate,
        });
      }).then(function (handle) {
        // R1 — a handle that resolves after a suspension or the disposal belongs to an obsolete
        // attempt: it is RELEASED (its renderer disposed) and never installed; a recovery mounts its own.
        if (!self._live(epoch)) {
          disposeMount(handle);
          return;
        }
        if (!handle || typeof handle.renderData !== "function") {
          throw self._fail("adapter.mount_incomplete", "mountVisualization returned no renderer for '" + occurrence.name + "'", {
            name: occurrence.name,
          });
        }
        self._occurrences[occurrence.name] = {
          occurrence: occurrence,
          renderer: handle,
          owner: null,
          status: "ready",
          stale: false,
        };
      });
    });
    return Promise.all(mounts).then(function () {
      return undefined;
    });
  };

  // ----------------------------------------------------------------------------------------- init

  /**
   * `init` (§10.2). Returns the instance immediately; `instance.ready` resolves after the barrier.
   * Re-initialising an OWNED container is refused (`DashboardAlreadyMounted`).
   */
  function init(options) {
    if (!isPlainObject(options)) throw DashboardError("init.invalid", "init requires an options object");
    if (!isPlainObject(options.server)) throw DashboardError("init.invalid", "init requires server");
    if (!isPlainObject(options.dashboard)) throw DashboardError("init.invalid", "init requires dashboard");
    if (!options.container || typeof options.container.setAttribute !== "function") {
      throw DashboardError("init.invalid", "init requires a container element");
    }
    if (options.container.getAttribute(MOUNTED_ATTRIBUTE)) {
      var mounted = new Error("the container already mounts a dashboard instance");
      mounted.name = "DashboardAlreadyMounted";
      throw mounted;
    }
    var fixtures = options.server.fixtures;
    if (fixtures !== undefined) {
      if (!isPlainObject(fixtures) || !isPlainObject(fixtures.config)) {
        throw DashboardError("init.invalid", "fixtures require a config object");
      }
      if (options.server.baseUrl !== undefined || options.server.credentials !== undefined) {
        throw DashboardError("init.invalid", "fixture mode names no server: no baseUrl, no credentials");
      }
    } else if (!isValidVersion(options.dashboard.version)) {
      // "released" serves the current release; since #369 a positive INTEGER names the version
      // the draft preview is looking at (the server refuses a version the caller may not see).
      // Anything else is refused with a clear error naming what this runtime serves.
      throw DashboardError("init.version_unsupported", 'this runtime serves version "released" or a positive integer version number', {
        requested: String(options.dashboard.version),
      });
    }
    var credentials = options.server.credentials;
    if (fixtures === undefined && credentials !== "session" && !isPlainObject(credentials)) {
      throw DashboardError("init.invalid", 'credentials is "session" or { proxyBaseUrl }');
    }
    if (isPlainObject(credentials) && typeof credentials.proxyBaseUrl !== "string") {
      throw DashboardError("init.invalid", "proxy credentials require proxyBaseUrl");
    }
    var hasAdapter = options.adapter !== undefined;
    var hasFactory = options.adapterFactory !== undefined;
    if (hasAdapter === hasFactory) {
      throw DashboardError("init.invalid", "init requires exactly one of adapter and adapterFactory");
    }
    if (hasFactory) {
      var filters = options.parametersContainer === undefined ? options.container : options.parametersContainer;
      if (fixtures !== undefined || credentials !== "session" || typeof options.adapterFactory !== "function" ||
          !options.container.ownerDocument || typeof options.container.ownerDocument.createElement !== "function" ||
          typeof options.container.appendChild !== "function" || !filters || typeof filters.appendChild !== "function") {
        throw DashboardError("init.invalid", "adapterFactory requires a session dashboard and valid mount containers");
      }
    } else validateAdapter(options.adapter);
    if (options.endUserId !== undefined) {
      validateEndUserId(options.endUserId);
      if (!hasFactory) throw DashboardError("init.invalid", "endUserId requires a session dashboard adapter factory");
    }
    // Record 2026-11-14 §4.11: the chart kind draws with the client library's own engine; a host's chart library is
    // not an option any more, and a host that still passes one is told so rather than silently ignored.
    if (options.charts !== undefined) {
      throw DashboardError("init.invalid", "charts is no longer an option: charts are drawn by the datapipelines client library");
    }
    var host = validateHost(options.host, credentials === "session");
    if (
      typeof host.onNotification === "function" &&
      options.options &&
      typeof options.options.onNotification === "function"
    ) {
      throw DashboardError("init.invalid", "host.onNotification and options.onNotification are the same hook; give one");
    }
    var seam = hostSeam(host, options.container);

    var env = {
      uuid: randomUuid,
      now: nowMillis,
      seam: seam,
      setTimeout: function (fn, ms) {
        return setTimeout(fn, ms);
      },
      clearTimeout: function (id) {
        clearTimeout(id);
      },
      renderers: REGISTERED_RENDERERS,
    };

    var instance = new DashboardInstance(options, env);
    if (hasFactory) {
      try {
        instance._mountAdapter();
      } catch (error) {
        instance._unregisterPagehide();
        throw error;
      }
    }
    options.container.setAttribute(MOUNTED_ATTRIBUTE, instance._instanceId);
    if (!hasFactory) instance._wrapCallbacks();
    instance._bootstrap();
    return instance;
  }

  /**
   * #374 — `initParameters` (the parameter-set workspace's entry, workspace spec §6.3): the SAME instance machinery
   * (adapter contract, attempt generation, lock, absolute deadline, supersede-by-newest) pointed at a parameter SET
   * instead of a dashboard, so there is one renderer and one copy of the attempt logic. Differences from `init`,
   * all of them narrowings: `parameterSet: { id, version }` replaces `dashboard` (the version is a positive integer,
   * ALWAYS — a form never relies on the server's served-version default), and there is no configuration, no
   * visualization and no action. #383 — the one call is the OBSERVED evaluation `POST
   * /api/v1/parameter-sets/{id}/evaluations` (rest-api §21.5) with `{ version, selections, evaluation_id,
   * instance_id }`: the cascade arrives as frames (`evaluation_started` … `evaluation_completed`), a frame whose
   * `evaluation_id` is not the current attempt's is dropped before it touches anything, `evaluation_completed`'s
   * response resolves the attempt exactly as the plain evaluate's did, a superseded attempt's stream is closed
   * (the server's disconnect grace then aborts it), and a stream that ends without a terminal frame is the
   * dashboards §6.6 transport-failure path. Credentials are the session's, exactly as `init` carries them (the
   * double-submit CSRF cookie read by `_openStream`); a proxy or fixture transport is refused — this entry has
   * neither. `options.onStreamEvent(info)` is the host's optional frame witness (every frame and stream fact,
   * `{evaluation_id, event, name?, applied, …}`) for the page's frame log. Re-initialising an OWNED container
   * is refused (`DashboardAlreadyMounted`).
   */
  function initParameters(options) {
    if (!isPlainObject(options)) throw DashboardError("init.invalid", "initParameters requires an options object");
    if (options.endUserId !== undefined || options.adapterFactory !== undefined) {
      throw DashboardError("init.invalid", "identity and adapterFactory require a session dashboard");
    }
    if (!isPlainObject(options.server)) throw DashboardError("init.invalid", "initParameters requires server");
    if (!isPlainObject(options.parameterSet) || typeof options.parameterSet.id !== "string" || options.parameterSet.id === "") {
      throw DashboardError("init.invalid", "initParameters requires parameterSet.id");
    }
    var version = options.parameterSet.version;
    if (typeof version !== "number" || !isFinite(version) || version < 1 || version % 1 !== 0) {
      throw DashboardError("init.version_unsupported", "initParameters requires a positive integer parameterSet.version", {
        requested: String(version),
      });
    }
    if (!options.container || typeof options.container.setAttribute !== "function") {
      throw DashboardError("init.invalid", "initParameters requires a container element");
    }
    if (options.container.getAttribute(MOUNTED_ATTRIBUTE)) {
      var mounted = new Error("the container already mounts a dashboard instance");
      mounted.name = "DashboardAlreadyMounted";
      throw mounted;
    }
    if (options.server.credentials !== "session" || options.server.fixtures !== undefined) {
      throw DashboardError("init.invalid", 'initParameters takes credentials: "session" and no fixtures');
    }
    validateAdapter(options.adapter);
    var host = validateHost(options.host, true);
    if (
      typeof host.onNotification === "function" &&
      options.options &&
      typeof options.options.onNotification === "function"
    ) {
      throw DashboardError("init.invalid", "host.onNotification and options.onNotification are the same hook; give one");
    }
    var seam = hostSeam(host, options.container);
    var env = {
      uuid: randomUuid,
      now: nowMillis,
      seam: seam,
      setTimeout: function (fn, ms) { return setTimeout(fn, ms); },
      clearTimeout: function (id) { clearTimeout(id); },
      renderers: REGISTERED_RENDERERS,
    };
    var instance = new DashboardInstance(options, env);
    instance._parametersOnly = true;
    options.container.setAttribute(MOUNTED_ATTRIBUTE, instance._instanceId);
    instance._wrapCallbacks();
    instance._bootstrapParameters();
    return instance;
  }

  // --------------------------------------------------------------------- renderer registration

  var REGISTERED_RENDERERS = {};

  /**
   * Renderer registration: the first-party adapters call this at load — `kind`, the major `version`
   * the wire's `renderer.version` is matched against, and `create(context) → {renderData(occurrenceRef, rows,
   * bindings), renderEmpty()?, renderStatus?, resize?, dispose?}` (#852: `rows` is the data frame's row count,
   * `bindings` its columnar `{path: [values]}`). A host registers its own kind the same way, before init.
   */
  function registerRenderer(spec) {
    if (!isPlainObject(spec) || typeof spec.kind !== "string" || typeof spec.create !== "function") {
      throw DashboardError("renderer.invalid_registration", "registerRenderer requires { kind, version, create }");
    }
    REGISTERED_RENDERERS[spec.kind] = {
      kind: spec.kind,
      version: spec.version === undefined ? "1" : String(spec.version),
      create: spec.create,
    };
    return api;
  }

  // ------------------------------------------------------------- the composite's host-width rule (#412)

  /** The spec's §3.2: below `layout.breakpoint_px` every item spans the full width in grid order. */
  var DEFAULT_BREAKPOINT_PX = 640;

  /** The server's range (DashboardRules: 1..MAX_BREAKPOINT_PX); a value outside it never reaches a query. */
  var MIN_BREAKPOINT_PX = 1;
  var MAX_BREAKPOINT_PX = 10000;

  /** The grid's gap: the design system's spacing step, inline (CSSOM is CSP-clean); `1rem` where no tokens load. */
  var GRID_GAP = "var(--space-4, 1rem)";

  /**
   * The breakpoint as a NUMBER, clamped to the server's range: absent (the wire omits a null) or not
   * a finite number is the default. Only this number is ever written into a media query.
   */
  function layoutBreakpointPx(layout) {
    var value = layout ? layout.breakpoint_px : undefined;
    if (typeof value !== "number" || !isFinite(value)) return DEFAULT_BREAKPOINT_PX;
    return Math.min(MAX_BREAKPOINT_PX, Math.max(MIN_BREAKPOINT_PX, Math.round(value)));
  }

  /**
   * Defers ResizeObserver work to a frame: changing the observed host's layout inside the callback
   * can cause another observation. Hosts without requestAnimationFrame use a task instead. D14: the
   * frame is the CONTAINER's window's (the client may run inside a frame it was not loaded in).
   */
  function scheduleResize(callback, win) {
    if (win && typeof win.requestAnimationFrame === "function") {
      win.requestAnimationFrame(callback);
      return;
    }
    setTimeout(callback, 0);
  }

  /**
   * Each slot's placement. Stored: the item's own column and row span. Collapsed: every item spans all
   * `columns`, stacked in GRID ORDER — by row (`y`), then column (`x`), the configuration's order
   * breaking a tie — each keeping its own row span `h`, so the row unit and every slot's height stand.
   */
  function placeGridSlots(items, slots, defaultSlot, columns, collapsed) {
    // The default slot (occurrences with no grid entry) auto-places after the items; collapsed, it
    // spans the full width like them. Empty, dashboards.css hides it either way.
    defaultSlot.style.gridColumnEnd = collapsed ? "span " + Number(columns) : "";
    if (!collapsed) {
      for (var i = 0; i < items.length; i++) {
        var item = items[i];
        var style = slots[i].style;
        style.gridColumnStart = typeof item.x === "number" ? String(item.x + 1) : "";
        style.gridColumnEnd = typeof item.w === "number" ? "span " + Number(item.w) : "";
        style.gridRowStart = typeof item.y === "number" ? String(item.y + 1) : "";
        style.gridRowEnd = typeof item.h === "number" ? "span " + Number(item.h) : "";
      }
      return;
    }
    var order = [];
    for (var j = 0; j < items.length; j++) order.push(j);
    order.sort(function (a, b) {
      var ya = Number(items[a].y) || 0;
      var yb = Number(items[b].y) || 0;
      if (ya !== yb) return ya - yb;
      var xa = Number(items[a].x) || 0;
      var xb = Number(items[b].x) || 0;
      return xa !== xb ? xa - xb : a - b;
    });
    var row = 1;
    for (var k = 0; k < order.length; k++) {
      var stacked = items[order[k]];
      var rows = typeof stacked.h === "number" && stacked.h > 0 ? Number(stacked.h) : 1;
      var placed = slots[order[k]].style;
      placed.gridColumnStart = "1";
      placed.gridColumnEnd = "span " + Number(columns);
      placed.gridRowStart = String(row);
      placed.gridRowEnd = "span " + rows;
      row += rows;
    }
  }

  /**
   * The first-party composite adapter (§10.3): the object a host passes to `init` when it wants the
   * shipped renderers. `adapters(container)` takes the SAME element init will mount — the composite
   * builds its grid into it. `adapters(container, { parametersContainer })` (#473) additionally
   * names the element that hosts the parameters pane, so a page can keep the controls in their own
   * panel outside the grid container; absent, the pane mounts into `container` as before. The
   * contract functions are the composite's; `mountVisualization` and `renderData` dispatch by the
   * occurrence's renderer kind to the registered implementations; the layout, parameters, card
   * presentation, callbacks and notifications are the composite's own (a grid host for the layout,
   * text-only controls for the parameters, `textContent` everywhere).
   */
  function adapters(container, adapterOptions) {
    // #374 — `provenance: true` (the parameter-set workspace's form) adds each row's value ORIGIN and RESET marks;
    // absent, the board's rows render exactly as before.
    var provenance = !!(adapterOptions && adapterOptions.provenance === true);
    // D14 — every element comes from the CONTAINER's own document, every frame/observer from its own
    // window, so the client works inside a frame whose page it was not loaded in.
    var ownerDoc = container && container.ownerDocument ? container.ownerDocument : typeof document !== "undefined" ? document : null;
    var ownerWin = (ownerDoc && ownerDoc.defaultView) || (typeof window !== "undefined" ? window : null);
    // #473 — `parametersContainer` (optional) hosts the parameters pane OUTSIDE the layout container:
    // the board page keeps the filters in their own panel, so the grid container's measurements and
    // the parameters pane's position are independent. Absent, the pane mounts into `container` —
    // exactly the pre-#473 behaviour (first child, before the grid).
    var parametersContainer =
      adapterOptions && adapterOptions.parametersContainer ? adapterOptions.parametersContainer : null;
    if (!ownerDoc || typeof ownerDoc.createElement !== "function") {
      throw DashboardError("adapter.no_dom", "the first-party adapter needs a DOM");
    }
    if (!container || typeof container.setAttribute !== "function") {
      throw DashboardError("adapter.no_container", "adapters(container) needs the element init will mount");
    }
    if (parametersContainer && typeof parametersContainer.setAttribute !== "function") {
      throw DashboardError(
        "adapter.no_container",
        "adapters({parametersContainer}) needs the element that hosts the parameters pane",
      );
    }
    // #1065 D4 — the client library's stylesheet applies only inside the elements handed here: its rules are scoped
    // under the class `dp-scope`, which both elements carry from now on. Dispose removes it from an element only when
    // it was added here, so a host that wrote the class itself keeps it.
    var scopedElements = [];
    var markScope = function (element) {
      var classes = typeof element.className === "string" ? element.className : "";
      if ((" " + classes + " ").replace(/\s+/g, " ").indexOf(" dp-scope ") !== -1) return;
      element.className = classes.trim() ? classes.trim() + " dp-scope" : "dp-scope";
      scopedElements.push(element);
    };
    markScope(container);
    if (parametersContainer) markScope(parametersContainer);
    var implemented = {};
    var listeners = { edit: null, commit: null, action: null };
    var notifications = [];
    var actionControls = [];
    var actionsRoot = null;
    // #548 — the runtime gate's availability, as `renderActionAvailability` last reported it (open until it does),
    // the rebuilt row's buttons and note, and the per-adapter counter its note ids are minted from.
    var actionAvailability = { available: true, reason: null };
    var actionButtons = [];
    var actionsNote = null;
    var actionsNoteId = null;
    var actionsNoteCounter = 0;
    // Radio groups are named PER ADAPTER: two composites in one document (two boards, a preview
    // beside a board) must never share a native radio group — one instance's pick would clear the
    // other's. The token is stable for the adapter's lifetime, so re-renders regroup correctly.
    // It also namespaces the cards' aria ids (#473): two boards never collide.
    var radioGroupToken = randomUuid();
    // #473 — per-occurrence card DOM ({ card, body, chip, message, timer, generation, heading }),
    // keyed by occurrence name; the cards map is the ONLY lookup renderStatus needs (no selector
    // walk), and the generation counter retires a card's pending accent timer on every new status.
    var cards = {};
    // #497 (a), owner ruling 2026-10-10 — an INPUT's typed text the server rejected stays in its
    // field beside the server's error for it, while the reads answer the last valid value. Keyed by
    // parameter name: `committedTexts` holds the text each INPUT's change gesture committed (the
    // text that travelled, recorded where it is sent rather than in `read`, which every refresh
    // body also calls); `heldRejections` holds `{ text, errors, value }` until the field changes,
    // the server's resolved value moves off `value`, or a restore render drops it.
    var committedTexts = {};
    var heldRejections = {};

    /** The row's held rejection after this response, or null — see `heldRejections`. */
    function holdRejected(name, definitionState) {
      var errors = definitionState.errors && definitionState.errors.length ? definitionState.errors : null;
      var hasCommitted = Object.prototype.hasOwnProperty.call(committedTexts, name);
      var committed = committedTexts[name];
      delete committedTexts[name];
      if (hasCommitted) {
        if (errors) heldRejections[name] = { text: committed, errors: errors, value: definitionState.value };
        else delete heldRejections[name];
      } else {
        var prior = heldRejections[name];
        if (prior && (errors || wireKey(prior.value) !== wireKey(definitionState.value))) delete heldRejections[name];
      }
      return heldRejections[name] || null;
    }

    /**
     * #473 — the card's status treatment. The chip keeps its element, `role=status`, text and
     * `data-dp-state` exactly as before (tests and assistive tech read them); what changes is the
     * PRESENTATION around it: a state class on the card (border colour/animation), a persistent
     * in-card message for failure/no-data/stale, and a LOUD accent border that settles after
     * ERROR_ACCENT_MS while the message stays. The chip is never shown (#536: CSS hides it
     * visually in every state), never colour-only: the message text and the chip's
     * `data-dp-state` carry the fact. #536 — the class words are the wire's state words
     * (`--abort`, `--no-data`), the ONE vocabulary dashboards.css styles, pinned by
     * DashboardCardStateVocabularyTest.
     */
    function applyCardStatus(card, status) {
      // Any new status retires the pending accent timer of the previous one.
      card.generation += 1;
      if (card.timer) {
        clearTimeout(card.timer);
        card.timer = null;
      }
      var state = status.state;
      var stale = status.stale === true;
      var classes = "dp-dashboard-card";
      var message = "";
      var loud = false;
      if (state === "in-progress") {
        classes += " dp-dashboard-card--busy";
        card.card.setAttribute("aria-busy", "true");
        // The retained result stays visible while the new one loads — say so, rather than
        // leaving the viewer to guess whether the chart is old or new.
        message = card.body && card.body.firstChild ? "Loading — showing the previous result." : "Loading…";
      } else {
        card.card.removeAttribute("aria-busy");
        if (state === "success") {
          classes += " dp-dashboard-card--success";
          // The runtime settles success → ready after SUCCESS_SETTLE_MS; the accent rides along.
        } else if (state === "error") {
          classes += " dp-dashboard-card--error";
          loud = true;
          message = cardStatusText(status.reason, "could not load this visualization");
        } else if (state === "abort") {
          classes += " dp-dashboard-card--abort";
          loud = true;
          message = "Refresh cancelled.";
        } else if (state === "no-data") {
          // Its dashed quiet rule follows --stale in the sheet and would hide the stale border.
          if (!stale) classes += " dp-dashboard-card--no-data";
          message = "No data for this selection.";
        }
        if (stale && (state === "ready" || state === "success" || state === "no-data")) {
          classes += " dp-dashboard-card--stale";
          message = "Showing out-of-date data.";
        }
      }
      card.card.className = classes;
      card.message.textContent = message;
      if (loud) {
        // Loud now, quiet later — but the message (and the quiet issue border) persist.
        var gen = card.generation;
        card.timer = setTimeout(function () {
          if (card.generation !== gen) return; // a newer status owns the card now
          card.timer = null;
          card.card.className = "dp-dashboard-card dp-dashboard-card--has-issue" + (stale ? " dp-dashboard-card--stale" : "");
        }, ERROR_ACCENT_MS);
      }
    }

    /** The safe failure sentence: words from a fixed dictionary plus the wire's CODE — never a raw message. */
    function cardStatusText(reason, fallback) {
      if (!reason || !reason.code) return fallback;
      // An engine refusal's fixed sentence (record 2026-11-14 §4.3), checked by engineRefusal; set as text.
      if (REFUSAL_REASONS !== null && REFUSAL_REASONS.has(reason)) return reason.sentence;
      var text = STATUS_CODE_TEXT[reason.code] || reason.code;
      if (reason.stage && reason.stage !== "refresh") text += " (" + reason.stage + ")";
      return text + ".";
    }

    function ensure(kind) {
      var implementation = REGISTERED_RENDERERS[kind];
      if (!implementation) throw DashboardError("renderer.unsupported", "no renderer is registered for '" + kind + "'");
      return implementation;
    }

    // The host observer mountLayout added (#412); disconnected by dispose or a subsequent mountLayout.
    var resizeObservation = null;

    function stopResizeObservation() {
      if (!resizeObservation) return;
      resizeObservation.active = false;
      resizeObservation.observer.disconnect();
      resizeObservation = null;
    }

    /** Every mounted handle re-measures its host, each isolated — one renderer's throw stops no other. */
    function resizeMounted() {
      for (var name in implemented) {
        if (!Object.prototype.hasOwnProperty.call(implemented, name)) continue;
        var handle = implemented[name];
        if (handle && typeof handle.resize === "function") {
          try {
            handle.resize();
          } catch (e) {
            /* isolated */
          }
        }
      }
    }

    /** The shared pane mount: button-only boards never call renderParameters. */
    function ensureParametersRoot(adapter) {
      var root = adapter.parametersRoot;
      if (!root) {
        root = adapter.parametersRoot = ownerDoc.createElement("div");
        root.className = "dp-dashboard-parameters";
      }
      // The host's head controls (the drawer Close) stay first; otherwise precede the grid.
      var parent = parametersContainer || adapter.container || adapter.defaultSlot;
      if (parent && root.parentNode !== parent) {
        if (root.parentNode && typeof root.parentNode.removeChild === "function") root.parentNode.removeChild(root);
        if (parametersContainer) parent.appendChild(root);
        else if (typeof parent.insertBefore === "function") parent.insertBefore(root, parent.firstChild);
      }
      return root;
    }

    /**
     * #548 — why a button is unavailable, one fixed sentence per gate refusal (written with textContent). Owner
     * decision V3: only the state the person can fix is shown; the transient two are described, not shown.
     */
    var ACTION_AVAILABILITY_SENTENCES = {
      "actions.locked": "Applying is paused while the parameters are checked.",
      "actions.not_ready": "The dashboard is still loading.",
      "parameters.invalid": "Fix the parameter errors to apply.",
    };
    var ACTION_AVAILABILITY_SHOWN = { "parameters.invalid": true };

    /**
     * #548 — the row's buttons and note take the current availability. An unavailable button carries the
     * ATTRIBUTE `aria-disabled` (never the `disabled` property: a person who just Tabbed onto Apply keeps focus)
     * and is described by the note; an available one carries neither and the note is empty.
     */
    function applyActionAvailability() {
      if (!actionsNote) return;
      var available = actionAvailability.available;
      var reason = available ? null : actionAvailability.reason;
      var sentence = reason && Object.prototype.hasOwnProperty.call(ACTION_AVAILABILITY_SENTENCES, reason)
        ? ACTION_AVAILABILITY_SENTENCES[reason]
        : "";
      actionsNote.textContent = sentence;
      actionsNote.className = ACTION_AVAILABILITY_SHOWN[reason]
        ? "dp-dashboard-actions-note"
        : "dp-dashboard-actions-note dp-dashboard-actions-note-visually-hidden";
      actionButtons.forEach(function (button) {
        if (available) button.removeAttribute("aria-disabled");
        else button.setAttribute("aria-disabled", "true");
        if (!available && sentence) button.setAttribute("aria-describedby", actionsNoteId);
        else button.removeAttribute("aria-describedby");
      });
    }

    /** Append after every parameter render; replacing controls never leaves a second action row. */
    function appendActionControls(root) {
      if (actionsRoot && actionsRoot.parentNode) actionsRoot.parentNode.removeChild(actionsRoot);
      actionsRoot = null;
      actionButtons = [];
      actionsNote = null;
      actionsNoteId = null;
      if (!actionControls.length) return;
      actionsRoot = ownerDoc.createElement("div");
      actionsRoot.className = "dp-dashboard-actions";
      actionControls.forEach(function (control) {
        var button = ownerDoc.createElement("button");
        button.className = "ds-button ds-button-primary dp-dashboard-action-control";
        button.setAttribute("type", "button");
        button.setAttribute("data-dp-action-control", control.name);
        button.setAttribute("data-dp-action", control.action);
        button.textContent = control.label || control.name;
        button.addEventListener("click", function (event) {
          // #548 — a press the gate would refuse (keyboard, or programmatic: the design system's pointer-events
          // already stop a mouse) ends here, and stops: the page's filters-panel listener must not unfold the dock.
          if (!actionAvailability.available) {
            if (event && typeof event.stopPropagation === "function") event.stopPropagation();
            return;
          }
          if (listeners.action) listeners.action({ action: control.action, name: control.name, type: "action_control" });
        });
        actionButtons.push(button);
        actionsRoot.appendChild(button);
      });
      actionsNote = ownerDoc.createElement("p");
      actionsNoteId = "dp-actions-note-" + radioGroupToken + "-" + ++actionsNoteCounter;
      actionsNote.setAttribute("id", actionsNoteId);
      actionsRoot.appendChild(actionsNote);
      applyActionAvailability();
      root.appendChild(actionsRoot);
    }

    return {
      /**
       * The layout: a CSS grid container from the system layout (columns, breakpoint §3.2). Below
       * `breakpoint_px` (640 when absent) every item spans the full width in grid order (#412); the
       * composite host's width decides, and a crossing re-places the slots and resizes mounted renderers.
       * A zero-width host keeps its stored grid until it is laid out. Without ResizeObserver the stored
       * grid always holds; the observer is disconnected by `dispose`.
       */
      mountLayout: function (layout) {
        this.root = ownerDoc.createElement("div");
        this.root.className = "dp-dashboard";
        var columns = layout && layout.columns ? layout.columns : 12;
        this.root.style.display = "grid";
        this.root.style.gridTemplateColumns = "repeat(" + Number(columns) + ", minmax(0, 1fr))";
        this.root.style.gap = GRID_GAP;
        this.grid = {};
        var items = (layout && layout.grid) || [];
        var slots = [];
        for (var i = 0; i < items.length; i++) {
          var item = items[i];
          var slot = ownerDoc.createElement("div");
          slot.className = "dp-dashboard-slot";
          slot.setAttribute("data-dp-slot", item.name);
          this.root.appendChild(slot);
          this.grid[item.name] = slot;
          slots.push(slot);
        }
        // Occurrences and controls without a grid entry flow into the default slot order.
        var defaultSlot = ownerDoc.createElement("div");
        defaultSlot.className = "dp-dashboard-slot";
        this.root.appendChild(defaultSlot);
        this.defaultSlot = defaultSlot;
        stopResizeObservation();
        this.container = container;
        container.appendChild(this.root);
        var ResizeObserverType = ownerWin && ownerWin.ResizeObserver ? ownerWin.ResizeObserver : null;
        var breakpointPx = layoutBreakpointPx(layout);
        var initialWidth = Number(container.clientWidth) || 0;
        var collapsed = typeof ResizeObserverType === "function" && initialWidth > 0 && initialWidth < breakpointPx;
        placeGridSlots(items, slots, defaultSlot, columns, collapsed);
        if (typeof ResizeObserverType === "function") {
          var observation = {
            active: true,
            observer: null,
            frameQueued: false,
            pendingWidth: initialWidth,
            laidOut: initialWidth > 0,
            collapsed: collapsed,
          };
          observation.observer = new ResizeObserverType(function (entries) {
            if (!observation.active) return;
            for (var i = 0; i < entries.length; i++) {
              if (entries[i].target === container) observation.pendingWidth = entries[i].contentRect.width;
            }
            if (observation.frameQueued) return;
            observation.frameQueued = true;
            scheduleResize(function () {
              observation.frameQueued = false;
              if (!observation.active) return;
              var width = Number(observation.pendingWidth) || 0;
              if (width <= 0) return;
              var nextCollapsed = width < breakpointPx;
              if (!observation.laidOut) {
                observation.laidOut = true;
                observation.collapsed = nextCollapsed;
                if (nextCollapsed) placeGridSlots(items, slots, defaultSlot, columns, true);
                return;
              }
              if (nextCollapsed === observation.collapsed) return;
              observation.collapsed = nextCollapsed;
              placeGridSlots(items, slots, defaultSlot, columns, nextCollapsed);
              // Only a narrow/wide crossing changes slot widths; each renderer is told so through its `resize`.
              resizeMounted();
            }, ownerWin);
          });
          observation.observer.observe(container);
          resizeObservation = observation;
        }
        return Promise.resolve(undefined);
      },
      mountVisualization: function (occurrence, renderer, format) {
        try {
          var slot = this.grid && this.grid[occurrence.name] ? this.grid[occurrence.name] : this.defaultSlot;
          // #473 — every visualization renders INSIDE a card: a bordered shell with a heading (the
          // authored title, else the pinned visualization's display name, else a renderer label such
          // as the KPI's, else the occurrence name), an optional description, the renderer's own
          // host body, and a message foot. The `data-dp-viz` marker and the status chip keep their
          // DOM relationship (`[data-dp-viz="name"] .dp-dashboard-status`) — the marker moved from
          // the renderer body to the card that now wraps it. #501 — the chip sits on the HEADING
          // line and the foot overlays the body's lower edge, so neither reserves a row: the body
          // keeps the slot's height less one heading line (a 2-row chart keeps #386's plot area).
          var cardEl = ownerDoc.createElement("article");
          cardEl.className = "dp-dashboard-card";
          cardEl.setAttribute("data-dp-viz", occurrence.name);
          var titleId = "dp-card-" + radioGroupToken + "-" + occurrence.name;
          cardEl.setAttribute("aria-labelledby", titleId);
          var head = ownerDoc.createElement("div");
          head.className = "dp-dashboard-card-head";
          var heading = ownerDoc.createElement("h3");
          heading.className = "dp-dashboard-card-title";
          heading.id = titleId;
          heading.textContent = cardHeading(occurrence);
          var description = ownerDoc.createElement("p");
          description.className = "dp-dashboard-card-description";
          description.textContent = (occurrence.description || "").trim();
          var chip = ownerDoc.createElement("div");
          chip.className = "dp-dashboard-status";
          chip.setAttribute("role", "status");
          head.appendChild(heading);
          head.appendChild(chip);
          head.appendChild(description);
          var body = ownerDoc.createElement("div");
          body.className = "dp-dashboard-viz";
          var foot = ownerDoc.createElement("div");
          foot.className = "dp-dashboard-card-foot";
          var message = ownerDoc.createElement("div");
          message.className = "dp-dashboard-card-message";
          foot.appendChild(message);
          cardEl.appendChild(head);
          cardEl.appendChild(body);
          cardEl.appendChild(foot);
          slot.appendChild(cardEl);
          cards[occurrence.name] = {
            card: cardEl,
            body: body,
            chip: chip,
            message: message,
            heading: heading,
            description: description,
            timer: null,
            generation: 0,
          };
          var implementation = ensure(renderer.kind);
          var context = {
            instanceId: null,
            host: body,
            format: format || null,
            occurrence: occurrence,
            notify: this.notify,
            signal: function (name, payload) {
              if (listeners.commit && name === "commit") listeners.commit(payload);
              if (listeners.edit && name === "edit") listeners.edit(payload);
              if (listeners.action && name === "action") listeners.action(payload);
            },
          };
          var handle = implementation.create(context);
          implemented[occurrence.name] = handle;
          return Promise.resolve(handle);
        } catch (error) {
          return Promise.reject(error);
        }
      },
      /**
       * The parameters pane from the WRITER's response (EvaluateResponseJson): one row per
       * parameter — label, control, error text — REBUILT WHOLE on every call, so repeated
       * evaluations and resets replace the owned rows instead of appending duplicates (and no
       * stale listener ever survives a render). The definition is FLAT (`name`, `label`, `type`,
       * `kind`, `cardinality`, `presentation.control`); value/options/hidden/disabled live in
       * `state`; the dashboard's `overrides_applied` wins over the engine's hidden/disabled.
       * Option identity is the TYPED wire value — nothing is stringified through `select.value`:
       * a <select>'s option value is an INDEX into the control's wire values (the typed value
       * never passes through a string form), a checkbox group collects its checked TYPED values,
       * a MULTI reads an array, an unresolved null stays null, and hidden and disabled values are
       * read exactly like any other (D23).
       */
      renderParameters: function (state, renderOptions) {
        // #497 — the runtime's reset restores the applied state: no rejected text survives it.
        if (renderOptions && renderOptions.restore === true) {
          committedTexts = {};
          heldRejections = {};
        }
        var root = ensureParametersRoot(this);
        while (root.firstChild) root.removeChild(root.firstChild);
        this._selectionInputs = {};
        var parameters = (state && state.parameters) || [];
        var overrides = (state && state.overrides_applied) || {};
        var self2 = this;
        for (let i = 0; i < parameters.length; i++) {
          let parameter = parameters[i];
          if (!parameter || !parameter.name) continue;
          let definitionState = parameter.state || {};
          let override = overrides[parameter.name] || {};
          let hidden = override.visible === false || (override.visible === undefined && definitionState.hidden === true);
          let enabled = override.enabled === true || (override.enabled === undefined && definitionState.disabled !== true);
          let controlType =
            parameter.presentation && parameter.presentation.control ? parameter.presentation.control : null;
          let isMulti = parameter.cardinality === "MULTI";
          // #473 — a MULTI/checkbox/radio group is a FIELDSET: its caption is a legend (a <label>
          // may name only ONE control), and every option's text is a <label for> over its own
          // input, so clicking the visible text selects it. Single-control rows keep the label[for]
          // caption with a stable per-instance id (`dp-param-<token>-<name>`).
          let isGroup = isMulti || controlType === "checkboxes" || controlType === "radio";
          let controlId = "dp-param-" + radioGroupToken + "-" + parameter.name;
          let row = ownerDoc.createElement(isGroup ? "fieldset" : "div");
          row.className = "dp-dashboard-parameter";
          row.setAttribute("data-dp-parameter", parameter.name);
          if (isGroup) {
            let legend = ownerDoc.createElement("legend");
            legend.className = "dp-dashboard-parameter-label";
            legend.textContent = parameter.label || parameter.name || "";
            row.appendChild(legend);
          } else {
            let label = ownerDoc.createElement("label");
            label.className = "dp-dashboard-parameter-label";
            label.setAttribute("for", controlId);
            label.textContent = parameter.label || parameter.name || "";
            row.appendChild(label);
          }
          let read = null;
          let heldErrors = null;
          let interactives = [];
          if (parameter.kind === "SELECT") {
            let options = (definitionState.options || []).slice();
            let typedValues = [];
            let byKey = {};
            for (let o = 0; o < options.length; o++) {
              typedValues.push(options[o] && options[o].value !== undefined ? options[o].value : null);
              byKey[wireKey(typedValues[o])] = o;
            }
            let indexOfValue = function (value) {
              return byKey[wireKey(value === undefined ? null : value)];
            };
            let displayText = function (option) {
              return option && option.display_value !== undefined ? option.display_value : String(option ? option.value : "");
            };
            if (isMulti || controlType === "checkboxes") {
              // A MULTI renders a checkbox group; the checked boxes' TYPED values are collected.
              let boxes = [];
              let current = definitionState.value;
              let pickedKeys = {};
              if (Object.prototype.toString.call(current) === "[object Array]") {
                for (let c = 0; c < current.length; c++) pickedKeys[wireKey(current[c])] = true;
              }
              for (let b = 0; b < options.length; b++) {
                let box = ownerDoc.createElement("input");
                box.setAttribute("type", "checkbox");
                box.checked = pickedKeys[wireKey(typedValues[b])] === true;
                if (!enabled) box.disabled = true;
                let boxText = ownerDoc.createElement("label");
                boxText.className = "dp-dashboard-parameter-option-label";
                boxText.setAttribute("for", controlId + "-" + b);
                boxText.textContent = displayText(options[b]);
                box.id = controlId + "-" + b;
                row.appendChild(box);
                row.appendChild(boxText);
                boxes.push({ element: box, value: typedValues[b] });
                interactives.push(box);
              }
              read = function () {
                let picked = [];
                for (let p = 0; p < boxes.length; p++) if (boxes[p].element.checked) picked.push(boxes[p].value);
                return picked;
              };
            } else if (controlType === "radio") {
              let radios = [];
              let selected = indexOfValue(definitionState.value);
              for (let r = 0; r < options.length; r++) {
                let input = ownerDoc.createElement("input");
                input.setAttribute("type", "radio");
                input.setAttribute("name", "dp-param-" + radioGroupToken + "-" + parameter.name);
                input.checked = selected === r;
                if (!enabled) input.disabled = true;
                let radioText = ownerDoc.createElement("label");
                radioText.className = "dp-dashboard-parameter-option-label";
                radioText.setAttribute("for", controlId + "-" + r);
                radioText.textContent = displayText(options[r]);
                input.id = controlId + "-" + r;
                row.appendChild(input);
                row.appendChild(radioText);
                radios.push({ element: input, value: typedValues[r] });
                interactives.push(input);
              }
              read = function () {
                for (let q = 0; q < radios.length; q++) if (radios[q].element.checked) return radios[q].value;
                return null;
              };
            } else {
              // dropdown/list (the derived default included): one <select>; its option value is
              // the INDEX into the wire values.
              let selectControl = ownerDoc.createElement("select");
              // #473 — the themed field appearance (the design system's control), never a bare UA select.
              selectControl.className = "ds-input";
              selectControl.id = controlId;
              let placeholder = ownerDoc.createElement("option");
              placeholder.setAttribute("value", "");
              selectControl.appendChild(placeholder);
              for (let s = 0; s < options.length; s++) {
                let option = ownerDoc.createElement("option");
                option.setAttribute("value", String(s));
                option.textContent = displayText(options[s]);
                selectControl.appendChild(option);
              }
              let selectedIndex = indexOfValue(definitionState.value);
              selectControl.value = selectedIndex === undefined ? "" : String(selectedIndex);
              if (!enabled) selectControl.disabled = true;
              interactives.push(selectControl);
              row.appendChild(selectControl);
              read = function () {
                return selectControl.value === "" ? null : typedValues[Number(selectControl.value)];
              };
            }
          } else if (parameter.type === "BOOLEAN") {
            // The house BOOLEAN control (the schedules form's mould): a tri-state select —
            // "— not given —" / true / false. A two-state control cannot display the unresolved
            // null, and reading one would turn it into false; here all three wire values survive
            // the round trip untouched. The `toggle`/`checkbox` hints are deliberately not
            // honoured yet (P23 lets a renderer ignore a hint): neither shows the third state.
            let booleanSelect = ownerDoc.createElement("select");
            booleanSelect.className = "ds-input";
            booleanSelect.id = controlId;
            let unset = ownerDoc.createElement("option");
            unset.setAttribute("value", "");
            unset.textContent = "— not given —";
            booleanSelect.appendChild(unset);
            let yes = ownerDoc.createElement("option");
            yes.setAttribute("value", "true");
            yes.textContent = "true";
            booleanSelect.appendChild(yes);
            let no = ownerDoc.createElement("option");
            no.setAttribute("value", "false");
            no.textContent = "false";
            booleanSelect.appendChild(no);
            booleanSelect.value =
              definitionState.value === true ? "true" : definitionState.value === false ? "false" : "";
            if (!enabled) booleanSelect.disabled = true;
            interactives.push(booleanSelect);
            row.appendChild(booleanSelect);
            read = function () {
              return booleanSelect.value === "true" ? true : booleanSelect.value === "false" ? false : null;
            };
          } else {
            // INPUT: one free control; the read parses toward the wire type (typedInputRead).
            let free = ownerDoc.createElement("input");
            free.setAttribute("type", "text");
            free.className = "ds-input";
            free.id = controlId;
            let raw = definitionState.value;
            // #497 (a) — a held rejection shows the person's text and keeps the server's error for
            // it; the read answers the last valid value until this field's next change gesture.
            let held = holdRejected(parameter.name, definitionState);
            free.value = held ? held.text : raw === null || raw === undefined ? "" : String(raw);
            if (!enabled) free.disabled = true;
            interactives.push(free);
            let parseFree = typedInputRead(parameter.type, free);
            read = held
              ? function () {
                  return heldRejections[parameter.name] === held ? held.value : parseFree();
                }
              : parseFree;
            if (held) heldErrors = held.errors;
            // Registered before the row's commit listener: the commit's evaluation reads the field.
            free.addEventListener("change", function () {
              delete heldRejections[parameter.name];
              committedTexts[parameter.name] = free.value;
            });
            row.appendChild(free);
          }
          if (hidden) row.style.display = "none";
          if (provenance) {
            // #374 — where the shown value came from (P26) and whether the walk dropped the person's own value.
            // Both are the response's facts, rendered as text and a data attribute — never invented client-side.
            if (definitionState.origin) {
              let origin = ownerDoc.createElement("span");
              origin.className = "dp-dashboard-parameter-origin";
              origin.setAttribute("data-dp-origin", String(definitionState.origin));
              origin.textContent = ORIGIN_LABELS[definitionState.origin] || String(definitionState.origin);
              row.appendChild(origin);
            }
            if (definitionState.reset === true) {
              let reset = ownerDoc.createElement("span");
              reset.className = "dp-dashboard-parameter-reset";
              reset.setAttribute("data-dp-reset", "true");
              reset.setAttribute("role", "status");
              reset.textContent = "reset — the previous selection is no longer valid";
              row.appendChild(reset);
            }
          }
          // #497 — a held rejection's errors are the server's verdict on the text the field shows.
          let rowErrors = heldErrors || definitionState.errors;
          if (rowErrors && rowErrors.length) {
            // #498 — the design system's field-error voice (dashboards.css restates
            // .ds-field-error's tokens): the sentence first, the catalogued code after it in a
            // muted <code> span (data-dp-code carries the codes for the tests). Composed with
            // createElement/textNode only — no server string ever reaches markup. While the row
            // is in error, its design-system controls wear the vendored .ds-input-error
            // (border + focus ring); the bare checkboxes/radios keep their native accent.
            let problem = ownerDoc.createElement("div");
            problem.className = "dp-dashboard-parameter-error";
            problem.setAttribute("role", "alert");
            let codes = [];
            for (let e = 0; e < rowErrors.length; e++) {
              let one = rowErrors[e] || {};
              let code = one.code || "parameter.error";
              codes.push(code);
              if (e > 0) problem.appendChild(ownerDoc.createTextNode(" "));
              // #1135 — an embedded dashboard's errors arrive projected (a fixed sentence per code); a row error with
              // no sentence still says something a person can act on, never only a code.
              problem.appendChild(ownerDoc.createTextNode(one.message ? String(one.message) : PARAMETER_ERROR_FALLBACK));
              let codeSpan = ownerDoc.createElement("code");
              codeSpan.textContent = code;
              problem.appendChild(codeSpan);
            }
            problem.setAttribute("data-dp-code", codes.join(" "));
            let controls = row.querySelectorAll(".ds-input");
            for (let c = 0; c < controls.length; c++) {
              controls[c].className += " ds-input-error";
            }
            row.appendChild(problem);
          }
          // One edit + one commit per change gesture, on every interactive element of the row.
          for (let g = 0; g < interactives.length; g++) {
            interactives[g].addEventListener("change", (function (name) {
              return function () {
                if (listeners.edit && self2._gesture !== name) {
                  listeners.edit({ name: name, type: "parameter" });
                  self2._gesture = name;
                }
                if (listeners.commit) listeners.commit({ name: name, type: "parameter" });
                self2._gesture = null;
              };
            })(parameter.name));
          }
          this._selectionInputs[parameter.name] = read;
          root.appendChild(row);
        }
        appendActionControls(root);
        return Promise.resolve(undefined);
      },
      /** Optional bootstrap hook: controls have already been joined to their refresh actions. */
      renderActionControls: function (controls) {
        actionControls = (controls || []).slice();
        if (actionControls.length || this.parametersRoot) appendActionControls(ensureParametersRoot(this));
      },
      /** #548 — optional: whether the runtime gate would accept a press now, `{ available, reason }`. */
      renderActionAvailability: function (availability) {
        actionAvailability = {
          available: !!(availability && availability.available),
          reason: availability && typeof availability.reason === "string" ? availability.reason : null,
        };
        applyActionAvailability();
      },
      /** Every parameter's current value — hidden and disabled included (D23) — in its WIRE type. */
      readSelections: function () {
        var out = {};
        var reads = this._selectionInputs || {};
        for (var name in reads) {
          if (Object.prototype.hasOwnProperty.call(reads, name)) {
            var read = reads[name];
            out[name] = typeof read === "function" ? read() : read;
          }
        }
        return out;
      },
      onEdit: function (callback) {
        listeners.edit = callback;
      },
      onCommit: function (callback) {
        listeners.commit = callback;
      },
      onAction: function (callback) {
        listeners.action = callback;
      },
      // #852 — the handle's own three arguments (`rows` = the frame's row count, `bindings` = the
      // columnar `{path: [values]}`). The runtime calls the mounted handle directly; this
      // contract function forwards the same three to it.
      renderData: function (occurrenceRef, rows, bindings) {
        var handle = implemented[occurrenceRef.name];
        if (!handle) return Promise.resolve("no-data");
        return Promise.resolve(handle.renderData(occurrenceRef, rows, bindings));
      },
      renderStatus: function (occurrence, status) {
        var handle = implemented[occurrence.name];
        if (handle && typeof handle.renderStatus === "function") {
          handle.renderStatus(occurrence, status);
          return;
        }
        // The composite's own status chip: accessible, not colour-only — and (#473) the card's
        // border/message treatment, driven by the same status. The chip keeps its element, text
        // and `data-dp-state` exactly as before.
        var card = cards[occurrence.name];
        if (!card) return;
        var text = status.state;
        if (status.stale) text += " (stale)";
        if (status.reason && status.reason.code) text += ": " + status.reason.code;
        card.chip.textContent = text;
        card.chip.setAttribute("data-dp-state", status.state);
        applyCardStatus(card, status);
      },
      notify: function (notification) {
        notifications.push(notification);
      },
      // The instance's resize walks the renderers itself; the host observer owns breakpoint placement.
      resize: function () {},
      dispose: function () {
        stopResizeObservation();
        for (var name in implemented) {
          if (Object.prototype.hasOwnProperty.call(implemented, name)) {
            var handle = implemented[name];
            if (handle && typeof handle.dispose === "function") handle.dispose();
          }
        }
        implemented = {};
        // #473 — no card's accent timer may outlive the composite: a disposed card must never
        // reach back into the DOM after its instance is gone.
        var cardNames = Object.keys(cards);
        for (var c = 0; c < cardNames.length; c++) {
          if (cards[cardNames[c]].timer) clearTimeout(cards[cardNames[c]].timer);
        }
        cards = {};
        // The composite removes everything IT mounted — the grid and the parameters pane — so a
        // dispose/re-init cycle leaves exactly one layout/control set. Host-owned DOM (the
        // container itself, a neighbouring instance's subtree) stands untouched.
        if (this.parametersRoot && this.parametersRoot.parentNode && this.parametersRoot.parentNode.removeChild) {
          this.parametersRoot.parentNode.removeChild(this.parametersRoot);
        }
        if (this.root && this.root.parentNode && this.root.parentNode.removeChild) {
          this.root.parentNode.removeChild(this.root);
        }
        // #1065 D4 — the class leaves the elements it was added to, and only those.
        for (var s = 0; s < scopedElements.length; s++) {
          var scoped = scopedElements[s];
          if (typeof scoped.className === "string") {
            scoped.className = scoped.className
              .split(/\s+/)
              .filter(function (word) {
                return word && word !== "dp-scope";
              })
              .join(" ");
          }
        }
        scopedElements = [];
      },
    };
  }

  var api = {
    init: init,
    initParameters: initParameters,
    registerRenderer: registerRenderer,
    adapters: adapters,
    DashboardError: DashboardError,
    isDashboardError: isDashboardError,
    /** Internal, for the node tests: the required-function list and a fresh renderer table. */
    _internal: {
      REQUIRED_ADAPTER_FUNCTIONS: REQUIRED_ADAPTER_FUNCTIONS,
      /** #473 — how long a card's loud error/abort accent lasts before the quiet issue border. */
      ERROR_ACCENT_MS: ERROR_ACCENT_MS,
      /** #536 — how long `success` (the green border) holds before the runtime settles it to ready. */
      SUCCESS_SETTLE_MS: SUCCESS_SETTLE_MS,
      resetRenderers: function () {
        var keys = Object.keys(REGISTERED_RENDERERS);
        for (var i = 0; i < keys.length; i++) delete REGISTERED_RENDERERS[keys[i]];
      },
      renderers: function () {
        return REGISTERED_RENDERERS;
      },
      /** Swap one registration wholesale — the host's instrumentation point (a counting wrapper). */
      replaceRenderer: function (kind, spec) {
        if (!REGISTERED_RENDERERS[kind]) {
          throw DashboardError("renderer.unknown_kind", "no renderer named '" + kind + "' is registered");
        }
        return registerRenderer(Object.assign({ kind: kind }, spec));
      },
      MOUNTED_ATTRIBUTE: MOUNTED_ATTRIBUTE,
      /** #383 — the one parser, exported for the unit tests only; the page never copies it. */
      SseParser: SseParser,
      /** D1 — the seam builder, for the tests (a host-less seam is the default formatters). */
      hostSeam: hostSeam,
    },
  };

  if (typeof module !== "undefined" && module.exports) module.exports = api; // node --test
  if (typeof window !== "undefined") window.DatapipelinesDashboard = api;
})();
