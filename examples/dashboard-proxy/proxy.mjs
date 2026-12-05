#!/usr/bin/env node
/**
 * The dashboard reference relay (L5, #367) — the relay rules of the dashboard-relay document
 * (R1–R25 and, for the client's files, S1–S6, #1119) in one dependency-free Node script
 * (node:http + node:https + node:crypto, Node >= 18). It is an EXAMPLE, not a product: a host
 * application's backend copies it, sets its own env, replaces `whoIsCalling` and the allow-list
 * with its own, and fronts it with its own sign-in and cross-site protection.
 *
 * ## What it does
 *
 * - EXACTLY FOUR routes are relayed, byte-for-byte, under the base path B (R1):
 *     GET  {B}/api/v1/dashboards/{id}/runtime/config
 *     POST {B}/api/v1/dashboards/{id}/runtime/parameters
 *     POST {B}/api/v1/dashboards/{id}/runtime/visualizations   (SSE, streamed as a stream)
 *     POST {B}/api/v1/dashboards/{id}/runtime/refreshes/{refresh}/abort
 *   `{id}` and `{refresh}` must be UUID text. Any other path or method, a non-UUID id, or any
 *   query string is answered by the relay itself with 404 `proxy.not_found` (R2) and no upstream
 *   call. With `RELAY_CLIENT_FILES=on`, the relay also answers GET/HEAD for the client's public
 *   files (S2) — `/js/datapipelines.js`, `/css/datapipelines.css`, the theme sheets and the fonts
 *   — with no key sent upstream (S3).
 * - The key never reaches the browser: `DASHBOARD_KEY` is read from the relay's env and sent as
 *   `DP-API-Key` server-side (R6). Only `Accept` and, on a POST, `Content-Type` travel from the
 *   browser; the relay adds `Accept-Encoding: identity` and a fresh `DP-Correlation-Id`, and
 *   drops every other header (R7) — no `Cookie`, no `Authorization`, no forwarding header, no
 *   `Last-Event-ID`, never a `DP-` header the browser sent. With a signed-in caller the relay adds
 *   `DP-End-User-Id` from `endUserIdFor(caller)` on all four routes (#1124) — its own word, never the browser's.
 * - A POST body above `RELAY_MAX_BODY_BYTES` is refused 413 before any upstream call (R8). The
 *   upstream call verifies the certificate, never follows a redirect (a 3xx becomes 502
 *   `proxy.upstream_invalid`), waits `RELAY_CONNECT_MS` to connect and `RELAY_HEADERS_MS` for the
 *   answer's headers (R9). The stream has no whole-answer limit, only `RELAY_SILENCE_MS` of
 *   silence; the other three routes have `RELAY_ANSWER_MS` for the whole answer (R10).
 * - The answer keeps the upstream's status (R11); passes `Content-Type`, `Retry-After` and
 *   `DP-Correlation-Id` when present, and the relay sets `Cache-Control: no-store, no-transform`,
 *   `X-Accel-Buffering: no` and `X-Content-Type-Options: nosniff` on every answer (R12). The same
 *   three headers are set on the relay's own envelopes. The body is the upstream's bytes, in
 *   order, unchanged (R13). The stream's headers are sent when the upstream's headers arrive, and
 *   each piece is written and flushed as it arrives (R14).
 * - When the browser leaves, the relay closes the upstream request at once — in every phase:
 *   connecting, waiting for headers, reading, or waiting for a slow browser (R16). When the
 *   upstream ends normally the answer ends normally; when it breaks or the silence limit passes
 *   after the answer has started, the browser's connection is cut with no normal end (R17). A
 *   slow browser slows the read from the upstream — one stream holds at most a bounded buffer,
 *   not an unbounded one (R18). At most `RELAY_MAX_STREAMS` streams are open at once (R19).
 * - One JSON log line per request is written to stdout (R24): route, dashboard, status, duration,
 *   bytes, the correlation id, and whether the browser left. Never the key, a body, a selection
 *   or the upstream's message text.
 */
import http from "node:http";
import https from "node:https";
import crypto from "node:crypto";
import fs from "node:fs";

// ----------------------------------------------------------------------------------------- settings

const DP_BASE_URL = process.env.DP_BASE_URL || "";
const DASHBOARD_KEY = process.env.DASHBOARD_KEY || "";
const PORT = process.env.PORT || "8080";
const RELAY_SIGN_IN = process.env.RELAY_SIGN_IN || "";
const RELAY_ALLOWED_DASHBOARDS = process.env.RELAY_ALLOWED_DASHBOARDS || "";
const RELAY_BASE_PATH = process.env.RELAY_BASE_PATH || "";
const RELAY_ALLOWED_ORIGIN = process.env.RELAY_ALLOWED_ORIGIN || "";
const RELAY_MAX_STREAMS = process.env.RELAY_MAX_STREAMS || "100";
const RELAY_MAX_BODY_BYTES = process.env.RELAY_MAX_BODY_BYTES || "262144";
const RELAY_CONNECT_MS = process.env.RELAY_CONNECT_MS || "5000";
const RELAY_HEADERS_MS = process.env.RELAY_HEADERS_MS || "60000";
const RELAY_ANSWER_MS = process.env.RELAY_ANSWER_MS || "60000";
const RELAY_SILENCE_MS = process.env.RELAY_SILENCE_MS || "60000";
const RELAY_CLIENT_FILES = process.env.RELAY_CLIENT_FILES || "off";
// Test-only telemetry (not a deployment setting; the README's test section describes it): a file
// path. When set, each finished request appends one JSON line carrying the retained application
// buffer's high-water mark, so a test can assert the 1 MiB R18 bound directly instead of reading RSS.
const RELAY_BUFFER_TELEMETRY = process.env.RELAY_BUFFER_TELEMETRY || "";

/** One line naming the setting, never its value (the form the original script used). */
function refuseStart(name) {
  console.error(`dashboard-proxy: ${name} is missing or invalid (see the README)`);
  process.exit(2);
}

/** A decimal non-negative safe integer in [min, max], or null. */
function parseInteger(raw, min, max) {
  if (!/^[0-9]+$/.test(raw)) return null;
  const n = Number(raw);
  if (!Number.isSafeInteger(n) || n < min || n > max) return null;
  return n;
}

const UUID_TEXT = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
const UUID_RE = new RegExp(`^${UUID_TEXT}$`, "i");

// DP_BASE_URL must be a base HTTP(S) origin: no userinfo, query or fragment, no path.
if (!DP_BASE_URL) refuseStart("DP_BASE_URL");
let dpOrigin;
try {
  const u = new URL(DP_BASE_URL);
  if (
    (u.protocol !== "http:" && u.protocol !== "https:") ||
    u.username ||
    u.password ||
    u.search ||
    u.hash ||
    (u.pathname !== "/" && u.pathname !== "")
  ) {
    refuseStart("DP_BASE_URL");
  }
  dpOrigin = u.origin;
} catch {
  refuseStart("DP_BASE_URL");
}

if (!DASHBOARD_KEY) refuseStart("DASHBOARD_KEY");

if (RELAY_SIGN_IN !== "none" && RELAY_SIGN_IN !== "header") refuseStart("RELAY_SIGN_IN");

// RELAY_ALLOWED_DASHBOARDS is either a lone "*" (every dashboard the key covers) or a list of UUIDs.
let allowedDashboards = null; // null == "*", every dashboard
if (RELAY_ALLOWED_DASHBOARDS !== "*") {
  const ids = RELAY_ALLOWED_DASHBOARDS.split(",");
  if (ids.some((s) => !UUID_RE.test(s.trim()))) refuseStart("RELAY_ALLOWED_DASHBOARDS");
  allowedDashboards = new Set(ids.map((s) => s.trim()));
}

// RELAY_BASE_PATH is empty, or a normalized absolute mount path: no trailing slash, no empty
// segment, and no dot segment (`.` or `..` as a whole segment) — a non-normalized mount is
// refused before listen, naming only the setting.
if (RELAY_BASE_PATH !== "") {
  const segmentChars = /^\/[a-zA-Z0-9._~-]+(\/[a-zA-Z0-9._~-]+)*$/;
  const hasDotSegment = RELAY_BASE_PATH.split("/").slice(1).some((s) => s === "." || s === "..");
  if (!segmentChars.test(RELAY_BASE_PATH) || hasDotSegment) refuseStart("RELAY_BASE_PATH");
}

// RELAY_ALLOWED_ORIGIN is unset, or an exact HTTP(S) origin.
let allowedOrigin = null;
if (RELAY_ALLOWED_ORIGIN !== "") {
  try {
    const u = new URL(RELAY_ALLOWED_ORIGIN);
    if (
      (u.protocol !== "http:" && u.protocol !== "https:") ||
      u.username ||
      u.password ||
      u.search ||
      u.hash ||
      (u.pathname !== "/" && u.pathname !== "")
    ) {
      refuseStart("RELAY_ALLOWED_ORIGIN");
    }
    allowedOrigin = u.origin;
  } catch {
    refuseStart("RELAY_ALLOWED_ORIGIN");
  }
}

if (RELAY_CLIENT_FILES !== "off" && RELAY_CLIENT_FILES !== "on") refuseStart("RELAY_CLIENT_FILES");

const port = parseInteger(PORT, 0, 65535);
if (port === null) refuseStart("PORT");
const maxStreams = parseInteger(RELAY_MAX_STREAMS, 1, Number.MAX_SAFE_INTEGER);
if (maxStreams === null) refuseStart("RELAY_MAX_STREAMS");
const maxBodyBytes = parseInteger(RELAY_MAX_BODY_BYTES, 1, 262144);
if (maxBodyBytes === null) refuseStart("RELAY_MAX_BODY_BYTES");
const connectMs = parseInteger(RELAY_CONNECT_MS, 1, 2147483647);
if (connectMs === null) refuseStart("RELAY_CONNECT_MS");
const headersMs = parseInteger(RELAY_HEADERS_MS, 1, 2147483647);
if (headersMs === null) refuseStart("RELAY_HEADERS_MS");
const answerMs = parseInteger(RELAY_ANSWER_MS, 1, 2147483647);
if (answerMs === null) refuseStart("RELAY_ANSWER_MS");
const silenceMs = parseInteger(RELAY_SILENCE_MS, 1, 2147483647);
if (silenceMs === null) refuseStart("RELAY_SILENCE_MS");

// The downstream stall deadline is sampled, not evented: Node has no "partial drain" event, so
// while a slow browser is paused the relay polls `res.writableLength` and restarts the deadline on
// any decrease (§6). The interval is a fraction of the silence deadline, clamped so a shortened
// test timer still gets at least one sample before expiry.
const progressPollMs = Math.max(25, Math.min(1000, Math.floor(silenceMs / 4)));

// --------------------------------------------------------------------------------------- the routes

const ROUTES = [
  { name: "config", method: "GET", shape: "/api/v1/dashboards/{id}/runtime/config" },
  { name: "parameters", method: "POST", shape: "/api/v1/dashboards/{id}/runtime/parameters" },
  { name: "visualizations", method: "POST", shape: "/api/v1/dashboards/{id}/runtime/visualizations", stream: true },
  { name: "abort", method: "POST", shape: "/api/v1/dashboards/{id}/runtime/refreshes/{refresh}/abort" },
];
for (const r of ROUTES) {
  r.exact = new RegExp(`^${r.shape.replace(/\{id\}/g, `(${UUID_TEXT})`).replace(/\{refresh\}/g, `(${UUID_TEXT})`)}$`);
  r.loose = new RegExp(`^${r.shape.replace(/\{id\}/g, "([^/]+)").replace(/\{refresh\}/g, "([^/]+)")}$`);
}

const SET_RUNTIME_HEADERS = {
  "cache-control": "no-store, no-transform",
  "x-accel-buffering": "no",
  "x-content-type-options": "nosniff",
};
const PASS_RESPONSE_HEADERS = ["content-type", "retry-after", "dp-correlation-id"];
const PASS_FILE_HEADERS = ["content-type", "content-length", "etag", "cache-control"];

/** Match the query-less path (base path already stripped) to a runtime route. */
function matchRoute(method, relPath) {
  for (const r of ROUTES) {
    if (r.method !== method || !r.loose.test(relPath)) continue;
    const m = r.exact.exec(relPath);
    if (m) return { ok: true, name: r.name, dashboardId: m[1], refreshId: m[2], stream: r.stream === true };
    return { ok: false, reason: "bad_id" };
  }
  return { ok: false, reason: "not_relayed" };
}

/** The path check for the client's files (S2): the two patterns, written once. */
const FILE_SEGMENT = "[A-Za-z0-9._-]{1,100}";
function isClientFilePath(relPath) {
  if (/^\/js\/datapipelines\.js$/.test(relPath)) return true;
  if (/^\/css\/datapipelines\.css$/.test(relPath)) return true;
  if (/^\/css\/datapipelines-theme-[a-z]{1,40}\.css$/.test(relPath)) return true;
  const font = /^\/vendor\/fonts\/([^/]+)\/([^/]+)$/.exec(relPath);
  if (!font) return false;
  const [, family, file] = font;
  const segment = new RegExp(`^${FILE_SEGMENT}$`);
  return (
    segment.test(family) && family !== "." && family !== ".." &&
    segment.test(file) && file !== "." && file !== ".."
  );
}

/**
 * WHO IS CALLING. This is the one place a host puts its own sign-in check: replace the body with
 * whatever reads the host's session (a cookie, a token, a session store) and return a caller id,
 * or return null when nobody is signed in. This example has two modes (D4): `header` reads the
 * caller from the `x-example-user` request header; `none` admits every caller and the relay
 * prints a warning at start saying so.
 */
function whoIsCalling(req) {
  if (RELAY_SIGN_IN === "none") return "anonymous";
  const user = req.headers["x-example-user"];
  return user && user.length > 0 ? user : null;
}

/**
 * THE END USER'S ID (#1124). The third place a host replaces: return the string Datapipelines receives as
 * `DP-End-User-Id` for `caller` — the id a dashboard's queries filter by — built ONLY from what this relay itself
 * knows about the signed-in person (its own sign-in record), never from the request's body, query or any header
 * other than the sign-in. Return null when there is no person, and no header is sent: here the `none` mode's
 * `anonymous` is not a person, so a dashboard that reads the end user answers `dashboard.end_user.missing`.
 * The relay sets the header on all four upstream requests whenever this returns an id; the browser cannot set it,
 * because R7 drops every `DP-` header the browser sent. Send an id, never a name: the value is stored with each
 * execution like any parameter.
 */
function endUserIdFor(caller) {
  if (RELAY_SIGN_IN === "none") return null;
  return caller;
}

/**
 * MAY THIS PERSON OPEN THIS DASHBOARD. The second place a host replaces for its own rules: return
 * whether `caller` may open `dashboardId`. This example checks the `RELAY_ALLOWED_DASHBOARDS`
 * list (D4); a host swaps in its own lookup.
 */
function isAllowedDashboard(caller, dashboardId) {
  if (allowedDashboards === null) return true;
  return allowedDashboards.has(dashboardId);
}

// -------------------------------------------------------------------------------------- the answers

/**
 * The relay's own answers use the product envelope's smallest form (R21), and carry the same
 * runtime header policy as a forwarded answer (R12, R3): `Cache-Control: no-store, no-transform`,
 * `X-Accel-Buffering: no` and `X-Content-Type-Options: nosniff`.
 */
function respondEnvelope(res, req, status, code, message, details, extraHeaders) {
  if (res.headersSent || res.destroyed || res.writableEnded) {
    if (!res.destroyed) res.destroy();
    return;
  }
  const out = { "content-type": "application/json", ...SET_RUNTIME_HEADERS };
  if (extraHeaders) Object.assign(out, extraHeaders);
  applyCors(req, out);
  res.writeHead(status, out);
  res.end(JSON.stringify({ error: { code, message, details: details || {} } }));
}

/** R25: the exact allowed origin, never "*"; the expose header so the client reads Retry-After and the correlation id. */
function applyCors(req, out) {
  if (allowedOrigin === null) return;
  if (req.headers["origin"] !== allowedOrigin) return;
  out["access-control-allow-origin"] = allowedOrigin;
  out["access-control-expose-headers"] = "Retry-After, DP-Correlation-Id";
  out["vary"] = "Origin";
}

// -------------------------------------------------------------------------------------------- helpers

/** Read a POST body up to `limit` bytes; resolve early with `overflowed` beyond it (R8). */
function readBody(req, limit) {
  return new Promise((resolve) => {
    const chunks = [];
    let total = 0;
    let overflowed = false;
    req.on("data", (chunk) => {
      if (overflowed) return;
      total += chunk.length;
      if (total > limit) {
        overflowed = true;
        resolve({ overflowed: true });
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      if (!overflowed) resolve({ overflowed: false, buffer: Buffer.concat(chunks) });
    });
    req.on("error", () => {
      if (!overflowed) resolve({ overflowed: false, buffer: Buffer.concat(chunks), aborted: true });
    });
  });
}

let openStreams = 0;

/** One JSON log line per request (R24): never the key, a body or the upstream's message text. */
function logRequest(entry) {
  console.log(
    JSON.stringify({
      route: entry.route,
      dashboard: entry.dashboard,
      status: entry.status,
      ms: entry.ms,
      bytes: entry.bytes,
      correlation: entry.correlation,
      left: entry.left,
    }),
  );
}

// ------------------------------------------------------------------------------------- the relay body

function relayUpstream(req, res, opts) {
  return new Promise((resolve) => {
    const { path, headers, passHeaders, setHeaders, stream, cors, meta } = opts;
    const mod = dpOrigin.startsWith("https:") ? https : http;

    let upstreamRes = null;
    let upstreamReq = null;
    // "connect" -> "headers" -> "body" -> "done". Every terminal path sets "done" so that any
    // late callback (a response after a 504, a timer after a disconnect) sees it and stays inert.
    let phase = "connect";
    let finished = false; // the body relay reached a terminal state (normal end or cut)
    let finalized = false; // the log line is out, the slot released, the promise resolved

    let silenceTimer = null;
    let stallTimer = null;
    let answerTimer = null;
    let connectTimer = null;
    let headersTimer = null;

    // Retained-buffer telemetry (R18), test-only: bytes read from upstream vs. handed to res.write,
    // plus Node's own undrained write buffer. The high-water mark is the relay's application hold.
    let readBytes = 0;
    let writtenBytes = 0;
    let retainedHwm = 0;
    let upstreamHwm = 0;
    let downstreamHwm = 0;

    const clearTimers = () => {
      if (silenceTimer) { clearTimeout(silenceTimer); silenceTimer = null; }
      if (stallTimer) { clearTimeout(stallTimer); stallTimer = null; }
      if (answerTimer) { clearTimeout(answerTimer); answerTimer = null; }
      if (connectTimer) { clearTimeout(connectTimer); connectTimer = null; }
      if (headersTimer) { clearTimeout(headersTimer); headersTimer = null; }
    };

    const destroyUpstream = () => {
      if (upstreamRes) { try { upstreamRes.destroy(); } catch { /* already gone */ } }
      if (upstreamReq) { try { upstreamReq.destroy(); } catch { /* already gone */ } }
    };

    const finalize = () => {
      if (finalized) return;
      finalized = true;
      phase = "done";
      clearTimers();
      destroyUpstream();
      if (stream) openStreams -= 1;
      meta.ms = Date.now() - meta.start;
      logRequest(meta);
      if (RELAY_BUFFER_TELEMETRY) {
        try {
          fs.appendFileSync(
            RELAY_BUFFER_TELEMETRY,
            `${JSON.stringify({
              route: meta.route || "file",
              retained_hwm: retainedHwm,
              upstream_hwm: upstreamHwm,
              downstream_hwm: downstreamHwm,
              read_bytes: readBytes,
              written_bytes: writtenBytes,
            })}\n`,
          );
        } catch { /* test aid only; never affects the relay */ }
      }
      resolve();
    };

    // Cancel everything and end the downstream without a normal end (R17). Idempotent.
    const cut = () => {
      if (finalized) return;
      finished = true;
      phase = "done";
      clearTimers();
      destroyUpstream();
      res.destroy();
      finalize();
    };

    // A relay-owned terminal answer: the envelope when nothing is committed, a cut when it is.
    const terminate = (status, code, message, details, extra) => {
      if (finalized) return;
      if (res.headersSent) {
        cut();
        return;
      }
      finished = true;
      phase = "done";
      clearTimers();
      destroyUpstream();
      meta.status = status;
      respondEnvelope(res, req, status, code, message, details, extra);
      finalize();
    };

    const armSilence = () => {
      if (silenceTimer) clearTimeout(silenceTimer);
      if (stallTimer) clearTimeout(stallTimer);
      silenceTimer = setTimeout(() => cut(), silenceMs);
    };
    const armStall = () => {
      if (silenceTimer) clearTimeout(silenceTimer);
      if (stallTimer) clearTimeout(stallTimer);
      stallTimer = setTimeout(() => cut(), silenceMs);
    };

    // The retained-application-buffer accounting (R18): bytes the relay itself holds, in the
    // upstream's readable buffer or the downstream's writable buffer, never double-counted.
    // `upstreamRes.readableLength` is what Node read from the socket but the pump has not pulled;
    // `res.writableLength` is what the pump handed to `res.write` but the transport has not taken.
    // The high-water marks are sampled after each write and during a drain wait.
    const sampleRetained = () => {
      const upstreamHeld =
        upstreamRes && typeof upstreamRes.readableLength === "number" ? upstreamRes.readableLength : 0;
      upstreamHwm = Math.max(upstreamHwm, upstreamHeld);
      downstreamHwm = Math.max(downstreamHwm, res.writableLength);
      retainedHwm = Math.max(retainedHwm, upstreamHeld + res.writableLength);
    };

    // Await the downstream drain. On a stream, while paused, poll the downstream's writable
    // length: a decrease is write progress, which restarts the stall deadline (§6: cut only after
    // `silenceMs` without progress). The upstream silence clock stays suspended throughout (it is
    // cleared when the stall is armed, and re-armed only once the drain completes).
    const waitForDrain = () =>
      new Promise((resolveDrain) => {
        let progressTimer = null;
        let lastWritable = res.writableLength;
        const onDrain = () => finish();
        const onClose = () => finish();
        const finish = () => {
          if (progressTimer) clearTimeout(progressTimer);
          res.off("drain", onDrain);
          res.off("close", onClose);
          resolveDrain();
        };
        if (stream) {
          const sample = () => {
            if (finished || finalized) return;
            sampleRetained();
            if (res.writableLength < lastWritable) {
              lastWritable = res.writableLength;
              armStall();
            }
            progressTimer = setTimeout(sample, progressPollMs);
          };
          progressTimer = setTimeout(sample, progressPollMs);
        }
        res.once("drain", onDrain);
        res.once("close", onClose);
      });

    // R16, attached BEFORE the upstream call: a browser that leaves during connecting, waiting
    // for headers, a blocked read or a drain wait closes the upstream at once, in every phase.
    res.on("close", () => {
      if (finished || finalized) return;
      finished = true;
      meta.left = true;
      phase = "done";
      clearTimers();
      destroyUpstream();
      finalize();
    });

    // R9: the connect deadline.
    connectTimer = setTimeout(() => {
      if (phase !== "connect") return;
      terminate(502, "proxy.upstream_unreachable", "The dashboard service could not be reached.", {});
    }, connectMs);

    // R10: the non-stream routes' whole-answer deadline, from the request start. Terminal: the
    // upstream is destroyed and any late headers are discarded, so the relay keeps serving.
    if (!stream) {
      answerTimer = setTimeout(() => {
        if (finished || finalized) return;
        terminate(504, "proxy.upstream_timeout", "The dashboard service did not answer in time.", {});
      }, answerMs);
    }

    upstreamReq = mod.request(dpOrigin + path, { method: req.method, headers }, (response) => {
      upstreamRes = response;
      if (headersTimer) clearTimeout(headersTimer);
      // A response that arrives after a terminal state (a timeout, a disconnect) is discarded.
      if (phase !== "headers" || finished || finalized) {
        response.destroy();
        return;
      }
      phase = "body";

      // R9: never follow a redirect (301/302/303/307/308). 304 is a cache answer, not a redirect.
      if ([301, 302, 303, 307, 308].includes(response.statusCode)) {
        terminate(502, "proxy.upstream_invalid", "The dashboard service answered with a redirect the relay does not follow.", {});
        return;
      }

      const out = { ...setHeaders };
      for (const name of passHeaders) {
        const v = response.headers[name];
        if (v !== undefined) out[name] = v;
      }
      if (cors !== false) applyCors(req, out);

      meta.status = response.statusCode;
      res.writeHead(response.statusCode, out);
      res.flushHeaders();

      if (stream) armSilence();
      pump();
    });

    upstreamReq.on("socket", (socket) => {
      const onConnected = () => {
        if (phase !== "connect") return;
        phase = "headers";
        if (connectTimer) clearTimeout(connectTimer);
        headersTimer = setTimeout(() => {
          if (phase !== "headers") return;
          terminate(504, "proxy.upstream_timeout", "The dashboard service did not answer in time.", {});
        }, headersMs);
      };
      // A reused keep-alive socket is already connected and never re-emits "connect".
      if (socket.connecting) socket.once("connect", onConnected);
      else if (socket.secureConnecting) socket.once("secureConnect", onConnected);
      else onConnected();
    });

    upstreamReq.on("error", () => {
      if (finalized) return;
      if (phase === "body" || res.headersSent) {
        cut(); // R17: a broken upstream mid-answer.
      } else {
        terminate(502, "proxy.upstream_unreachable", "The dashboard service could not be reached.", {});
      }
    });

    const pump = async () => {
      try {
        for await (const chunk of upstreamRes) {
          if (finished || finalized) return;
          meta.bytes += chunk.length;
          readBytes += chunk.length;
          if (res.write(chunk)) {
            writtenBytes += chunk.length;
            sampleRetained();
            if (stream) armSilence();
          } else {
            // R18: a slow browser pauses the read (backpressure); the stall limit guards a fully
            // stalled reader and restarts on any write progress, sampled in `waitForDrain` (§6).
            writtenBytes += chunk.length;
            sampleRetained();
            if (stream) armStall();
            await waitForDrain();
            if (finished || finalized) return;
            if (stream) armSilence();
          }
        }
        // The upstream ended normally: end the answer normally (R17).
        if (!finished && !finalized) {
          finished = true;
          res.end();
        }
        finalize();
      } catch {
        if (!finished && !finalized) {
          cut(); // R17: a broken upstream mid-answer is a cut connection, never a normal end.
        } else {
          finalize();
        }
      }
    };

    if (req.method === "POST" && opts.body) upstreamReq.write(opts.body);
    upstreamReq.end();
  });
}

// ------------------------------------------------------------------------------------------- handling

function finishRefusal(meta) {
  meta.ms = Date.now() - meta.start;
  logRequest(meta);
}

async function handle(req, res) {
  const meta = {
    route: null,
    dashboard: null,
    status: null,
    ms: 0,
    bytes: 0,
    correlation: crypto.randomUUID(),
    left: false,
    start: Date.now(),
  };

  // R1/R2: parse the request target raw; a query string is refused, never relayed.
  const rawUrl = req.url || "";
  const qIdx = rawUrl.indexOf("?");
  const rawPath = qIdx === -1 ? rawUrl : rawUrl.slice(0, qIdx);
  const hasQuery = qIdx !== -1;

  let relPath = rawPath;
  if (RELAY_BASE_PATH !== "") {
    if (rawPath === RELAY_BASE_PATH) {
      relPath = "/";
    } else if (rawPath.startsWith(RELAY_BASE_PATH + "/")) {
      relPath = rawPath.slice(RELAY_BASE_PATH.length);
    } else {
      meta.status = 404;
      respondEnvelope(res, req, 404, "proxy.not_found", "The dashboard relay serves the four runtime routes only.", { reason: "not_relayed" });
      return finishRefusal(meta);
    }
  }

  if (hasQuery) {
    meta.status = 404;
    respondEnvelope(res, req, 404, "proxy.not_found", "The dashboard relay serves the four runtime routes only.", { reason: "query_string" });
    return finishRefusal(meta);
  }

  // R25: the preflight for the four paths, for the exact allowed origin only.
  if (req.method === "OPTIONS") {
    const preflight = ROUTES.some((r) => r.loose.test(relPath));
    if (preflight && allowedOrigin !== null && req.headers["origin"] === allowedOrigin) {
      meta.status = 204;
      res.writeHead(204, {
        "access-control-allow-origin": allowedOrigin,
        "access-control-allow-methods": "GET, POST",
        "access-control-allow-headers": "Accept, Content-Type, X-Example-User",
        "access-control-expose-headers": "Retry-After, DP-Correlation-Id",
        "vary": "Origin",
      });
      res.end();
      return finishRefusal(meta);
    }
    meta.status = 404;
    respondEnvelope(res, req, 404, "proxy.not_found", "The dashboard relay serves the four runtime routes only.", { reason: "not_relayed" });
    return finishRefusal(meta);
  }

  // D11: the client's public files, no sign-in, no key (S6, S3).
  if (RELAY_CLIENT_FILES === "on" && (req.method === "GET" || req.method === "HEAD")) {
    if (isClientFilePath(relPath)) {
      meta.route = "file";
      const headers = { "accept-encoding": "identity" };
      if (req.headers["accept"] !== undefined) headers["accept"] = req.headers["accept"];
      if (req.headers["if-none-match"] !== undefined) headers["if-none-match"] = req.headers["if-none-match"];
      await relayUpstream(req, res, {
        path: relPath,
        headers,
        passHeaders: PASS_FILE_HEADERS,
        setHeaders: { "x-content-type-options": "nosniff" },
        stream: false,
        cors: false,
        meta,
      });
      return;
    }
  }

  const route = matchRoute(req.method, relPath);
  if (!route.ok) {
    meta.status = 404;
    respondEnvelope(res, req, 404, "proxy.not_found", "The dashboard relay serves the four runtime routes only.", { reason: route.reason });
    return finishRefusal(meta);
  }
  meta.route = route.name;
  meta.dashboard = route.dashboardId;

  // R3: before any upstream call, who is calling.
  const caller = whoIsCalling(req);
  if (caller === null) {
    meta.status = 401;
    respondEnvelope(res, req, 401, "proxy.unauthenticated", "The caller is not signed in.", {});
    return finishRefusal(meta);
  }

  // R4: may this person open this dashboard.
  if (!isAllowedDashboard(caller, route.dashboardId)) {
    meta.status = 404;
    respondEnvelope(res, req, 404, "proxy.not_found", "The dashboard relay serves the four runtime routes only.", { reason: "not_allowed" });
    return finishRefusal(meta);
  }

  // R19: the stream limit.
  if (route.stream && openStreams >= maxStreams) {
    meta.status = 503;
    respondEnvelope(res, req, 503, "proxy.busy", "The relay is at its stream limit.", {}, { "retry-after": "1" });
    return finishRefusal(meta);
  }
  if (route.stream) openStreams += 1;

  // R8: bound the body, byte for byte, before any upstream call.
  let body = null;
  if (req.method === "POST") {
    const read = await readBody(req, maxBodyBytes);
    if (read.overflowed) {
      if (route.stream) openStreams -= 1;
      meta.status = 413;
      respondEnvelope(res, req, 413, "proxy.body_too_large", "The request body is too large.", {});
      return finishRefusal(meta);
    }
    if (read.aborted) {
      if (route.stream) openStreams -= 1;
      meta.status = 500;
      respondEnvelope(res, req, 500, "proxy.failed", "The dashboard relay failed.", {});
      return finishRefusal(meta);
    }
    body = read.buffer;
  }

  // R7: the request headers.
  const headers = {
    "dp-api-key": DASHBOARD_KEY,
    "accept-encoding": "identity",
    "dp-correlation-id": meta.correlation,
  };
  if (req.headers["accept"] !== undefined) headers["accept"] = req.headers["accept"];
  if (req.method === "POST" && req.headers["content-type"] !== undefined) headers["content-type"] = req.headers["content-type"];
  // #1124: the end user's id, from the relay's own sign-in record only (endUserIdFor); never the browser's word.
  const endUser = endUserIdFor(caller);
  if (endUser !== null) headers["dp-end-user-id"] = endUser;

  await relayUpstream(req, res, {
    path: relPath,
    headers,
    body,
    passHeaders: PASS_RESPONSE_HEADERS,
    setHeaders: SET_RUNTIME_HEADERS,
    stream: route.stream,
    cors: true,
    meta,
  });
}

// ----------------------------------------------------------------------------------------------- main

function main() {
  const server = http.createServer((req, res) => {
    handle(req, res).catch(() => {
      respondEnvelope(res, req, 500, "proxy.failed", "The dashboard relay failed.", {});
    });
  });

  server.on("error", (e) => {
    console.error(`dashboard-proxy: could not listen on port ${port}: ${e.code}`);
    process.exit(1);
  });

  server.listen(port, () => {
    // The port actually bound: with PORT=0 the OS picks a free one, and this line is where a caller reads it.
    console.log(`dashboard-proxy listening on :${server.address().port} -> ${DP_BASE_URL} (four runtime routes, key in env)`);
    if (RELAY_SIGN_IN === "none") {
      console.log("dashboard-proxy: RELAY_SIGN_IN=none — the relay has no sign-in; every caller is admitted.");
    }
  });

  return server;
}

main();
