// The self-test for examples/dashboard-relay-check (issue #1121, round 2).
//
// A checking tool is a guard, and a guard is proven only when the defect it exists to catch
// turns it red (the G2 discipline): every rule the check reports has a plant somewhere in this
// file that removes exactly the behavior the rule pins and asserts the check fails with that
// rule. The reference relay (examples/dashboard-proxy/proxy.mjs) is proven clean at both of its
// terminal states: without --observations (19 PASS / 0 FAIL / 7 MANUAL / 4 SKIP, exit 1 - the
// two unverified reasons) and with an instrumented copy + --observations (exit 0).
//
// Round 2 widens the G2 ledger to the tool's own integrity, beside the relay's: the report's
// missing and doubled subchecks (C2), the routes every scoped run actually forwards (C5), the
// envelope and correlation the relay writes itself (C6 R20/R21), the headers-cut deadline it
// enforces (C4), the TLS handshakes of the full profile, the --print-setup manifest flow, and
// the observation contract's own faults (D6-2: no record, a record with no events, a wrong run
// id, a stale record, a reversed event order, a read-while-paused event, a fake drain, and a
// record written by another relay sharing the manifest).
//
// The plants are copies: the reference files are never modified. Each surgery asserts its
// anchor occurs exactly once in the reference source, so a refactor that moves an anchor fails
// this suite at load time instead of silently testing an un-planted relay.
//
// Standalone full-profile round (production timers + --slow, ~4 minutes; gradle never runs it):
//   RELAY_CHECK_PROFILE=full node --test modules/web/src/test/js/dashboard-relay-check.test.mjs

import { describe, test as nodeTest, after } from "node:test";
import { AsyncLocalStorage } from "node:async_hooks";
import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import https from "node:https";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import tls from "node:tls";
import { fileURLToPath } from "node:url";

const ROOT = path.join(path.dirname(fileURLToPath(import.meta.url)), "../../../../../");
const EXAMPLE = path.join(ROOT, "examples", "dashboard-relay-check");
const CHECK = path.join(EXAMPLE, "check.mjs");
const STAND_IN = path.join(EXAMPLE, "stand-in.mjs");
const PROXY_REF = path.join(ROOT, "examples", "dashboard-proxy", "proxy.mjs");
const TMP = fs.mkdtempSync(path.join(os.tmpdir(), "relay-check-selftest-"));
const BUILD = "ref-" + crypto.createHash("sha256").update(fs.readFileSync(PROXY_REF)).digest("hex").slice(0, 12);
const FULL = process.env.RELAY_CHECK_PROFILE === "full";
// A red round leaves its relay logs in TMP for diagnosis. RELAY_CHECK_KEEP_TMP=1 keeps them after a green
// run too, so each round's own verdict lines can be read from its <round>-check.out (#1320).
let keepTmp = process.env.RELAY_CHECK_KEEP_TMP === "1";

// Below 10240 — the smallest ephemeral-port start we have seen (this box's
// net.ipv4.ip_local_port_range is 10240 65535). Above it, a concurrent round's outbound
// connection can claim a round's port in the window between assertPortFree and listen(),
// which killed run 2 five times with EADDRINUSE at relay startup. The suite now runs far
// more rounds than there are safe ports below 10240, so the counter WRAPS — and the
// matrix's slow rounds (observation, probe, TLS) outlive a whole wrap window, so a slot is
// LEASED: a wrapped counter skips seqs still leased, and two live rounds can never be handed
// the same slot. The lease lasts until its holder's children are gone AND its ports can be
// bound again (a grandchild the check stopped without waiting may still hold one), not until
// its round returns (#1150); a slot whose port never frees stays leased for the rest of the
// run, and no allocation, leased or raw, is given it. The extra band is for rounds that spawn
// a fixture of their own — round() never allocates from it; fixture ports lease a slot the
// same way (tests that run their rounds serially may take a raw port from nextSeq()).
const RELAY_PORT_BASE = 10101;
const EXTRA_PORT_BASE = 10141;
const STANDIN_PORT_BASE = 10181;
const PORT_SLOTS = 40;
// check.mjs's own default stand-in port, read from its source so this file cannot drift from it
const STANDIN_DEFAULT = Number((fs.readFileSync(CHECK, "utf8").match(/--stand-in-port"\)\s*\|\|\s*"(\d+)"/) || [])[1]);
if (!STANDIN_DEFAULT) {
  throw new Error("check.mjs no longer declares a literal default stand-in port");
}

// ------------------------------------------------------------------------------------------------ plants

const surgeryCache = new Map();
let surgerySeq = 0;

function writeCheckedPlant(name, src) {
  const cached = surgeryCache.get(name);
  if (cached) {
    if (cached.src !== src) {
      throw new Error(`plant ${name}: conflicting source transformations registered under the same name`);
    }
    return cached.file;
  }
  const file = path.join(TMP, `proxy-${name}.mjs`);
  const tmpFile = path.join(TMP, `.proxy-${name}.${process.pid}-${++surgerySeq}.mjs`);
  fs.writeFileSync(tmpFile, src);
  execFileSync(process.execPath, ["--check", tmpFile], { stdio: "pipe" });
  fs.renameSync(tmpFile, file);
  surgeryCache.set(name, { file, src });
  return file;
}

function surgery(name, anchor, replacement, source = PROXY_REF) {
  const src = fs.readFileSync(source, "utf8");
  const count = src.split(anchor).length - 1;
  if (count !== 1) {
    throw new Error(`plant ${name}: its anchor appears ${count} times in ${path.basename(source)}, expected exactly 1`);
  }
  return writeCheckedPlant(name, src.replace(anchor, replacement));
}

// The multi-site plants (the instrumentation, the faults planted on top of it, the R20 rewrite)
// need several anchors in one copy. Each anchor is validated in turn against the text as the
// earlier replacements left it, so a fault planted on instrumentation text it does not match
// fails at load time too.
function surgeryAll(name, pairs, source = PROXY_REF) {
  let src = fs.readFileSync(source, "utf8");
  for (const [anchor, replacement] of pairs) {
    const count = src.split(anchor).length - 1;
    if (count !== 1) {
      throw new Error(`plant ${name}: an anchor appears ${count} times in ${path.basename(source)}, expected exactly 1 (anchor starts: ${JSON.stringify(anchor.slice(0, 70))})`);
    }
    src = src.replace(anchor, replacement);
  }
  return writeCheckedPlant(name, src);
}

const PUMP_WRITE = "          if (res.write(chunk)) {";

// Every streaming chunk under 1 KiB (the SSE frames, the heartbeats) is held 160 ms before it is
// written downstream: R14's frame-latency and headers-first windows are exceeded without letting
// small TCP segments on non-stream routes (like S2's 3 MiB file) trip the 300 ms answer timer.
const LATE = surgery(
  "late-frame",
  PUMP_WRITE,
  "          if (stream && chunk.length < 1024) await new Promise((r) => setTimeout(r, 160)); // PLANT: small stream chunks are held\n" + PUMP_WRITE,
);

// C5: a hop-style cut of the heartbeat-only stream mid-window. In reality the relay is innocent
// of such a cut — every heartbeat resets its upstream-idle clock — so a stream that ends inside
// the window points at the hop, and the check must FAIL it rather than ride the MANUAL verdict.
// Scoped to the hop heartbeat's own dashboard id so every other stream is untouched.
const C5_HOP_CUT = surgery(
  "c5-hop-cut",
  PUMP_WRITE,
  '          if (stream && req.url.includes("aaaaaaaaaa35") && writtenBytes > 26) { res.destroy(); return; } // PLANT (C5): cut the hop heartbeat stream mid-window\n' + PUMP_WRITE,
);

// The 429's retry-after header is dropped from the headers the relay passes downstream.
const NORETRY = surgery(
  "no-retry-after",
  'const PASS_RESPONSE_HEADERS = ["content-type", "retry-after", "dp-correlation-id"];',
  'const PASS_RESPONSE_HEADERS = ["content-type", "dp-correlation-id"]; // PLANT: retry-after is dropped',
);

// The dashboard key rides on a public file answer.
const KEYONFILE = surgery(
  "key-on-file",
  '      const headers = { "accept-encoding": "identity" };',
  '      const headers = { "accept-encoding": "identity", "dp-api-key": process.env.DASHBOARD_KEY || "" }; // PLANT',
);

// An unknown-but-pattern-valid theme is answered by the relay itself instead of forwarding it
// and passing the stand-in's own 404 through: the relay is the browser's only file origin, so
// swallowing the upstream's verdict on a shape-valid path is a forwarding bug S4 must catch.
const OWN404 = surgery(
  "own-404",
  "  if (/^\\/css\\/datapipelines-theme-[a-z]{1,40}\\.css$/.test(relPath)) return true;",
  "  if (/^\\/css\\/datapipelines-theme-(?:dark|light)\\.css$/.test(relPath)) return true; // PLANT: only the two known themes are forwarded",
);

// The request log prints the dashboard key.
const LEAKYLOG = surgery(
  "leaky-log",
  "      correlation: entry.correlation,\n      left: entry.left,",
  '      correlation: entry.correlation,\n      left: entry.left,\n      key: process.env.DASHBOARD_KEY || "", // PLANT',
);

// The browser leaves mid-stream and the upstream is never closed: the #1119 bug itself. The
// close handler's destroyUpstream() must be neutered ONLY when the browser has left — timer
// cuts and answer timeouts still close the socket for real (R9/R10 stay green) — and the
// pump's for-await early-exit auto-destroy must go too, or the stand-in still sees the socket
// close in ~5 ms after the browser's leave.
const NOCLOSE = surgeryAll("no-upstream-close", [
  [
    "    const destroyUpstream = () => {\n      if (upstreamRes) { try { upstreamRes.destroy(); } catch { /* already gone */ } }\n      if (upstreamReq) { try { upstreamReq.destroy(); } catch { /* already gone */ } }\n    };",
    "    const destroyUpstream = () => {\n      if (meta.left) return; // NOCLOSE PLANT: the browser left - the #1119 bug: its upstream is never closed\n      if (upstreamRes) { try { upstreamRes.destroy(); } catch { /* already gone */ } }\n      if (upstreamReq) { try { upstreamReq.destroy(); } catch { /* already gone */ } }\n    };",
  ],
  [
    "        for await (const chunk of upstreamRes) {\n          if (finished || finalized) return;",
    "        for await (const chunk of upstreamRes) {\n          if (finished || finalized) continue; // NOCLOSE PLANT: keep reading, discard",
  ],
  [
    "            await waitForDrain();\n            if (finished || finalized) return;",
    "            await waitForDrain();\n            if (finished || finalized) continue; // NOCLOSE PLANT: keep reading, discard",
  ],
]);

// R10 trickle timing regression plant:
// - PLANT_R10_UPSTREAM_CLOSE_DELAY_MS delays closing the trickle upstream socket after downstream
//   `res.destroy()`, forcing `runTrickle()` to observe `rec.closedMono === null` on its initial
//   `pollRecords()` and poll `waitRecord` until upstream closure settles.
// - PLANT_R10_STREAM_CLOSE_DELAY_MS does the same for the three stream timer-cut cases (R9.no-headers,
//   R10.stream-idle, R10.idle-reset; ids 31, 21, 34): the relay cuts on time and the browser sees the
//   end first, while the upstream close reaches the stand-in later (#1195).
// - PLANT_R10_PREWARM_MS opens the trickle upstream TCP connection immediately after reading the
//   browser request body (post-dispatch) and waits before entering `relayUpstream` (where the R10
//   `answerTimer` starts), exercising pre-warmed socket acceptance before timer start.
const R10_TIMING_PLANT = surgeryAll("r10-timing-plant", [
  [
    'import fs from "node:fs";',
    'import fs from "node:fs";\nimport net from "node:net";',
  ],
  [
    "    const { path, headers, passHeaders, setHeaders, stream, cors, meta } = opts;",
    "    const { path, headers, passHeaders, setHeaders, stream, cors, meta, createConnection } = opts;",
  ],
  [
    "    const destroyUpstream = () => {\n      if (upstreamRes) { try { upstreamRes.destroy(); } catch { /* already gone */ } }\n      if (upstreamReq) { try { upstreamReq.destroy(); } catch { /* already gone */ } }\n    };",
    '    let upstreamCloseScheduled = false;\n    const destroyUpstream = () => {\n      const closeNow = () => {\n        if (upstreamRes) { try { upstreamRes.destroy(); } catch { /* already gone */ } }\n        if (upstreamReq) { try { upstreamReq.destroy(); } catch { /* already gone */ } }\n      };\n      const delayMs = path.includes("aaaaaaaaaa32") ? Number(process.env.PLANT_R10_UPSTREAM_CLOSE_DELAY_MS || "0") : /aaaaaaaaaa(21|31|34)/.test(path) ? Number(process.env.PLANT_R10_STREAM_CLOSE_DELAY_MS || "0") : 0;\n      if (delayMs > 0) {\n        if (!upstreamCloseScheduled) { upstreamCloseScheduled = true; setTimeout(closeNow, delayMs); }\n        return;\n      }\n      closeNow();\n    };',
  ],
  [
    "    upstreamReq = mod.request(dpOrigin + path, { method: req.method, headers }, (response) => {",
    "    upstreamReq = mod.request(dpOrigin + path, { method: req.method, headers, ...(createConnection ? { createConnection } : {}) }, (response) => {",
  ],
  [
    "        for await (const chunk of upstreamRes) {\n          if (finished || finalized) return;",
    '        for await (const chunk of upstreamRes) {\n          if (finished || finalized) {\n            if (path.includes("aaaaaaaaaa32") && Number(process.env.PLANT_R10_UPSTREAM_CLOSE_DELAY_MS || "0") > 0) continue;\n            if (/aaaaaaaaaa(21|31|34)/.test(path) && Number(process.env.PLANT_R10_STREAM_CLOSE_DELAY_MS || "0") > 0) continue;\n            return;\n          }',
  ],
  [
    "  await relayUpstream(req, res, {\n    path: relPath,",
    '  if (!globalThis.__r10WarmSocket && process.env.PLANT_R10_EARLY_PREWARM === "1") {\n    const u = new URL(dpOrigin);\n    const s = net.createConnection({ host: u.hostname, port: Number(u.port) });\n    s.on("error", () => {});\n    globalThis.__r10WarmSocket = s;\n  }\n  let prewarmedSocket = null;\n  if (relPath.includes("aaaaaaaaaa32") && globalThis.__r10WarmSocket) {\n    prewarmedSocket = globalThis.__r10WarmSocket;\n    globalThis.__r10WarmSocket = null;\n  } else if (relPath.includes("aaaaaaaaaa32") && Number(process.env.PLANT_R10_PREWARM_MS || "0") > 0) {\n    const u = new URL(dpOrigin);\n    prewarmedSocket = net.createConnection({ host: u.hostname, port: Number(u.port) });\n    prewarmedSocket.on("error", () => {});\n    await new Promise((r) => setTimeout(r, Number(process.env.PLANT_R10_PREWARM_MS)));\n  }\n  await relayUpstream(req, res, {\n    createConnection: prewarmedSocket ? () => prewarmedSocket : undefined,\n    path: relPath,',
  ],
]);

// The reference instrumentation for the --observations contract (round 2 shape: tokens.json is
// a JSON array of the tokens the check publishes per case, and records.jsonl one record per
// relayed answer whose events array is the answer's life story). Eight sites, two of them with
// an ordering duty: the tls_verified event must follow connected in every socket case, and the
// completed event must sit inside the not-yet-ended guard. The try/catches keep the aid from
// ever affecting the relay itself — which is why the real relay ships without it and the
// contract stays open.
const OBS_SITES = [
  // (a) declarations, the token discovery (R7 shapes it: the runtime routes forward only Accept
  // and Content-Type, so the R18 token rides the POST body; the file routes forward
  // If-None-Match, so the S5 token rides that header), and the dial start.
  [
    `    const mod = dpOrigin.startsWith("https:") ? https : http;`,
    `    const mod = dpOrigin.startsWith("https:") ? https : http;
    const obsMono = () => { try { return Number(process.hrtime.bigint() / 1000000n); } catch { return 0; } };
    const obsEvents = [];
    const obsPush = (e) => { try { obsEvents.push({ seq: obsEvents.length, mono_ms: obsMono(), ...e }); } catch { /* observation aid only */ } };
    let obsToken = null;
    try {
      const validator = (req.headers["if-none-match"] || "").match(/^"?relay-check-validator-(.+?)"?$/);
      if (validator) obsToken = validator[1];
      else if (typeof opts.body === "string" && opts.body.includes("relay_check_case")) {
        try { obsToken = JSON.parse(opts.body).relay_check_case || null; } catch { /* not JSON */ }
      } else if (Buffer.isBuffer(opts.body) && opts.body.includes("relay_check_case")) {
        try { obsToken = JSON.parse(opts.body.toString("utf8")).relay_check_case || null; } catch { /* not JSON */ }
      }
    } catch { /* observation aid only */ }
    const obsDialStart = obsMono();
    const obsTlsUpstream = dpOrigin.startsWith("https:");
    let obsTcpConnected = false;
    let obsTlsVerified = false;
    let obsSecureDone = false;
    // The upstream iterator is wrapped so every pull is a read_requested and every chunk a
    // read_completed: the reader's rhythm is part of the record, so a drain that was never
    // actually waited for shows as a read while the writer was paused. C3 (r5): a read that
    // COMPLETES while the writer is paused is the violation itself — the pump stops at the
    // first one, so a faulty reader never drains the whole upstream into the block window.
    let obsWriterPaused = false;
    const obsIterWrap = (iterable) => {
      const inner = iterable[Symbol.asyncIterator]();
      return {
        [Symbol.asyncIterator]: () => ({
          next: async () => {
            obsPush({ ev: "read_requested" });
            const r = await inner.next();
            if (!r.done && r.value != null) obsPush({ ev: "read_completed", bytes: r.value.length });
            // C3 (r6): the pull that finds the stream ended is an explicit read_terminal, not an
            // unmatched request — the record says which pull found the end, so no corruption can
            // pass one off as terminal evidence.
            if (r.done) obsPush({ ev: "read_terminal" });
            if (!r.done && obsWriterPaused) return { done: true, value: undefined };
            return r;
          },
          return: async (v) => { try { return await inner.return(v); } catch { return { done: true, value: v }; } },
          throw: async (e) => { try { return await inner.throw(e); } catch { return { done: true, value: undefined }; } },
        }),
      };
    };`,
  ],
  // (b1) the dial begins when the socket is handed over, and connects in the connect phase.
  [
    `    upstreamReq.on("socket", (socket) => {
      const onConnected = () => {
        if (phase !== "connect") return;`,
    `    upstreamReq.on("socket", (socket) => {
      obsPush({ ev: "dial_start" });
      const onConnected = () => {
        obsTcpConnected = true;
        obsPush({ ev: "connected", dial_ms: Math.max(0, obsMono() - obsDialStart) });
        if (phase !== "connect") return;`,
  ],
  // (b2) the handshake verification must be observed after connected in every socket case: a
  // fresh TLS socket, a reused one, and one already connected without a re-emitted event. An
  // UNAUTHORIZED handshake (the acceptance plant) is a refusal, not a verification.
  [
    `      if (socket.connecting) socket.once("connect", onConnected);
      else if (socket.secureConnecting) socket.once("secureConnect", onConnected);
      else onConnected();`,
    `      if (socket.connecting) socket.once("connect", onConnected);
      else if (socket.secureConnecting) socket.once("secureConnect", onConnected);
      else {
        onConnected();
        if (socket.encrypted) {
          obsSecureDone = true;
          if (socket.authorized) { obsTlsVerified = true; obsPush({ ev: "tls_verified" }); }
          else obsPush({ ev: "tls_refused", code: "CERT_NOT_VERIFIED" });
        }
      }
      socket.once("secureConnect", () => {
        obsSecureDone = true;
        if (socket.authorized) { obsTlsVerified = true; obsPush({ ev: "tls_verified" }); }
        else obsPush({ ev: "tls_refused", code: "CERT_NOT_VERIFIED" });
      });
      // A TLS handshake the relay refuses: TCP connected, but the handshake never verified — or
      // the certificate was not authorized. R9.tls judges exactly this refusal, and the checker
      // matches it against the correlation ids this run actually saw, so it cannot be faked by a
      // record from another exchange. Errors after a completed handshake (a keep-alive socket
      // torn down mid-request) are not refusals — obsSecureDone fences them out.
      socket.once("error", (err) => {
        if (obsTlsUpstream && obsTcpConnected && !obsSecureDone) {
          obsPush({ ev: "tls_refused", code: (err && err.code) || "unknown" });
        }
      });`,
  ],
  // (c) the answer's headers arrived.
  [
    "      upstreamRes = response;",
    `      upstreamRes = response;
      obsPush({ ev: "headers" });`,
  ],
  // (d) the browser paused the writer and let it resume. The pause carries the retained byte
  // count at that instant; the resume is stamped by the drain EVENT, not by code after the
  // wait — the real pump is provably blocked inside the await, so no read can be observed
  // while the pause is open, and a drain that was faked (never waited for) shows up as a
  // read_requested or read_completed arriving before any writer_resumed.
  [
    `            if (stream) armStall();
            await waitForDrain();
            if (finished || finalized) return;
            if (stream) armSilence();`,
    `            if (stream) armStall();
            obsPush({ ev: "writer_paused", retained: upstreamRes.readableLength + res.writableLength });
            obsWriterPaused = true;
            res.once("drain", () => { obsWriterPaused = false; obsPush({ ev: "writer_resumed" }); });
            await waitForDrain();
            if (finished || finalized) return;
            if (stream) armSilence();`,
  ],
  // (e) the answer completed — inside the not-yet-ended guard, so a discarded late answer
  // never claims a completion it did not reach.
  [
    `        if (!finished && !finalized) {
          finished = true;
          res.end();
        }
        finalize();`,
    `        if (!finished && !finalized) {
          obsPush({ ev: "completed", read_bytes: readBytes, written_bytes: writtenBytes });
          finished = true;
          res.end();
        }
        finalize();`,
  ],
  // (f) the browser left mid-answer: the release is what the record must show next.
  [
    `      meta.left = true;
      phase = "done";
      clearTimers();
      destroyUpstream();`,
    `      meta.left = true;
      phase = "done";
      clearTimers();
      obsPush({ ev: "disconnected" });
      destroyUpstream();`,
  ],
  // (g) the release, then the record itself — one line per relayed answer, carrying the token
  // only when this answer is the case the check asked for. The released measurement and the
  // record are DEFERRED to the response's own terminal event ("finish" once every byte is
  // handed to the socket, "close" when it was destroyed instead): res.writableLength is zero
  // only at those points, and a destroyed buffer's stale counter is gated on the destroyed
  // flag, never read — so a correct relay always reports released retained 0, by construction.
  // The nextTick guard covers a "close" that fired before finalize registered (the browser
  // left first). The record also names its exchange — the case, the request (method plus the
  // relayed path, no base path, no query), and the relay's own origin — which the checker
  // binds to what it asked and where it asked it.
  [
    "      if (RELAY_BUFFER_TELEMETRY) {",
    `      let obsWritten = false;
      const obsWrite = () => {
        if (obsWritten) return;
        obsWritten = true;
        obsPush({
          ev: "released",
          retained:
            (upstreamRes && !upstreamRes.destroyed ? upstreamRes.readableLength : 0) +
            (res.writableEnded && !res.destroyed ? res.writableLength : 0),
        });
        if (process.env.RELAY_OBSERVATIONS) {
          try {
            fs.appendFileSync(
              process.env.RELAY_OBSERVATIONS + "/records.jsonl",
              JSON.stringify({
                schema_version: 1,
                kind: "relay-check-observation",
                run_id: process.env.RELAY_RUN_ID || "",
                build: process.env.RELAY_OBSERVATIONS_BUILD || "",
                relay_port: Number(PORT || 0),
                token: obsToken,
                correlation_id: meta.correlation || null,
                route: meta.route || "file",
                dashboard: meta.dashboard || null,
                stream: Boolean(stream),
                case: obsToken ? String(obsToken).split(":")[0] : "",
                request_id: req.method + " " + opts.path,
                relay_base: \`\${req.socket.encrypted ? "https" : "http"}://\${req.headers.host || "unknown"}\`,
                events: obsEvents,
                at: Date.now(),
              }) + "\\n",
            );
          } catch { /* observation aid only; never affects the relay */ }
        }
      };
      res.once("finish", obsWrite);
      res.once("close", obsWrite);
      if (res.destroyed) process.nextTick(obsWrite);
      if (RELAY_BUFFER_TELEMETRY) {`,
  ],
  // (h) the upstream reads go through the wrapper: every pull and every chunk becomes an event,
  // which is what makes the no-read-while-paused property observable at all.
  [
    `        for await (const chunk of upstreamRes) {`,
    `        for await (const chunk of obsIterWrap(upstreamRes)) {`,
  ],
  // (i) a TLS handshake the relay refuses surfaces as the REQUEST's error first: terminate()
  // runs in that same tick, answers the browser with the 502 envelope, and the record is
  // flushed a tick or two later at the response's own "finish" (site g's deferred write), by
  // which time the tls_refused event below is already in the list — so the refusal is part of
  // the record, recorded from the request error path, gated by the same fences (TLS upstream,
  // TCP connected, handshake not completed).
  [
    `    upstreamReq.on("error", () => {`,
    `    upstreamReq.on("error", (obsErr) => {
      if (obsTlsUpstream && obsTcpConnected && !obsSecureDone) {
        obsPush({ ev: "tls_refused", code: (obsErr && obsErr.code) || "unknown" });
      }`,
  ],
];
const INSTRUMENTED = surgeryAll("instrumented", OBS_SITES);

// C4-2 (the acceptance plant): the relay with verify removed — it will complete a TLS
// handshake with ANY upstream, including the fixture's untrusted certificate. The
// instrumentation (b2) reports the authorized=false handshake as CERT_NOT_VERIFIED, so R9.tls
// must still refuse to call it verified.
const TLS_ACCEPTANCE = surgeryAll("tls-acceptance", [
  ...OBS_SITES,
  [
    `    upstreamReq = mod.request(dpOrigin + path, { method: req.method, headers }, (response) => {`,
    `    upstreamReq = mod.request(dpOrigin + path, { method: req.method, headers, rejectUnauthorized: false }, (response) => {`,
  ],
]);

// The r11 concurrent-exchange faults, in two shared pieces (composed by the two entries at
// the OBS_FAULTS table's end). The delay: the driven exchange's own record is held back a
// full second, and the marker file the round's driver polls is written the moment that write
// is scheduled (the #1154 drivers also read the held record itself, written just before the
// marker, to find the driven exchange's own log line by its correlation) — so a genuine second exchange, issued by the driver a beat later over
// trusted TLS again (tls-restore is a control round-trip away), completes INSIDE the
// untrusted window and writes its log line beside the driven request's own. The re-wear: at
// the R18.release record write, a copy of that concurrent exchange's record is appended
// re-wearing the driven token — the r10 serial substitution's shape, but over a record whose
// correlation genuinely landed inside the window, so only the status pairing (r11's
// correction) or the ambiguity refusal (when the window itself cannot be told apart) can
// refuse the copy. Both plants are scoped by the observation token, so in an R18-only round
// (the D6 sweep) they never fire.
const OBS_TLS_DELAY = [
  `            fs.appendFileSync(`,
  `            (obsToken !== null && String(obsToken).startsWith("R9.tls-untrusted:") ? (...a) => { try { fs.writeFileSync(process.env.RELAY_OBSERVATIONS + "/driven-original.json", a[1]); fs.writeFileSync(process.env.RELAY_OBSERVATIONS + "/delayed", "yes"); } catch { /* marker best-effort: the driver's poll gates on it */ } setTimeout(() => fs.appendFileSync(...a), 1000); /* PLANT (tls-driven-record-delayed): the driven exchange's record lands a second late, inside which a genuine concurrent exchange can complete */ } : fs.appendFileSync)(`,
];
const OBS_TLS_REWEAR = [
  `            );
          } catch { /* observation aid only; never affects the relay */ }`,
  `            );
            if (obsToken !== null && String(obsToken).startsWith("R18.release:")) {
              try {
                const dir = process.env.RELAY_OBSERVATIONS;
                const driven = JSON.parse(fs.readFileSync(dir + "/tokens.json", "utf8")).findLast((x) => x.case === "R9.tls-untrusted");
                const records = fs.readFileSync(dir + "/records.jsonl", "utf8").trim().split("\\n").map((l) => { try { return JSON.parse(l); } catch { return null; } }).filter(Boolean);
                const earlier = records.findLast((r) => r.token === null && r.request_id === driven.request_id && Array.isArray(r.events) && r.events.some((e) => e.ev === "tls_verified"));
                if (driven && earlier) {
                  fs.appendFileSync(dir + "/records.jsonl", JSON.stringify({ ...earlier, token: driven.token, case: "R9.tls-untrusted" }) + "\\n"); // PLANT (tls-driven-token-concurrent-exchange): the concurrent exchange's genuine record re-wears the driven token (findLast on both reads, matched by request_id, so only the concurrent exchange's own record is chosen)
                  fs.writeFileSync(dir + "/impersonation-source.json", JSON.stringify({ driven, earlier }, null, 2) + "\\n"); // diagnosis aid: names the exact record the copy came from
                }
              } catch { /* PLANT best-effort: the guard's round asserts the substitution landed */ }
            }
          } catch { /* observation aid only; never affects the relay */ }`,
];
// The #1154 plants (the driven exchange bound from the fixture's own account). Each is scoped by
// the observation token or by a header only the round's own driver sends, so in an R18-only round
// (the D6 sweep) none of them fires. The residual status: a request the driver marks answers 502
// to the browser while the fixture answered 200 through its TRUSTED listener — a genuine second
// exchange whose log line pairs with the driven refusal's own status. The omission: at the
// R18.release record write (after the driven record landed and the checker read it), the driven
// exchange's own record is removed, and with the re-wear a copy of the second exchange's genuine
// record wears the driven token instead — the #1154 counterexample, measured as the r9 defect on
// a checker that binds the window from the log alone.
const OBS_TLS_RESIDUAL_STATUS = [
  `      meta.status = response.statusCode;
      res.writeHead(response.statusCode, out);`,
  `      const obsResidualStatus = req.headers["x-check-residual"] === "yes" ? 502 : response.statusCode; // PLANT (#1154 residual status): the driver's marked request answers 502 over the fixture's 200
      meta.status = obsResidualStatus;
      res.writeHead(obsResidualStatus, out);`,
];
const obsTlsOmission = (rewear) => [
  `            );
          } catch { /* observation aid only; never affects the relay */ }`,
  `            );
            if (obsToken !== null && String(obsToken).startsWith("R18.release:")) {
              try {
                const dir = process.env.RELAY_OBSERVATIONS;
                const driven = JSON.parse(fs.readFileSync(dir + "/tokens.json", "utf8")).findLast((x) => x.case === "R9.tls-untrusted");
                const records = fs.readFileSync(dir + "/records.jsonl", "utf8").trim().split("\\n").map((l) => { try { return JSON.parse(l); } catch { return null; } }).filter(Boolean);
                const earlier = records.findLast((r) => r.token === null && r.request_id === driven.request_id && Array.isArray(r.events) && r.events.some((e) => e.ev === "tls_verified"));
                fs.writeFileSync(dir + "/records.jsonl", records.filter((r) => r.token !== driven.token).map((r) => JSON.stringify(r)).join("\\n") + "\\n"); // PLANT (#1154 omission): the driven exchange's own record is removed
                ${rewear ? `if (earlier) fs.appendFileSync(dir + "/records.jsonl", JSON.stringify({ ...earlier, token: driven.token, case: driven.case }) + "\\n"); // PLANT (#1154 re-wear): the second exchange's genuine record wears the driven token` : "/* PLANT (#1154 omission control): nothing re-worn */"}
                fs.writeFileSync(dir + "/omission.json", JSON.stringify({ driven, earlier: earlier || null, rewear: ${rewear} }, null, 2) + "\\n"); // diagnosis aid: what was removed and what was re-worn
              } catch { /* PLANT best-effort: the guard's round asserts the omission landed */ }
            }
          } catch { /* observation aid only; never affects the relay */ }`,
];
// The #1154 relay faults: for the request that carries the driven token, the relay copy does one
// thing more around its own exchange, inside the untrusted window by construction (never by a
// timer): "dial" opens one bare TLS connection to its upstream first and waits for it to fail;
// "incidental" first sends the fixture one request, on a fresh correlation, whose body only
// contains the token ({"note": token}); "twice" first sends the exact driven body on a fresh
// correlation; "elsewhere" dials the driven request to another TLS server (RELAY_1154_ALT_ORIGIN)
// the relay does not trust; "late" re-sends the exact driven body under the request's own
// correlation once the checker copy signals that the restore was acknowledged (late-go in the
// observation directory) and writes the replay's outcome to late-done.
const OBS_TLS_DRIVEN_FAULT_ACTIONS = {
  dial: `await new Promise((done) => { const u = new URL(dpOrigin); const s = tls.connect({ host: u.hostname, port: Number(u.port) }); s.once("secureConnect", () => { s.destroy(); done(); }); s.once("error", () => done()); });`,
  incidental: `await obs1154Send(JSON.stringify({ note: obs1154Token }), crypto.randomUUID());`,
  twice: `await obs1154Send(JSON.stringify({ relay_check_case: obs1154Token }), crypto.randomUUID());`,
  elsewhere: `const keep = dpOrigin; dpOrigin = process.env.RELAY_1154_ALT_ORIGIN; try { return relayUpstreamInner(req, res, opts); } finally { dpOrigin = keep; }`,
  late: `const dir = process.env.RELAY_OBSERVATIONS; const correlation = opts.headers["dp-correlation-id"]; const started = Date.now(); const timer = setInterval(() => { if (!fs.existsSync(dir + "/late-go")) { if (Date.now() - started > 20000) clearInterval(timer); return; } clearInterval(timer); obs1154Send(JSON.stringify({ relay_check_case: obs1154Token }), correlation).then((status) => fs.writeFileSync(dir + "/late-done", JSON.stringify({ status, correlation }))); }, 10);`,
};
const obsTlsDrivenFault = (mode) => [
  [
    `import https from "node:https";`,
    `import https from "node:https";
import tls from "node:tls"; // PLANT (#1154 ${mode}): the bare dial needs the TLS module`,
  ],
  [
    `function relayUpstream(req, res, opts) {`,
    `async function relayUpstream(req, res, opts) { // PLANT (#1154 ${mode}): one thing more around the driven exchange
  let obs1154Token = null;
  try {
    const raw = Buffer.isBuffer(opts.body) ? opts.body.toString("utf8") : String(opts.body ?? "");
    if (raw.includes("relay_check_case")) obs1154Token = JSON.parse(raw).relay_check_case || null;
  } catch { /* not JSON */ }
  const obs1154Send = (body, correlation) => new Promise((done) => {
    const h = {};
    for (const [k, v] of Object.entries(opts.headers)) if (!["content-length", "content-type", "transfer-encoding"].includes(k.toLowerCase())) h[k] = v;
    h["content-type"] = "application/json";
    h["content-length"] = Buffer.byteLength(body);
    h["dp-correlation-id"] = correlation;
    const r = https.request(dpOrigin + opts.path, { method: "POST", headers: h }, (resp) => { resp.resume(); resp.once("end", () => done(resp.statusCode)); });
    r.once("error", (e) => done("error " + (e.code || e.message)));
    r.end(body);
  });
  if (obs1154Token !== null && String(obs1154Token).startsWith("R9.tls-untrusted:")) {
    ${OBS_TLS_DRIVEN_FAULT_ACTIONS[mode]}
  }
  return relayUpstreamInner(req, res, opts);
}
function relayUpstreamInner(req, res, opts) {`,
  ],
];

// The D6-2 faults: each is planted on top of the instrumentation, so every fault round runs an
// instrumented relay whose record is wrong in exactly one way. The refusal has two shapes:
// a record the checker cannot trust (wrong run, stale, reversed, empty, wrong build) is
// UNVERIFIED with an incomplete run — it must never be able to flip R18 either way — while a
// well-formed record that PROVES a relay violation (a read while the writer is paused) is the
// FAIL the contract exists for. The proof faults are real behavior, not inserted events: the
// pump skips the drain wait, so its next pull really happens while the writer is paused —
// the extra-read plant reads on (a relay that buffers beyond the bound), the fake-drain plant
// destroys the upstream instead (a fake drain that stops reading, never consuming the flood).
// The expected texts are pinned loosely (the sub line and its keyword) where the exact
// sentence is the checker's to keep.
const OBS_FAULTS = {
  "events-empty": [
    "                events: obsEvents,",
    "                events: [], // PLANT: the record carries no events",
  ],
  "wrong-run": [
    '                run_id: process.env.RELAY_RUN_ID || "",',
    '                run_id: "wrong-run-id", // PLANT: the record is from another run',
  ],
  "stale-record": [
    "                at: Date.now(),",
    "                at: 0, // PLANT: written before this run claimed the manifest",
  ],
  reversed: [
    "                events: obsEvents,",
    "                events: obsEvents.slice().reverse(), // PLANT: the events are in reverse order",
  ],
  "extra-read": [
    "            await waitForDrain();",
    "            /* PLANT (extra-read): the drain is never waited for - the pump reads on, a REAL extra read while its writer is paused */",
  ],
  "fake-drain": [
    "            await waitForDrain();",
    "            try { upstreamRes.destroy(); } catch { /* PLANT (fake-drain): a faked drain, never waited for; reading stops here, the flood is not consumed */ }",
  ],
  // ---- C3 (r6, correction 2): the no-backpressure fault itself, as a bounded producer. The r5
  // plant was the uninstrumented `res.write(chunk) || true` flood consumer — only the checker's
  // browser cut stopped it, and its record proved nothing (no pause was ever recorded, so the
  // guard could only assert report status, never the producer's own counts). The verdict's fix
  // is the producer's own stop at its first real extra read: the write gate is ignored (a real
  // backpressured write records the pause, the drain wait is never taken), the pump's next pull
  // is a REAL extra read while the writer is paused — and the observation wrapper's stop (site
  // (a)) ends the pump at the first one. The D6-2 round below asserts the record's own counts.
  // Scoped by the observation token to the retained exchange, so the release exchange keeps
  // exact reference semantics.
  "no-backpressure": [
    PUMP_WRITE,
    `          const obsNobpTarget = stream && obsToken !== null && String(obsToken).split(":")[0] === "R18.retained";
          if (obsNobpTarget) { // PLANT (no-backpressure): the write gate is ignored - a backpressured write is recorded, never waited for
            writtenBytes += chunk.length;
            sampleRetained();
            if (!res.write(chunk)) {
              obsPush({ ev: "writer_paused", retained: upstreamRes.readableLength + res.writableLength });
              obsWriterPaused = true;
              res.once("drain", () => { obsWriterPaused = false; obsPush({ ev: "writer_resumed" }); });
              if (stream) armStall();
            } else if (stream) armSilence();
          } else if (res.write(chunk)) {`,
  ],
  // ---- the round-3 counterexamples (C3), replicated in-repo: each plant corrupts the record
  // in exactly one way the review planted it, on the REAL member lines — a plant that only
  // inserts dead duplicate keys before the real ones is neutralized by the last-key-wins
  // rule, so every anchor here consumes the real member line it corrupts.
  binding: [
    `                case: obsToken ? String(obsToken).split(":")[0] : "",
                request_id: req.method + " " + opts.path,
                relay_base: \`\${req.socket.encrypted ? "https" : "http"}://\${req.headers.host || "unknown"}\`,`,
    `                case: "wrong-case", // PLANT: the record names a case this run never asked for
                request_id: "unrelated-request", // PLANT: the record names a request this run never issued
                relay_base: "http://unrelated.invalid", // PLANT: the record names another relay`,
  ],
  "wrong-real-binding": [
    `                token: obsToken,
                correlation_id: meta.correlation || null,
                route: meta.route || "file",
                dashboard: meta.dashboard || null,
                stream: Boolean(stream),`,
    `                token: obsToken,
                correlation_id: "unrelated-correlation", // PLANT: a correlation this run never saw
                route: "wrong-route",
                dashboard: "wrong-dashboard",
                stream: Boolean(stream), request_id: "unrelated", relay_base: "https://unrelated.invalid", case: "wrong-case",`,
  ],
  clock: [
    "                events: obsEvents,",
    "                events: obsEvents.map((e) => ({ ...e, mono_ms: -e.seq })), // PLANT: the monotonic clock runs backwards",
  ],
  "missing-reads": [
    "                events: obsEvents,",
    '                events: obsEvents.filter((e) => !e.ev.startsWith("read_")), // PLANT: the upstream read lifecycle is missing',
  ],
  "nonnumeric-hwm": [
    "                schema_version: 1,",
    '                schema_version: 1, retained_hwm: "not-a-number", // PLANT: a member the schema does not define',
  ],
  malformed: [
    "                schema_version: 1,",
    '                schema_version: 999, case: "wrong-case", relay_base: "http://unrelated.invalid", request_id: "unrelated", // PLANT: the schema is not 1',
  ],
  "released-one-byte": [
    `          retained:
            (upstreamRes && !upstreamRes.destroyed ? upstreamRes.readableLength : 0) +
            (res.writableEnded && !res.destroyed ? res.writableLength : 0),`,
    "          retained: 1, // PLANT: the release still holds a byte",
  ],
  "oversized-pause": [
    '            obsPush({ ev: "writer_paused", retained: upstreamRes.readableLength + res.writableLength });',
    '            obsPush({ ev: "writer_paused", retained: 2097152 }); // PLANT: paused on 2 MiB, over the bound',
  ],
  "no-file-pause": [
    "                events: obsEvents,",
    '                events: stream ? obsEvents : obsEvents.filter((e) => !e.ev.startsWith("writer_")), // PLANT: the file record shows no paused writer',
  ],
  // ---- the round-5 counterexamples (C3, correction 1), replicated in-repo: each plant corrupts
  // exactly one measurement or the lifecycle itself, on the REAL member lines. A record whose
  // read pairs do not balance, whose byte counts are not numbers, whose retained measurement is
  // negative, or whose lifecycle never connected can prove the relay nothing: the walk must
  // refuse it as not judgeable (an UNVERIFIED, never a FAIL on a broken record's behalf).
  "missing-read-completions": [
    "                events: obsEvents,",
    '                events: obsEvents.filter((e) => e.ev !== "read_completed"), // PLANT: reads are requested but never complete, yet a record exists',
  ],
  "nonnumeric-read-bytes": [
    "                events: obsEvents,",
    '                events: obsEvents.map((e) => (e.ev === "read_completed" ? { ...e, bytes: "not-a-number" } : e)), // PLANT: a byte count that is not a number',
  ],
  "negative-retained": [
    '            obsPush({ ev: "writer_paused", retained: upstreamRes.readableLength + res.writableLength });',
    '            obsPush({ ev: "writer_paused", retained: -1 }); // PLANT: a negative retained measurement',
  ],
  "malformed-lifecycle": [
    "                events: obsEvents,",
    '                events: obsEvents.filter((e) => e.ev !== "connected"), // PLANT: the lifecycle is missing its connected stage',
  ],
  // ---- the round-6 read-pairing counterexamples (C3, correction 1), replicated in-repo: the
  // walk's count balance accepted a single unmatched request as the terminal pull, a second
  // request before the first completed, and a connected event without its dial measurement —
  // each as COMPLETE evidence for a whole stream. The walk must refuse all three as not
  // judgeable: the terminal pull is an explicit event, the pump pulls one read at a time, and
  // dial_ms is a required measurement.
  "single-request-no-completions": [
    "                events: obsEvents,",
    '                events: (() => { let seen = false; return obsEvents.filter((e) => { if (e.ev === "read_requested") { if (seen) return false; seen = true; } return e.ev !== "read_completed" && e.ev !== "read_terminal"; }); })(), // PLANT: one read_requested, no completion, no terminal - yet the record claims a completed stream',
  ],
  "overlapping-read-requests": [
    "                events: obsEvents,",
    '                events: (() => { const events = obsEvents.slice(); const last = events.length - 1 - events.slice().reverse().findIndex((e) => e.ev === "read_requested"); const first = events.findIndex((e) => e.ev === "read_requested"); return events.flatMap((e, i) => { if (i === last) return []; if (i === first) return [e, { ...e, ev: "read_requested", seq: e.seq + 0.5 }]; return [e]; }); })(), // PLANT: a second read_requested before the first completed, with one fewer trailing request so the count balance alone cannot catch it',
  ],
  "missing-connected-dial-ms": [
    "                events: obsEvents,",
    '                events: obsEvents.map((e) => { if (e.ev !== "connected") return e; const copy = { ...e }; delete copy.dial_ms; return copy; }), // PLANT: the connected event without its dial measurement',
  ],
  // ---- the round-5 exchange-identity counterexamples (C4, correction 3): a record that is
  // tokened and caseed correctly — bound to THIS dial — but names a DIFFERENT exchange: a
  // route, a dashboard and a request this dial never was. Binding the probe to the token alone
  // let another exchange's timeline certify this dial's deadline; the probe now binds the
  // record to the dial it actually made, and the record is refused as UNVERIFIED, never a PASS.
  // (The D6-2 sweep below runs this same lying writer against R18, where the request binding
  // refuses it the same way.)
  "probe-wrong-request": [
    `                route: meta.route || "file",
                dashboard: meta.dashboard || null,
                stream: Boolean(stream),
                case: obsToken ? String(obsToken).split(":")[0] : "",
                request_id: req.method + " " + opts.path,`,
    `                route: "wrong-route", // PLANT (probe-wrong-request): the record names a route this dial never was
                dashboard: "wrong-dashboard", // PLANT: a dashboard this dial never touched
                stream: Boolean(stream),
                case: obsToken ? String(obsToken).split(":")[0] : "",
                request_id: "GET /unrelated", // PLANT: a request this run never issued`,
  ],
  // ---- the round-6 counterexamples (C4, correction 3): five corruptions of an otherwise REAL
  // record — real events, a real correlation, the exchange's own handshake — each lying about
  // exactly one member, the shape the reviewer's own plants took. The first three target the
  // TLS path (a case the exchange never carried, a request line this run never issued, a
  // connected stage that never happened), the last two the pending-connect probe (a correlation
  // this run never issued, a negative release measurement). None is a generic record-shape
  // fault: the D6-2 sweep below excludes them, and each gets its own bespoke round pinned at
  // the exact verdict the correction names.
  "tls-case-only": [
    `                case: obsToken ? String(obsToken).split(":")[0] : "",`,
    `                case: "unrelated-case", // PLANT (tls-case-only): every record claims a case its exchange never carried`,
  ],
  "tls-refused-request-only": [
    `                request_id: req.method + " " + opts.path,`,
    `                request_id: obsToken !== null && String(obsToken).split(":")[0] === "R9.tls-untrusted" ? "GET /unrelated" : req.method + " " + opts.path, // PLANT (tls-refused-request-only): the refusal record names a request this run never issued`,
  ],
  "tls-missing-connected": [
    `        obsTcpConnected = true;
        obsPush({ ev: "connected", dial_ms: Math.max(0, obsMono() - obsDialStart) });`,
    `        obsTcpConnected = true; // PLANT (tls-missing-connected): the connected stage never appears in any record`,
  ],
  "probe-wrong-correlation": [
    `                correlation_id: meta.correlation || null,`,
    `                correlation_id: obsToken !== null && String(obsToken).split(":")[0] === "R9.connect-timer" ? "unrelated-correlation" : (meta.correlation || null), // PLANT (probe-wrong-correlation): the probe record wears a correlation this run never issued`,
  ],
  "probe-negative-release": [
    `          retained:
            (upstreamRes && !upstreamRes.destroyed ? upstreamRes.readableLength : 0) +
            (res.writableEnded && !res.destroyed ? res.writableLength : 0),`,
    `          retained:
             obsToken !== null && String(obsToken).split(":")[0] === "R9.connect-timer" ? -1 :
             (upstreamRes && !upstreamRes.destroyed ? upstreamRes.readableLength : 0) +
             (res.writableEnded && !res.destroyed ? res.writableLength : 0), // PLANT (probe-negative-release): the probe record's release measurement is negative`,
  ],
  // ---- the round-7 counterexamples (the r6 verdict's C3/C4 corrections): five corruptions
  // of otherwise-honest records that the round-6 walk still certified. The first two attack
  // the read lifecycle itself — the terminal pull removed TOGETHER with its request (the
  // counts stay balanced while no pull ever found the stream's end), and every read moved
  // past the release (the read window had already closed; the non-read events keep their
  // honest timings, so the release's timing measurement stays honest too). The last three
  // attack the record's own identity and its measurements: tokened records wearing a case
  // this run really published but not the case their token names, an untokened record
  // claiming a case anyway, and completed events carrying measurements that cannot be true.
  // None is a generic record-shape fault the D6 sweep below would double-run, so each is
  // excluded there and gets its own bespoke round pinned at the exact verdict the
  // correction names.
  "missing-terminal-balanced": [
    `                events: obsEvents,`,
    `                events: obsToken !== null && String(obsToken).split(":")[0] === "R18.retained" ? (() => { const lastReq = obsEvents.findLastIndex((e) => e.ev === "read_requested"); return obsEvents.filter((e, k) => e.ev !== "read_terminal" && k !== lastReq); })() : obsEvents, // PLANT (missing-terminal-balanced): the terminal pull and its request are removed together, so the counts stay balanced while no pull ever found the stream's end`,
  ],
  "reads-after-release": [
    `                events: obsEvents,`,
    `                events: (() => { const reads = obsEvents.filter((e) => e.ev.startsWith("read_")); const rest = obsEvents.filter((e) => !e.ev.startsWith("read_")); const maxSeq = rest.length ? Math.max(...rest.map((e) => e.seq)) : 0; const base = rest.length ? rest[rest.length - 1].mono_ms : 0; return [...rest, ...reads.map((e, k) => ({ ...e, seq: maxSeq + 1 + k, mono_ms: base + 1 + k }))]; })(), // PLANT (reads-after-release): every read is moved after the release - a pump that read only when the relay owned nothing upstream`,
  ],
  "tls-unrelated-untokened-case": [
    `                case: obsToken ? String(obsToken).split(":")[0] : "",`,
    `                case: obsToken ? String(obsToken).split(":")[0] : "unrelated-case", // PLANT (tls-unrelated-untokened-case): a record with no token claims a case anyway - a case nothing can ever bind`,
  ],
  "tls-published-wrong-case": [
    `                case: obsToken ? String(obsToken).split(":")[0] : "",`,
    `                case: obsToken !== null && String(obsToken).startsWith("R18.") ? "R9.tls-untrusted" : (obsToken ? String(obsToken).split(":")[0] : ""), // PLANT (tls-published-wrong-case): the tokened records wear a case this run really published, but not the case their token names`,
  ],
  "tls-release-invalid-completed": [
    `                events: obsEvents,`,
    `                events: obsEvents.map((e) => { if (e.ev !== "completed") return e; return { ...e, read_bytes: "not-a-number", written_bytes: -1 }; }), // PLANT (tls-release-invalid-completed): the completed events carry measurements that cannot be true`,
  ],
  // ---- the round-8 counterexamples (the r7 verdict's C4 remainders): three corruptions of
  // otherwise-honest records that the round-7 checker still certified. The first rewrites the
  // UUID half of every R18 token to one forged value — genuine case prefixes, correlations,
  // exchange fields and events intact — so the manifest's published-case membership stood in
  // for exact binding and the forged records certified five trusted handshakes while the R18
  // walk refused them for the tokens alone. The last two insert an event carrying a
  // measurement that cannot be true into the probe's pending record (a completed answer, a
  // completed read) — the schema helper the TLS walk already applied was never applied on the
  // pending path, and the dial's deadline was measured from the lying record. None is a
  // generic record-shape fault the D6 sweep below would double-run, so each is excluded there
  // and gets its own bespoke round pinned at the exact verdict the correction names.
  "tls-unpublished-token": [
    `                token: obsToken,`,
    `                token: obsToken !== null && String(obsToken).startsWith("R18.") ? String(obsToken).split(":")[0] + ":00000000-0000-4000-8000-000000000000" : obsToken, // PLANT (tls-unpublished-token): the tokened records carry a forged UUID this run never published`,
  ],
  "probe-invalid-completed": [
    `                events: obsEvents,`,
    `                events: obsToken !== null && String(obsToken).split(":")[0] === "R9.connect-timer" ? obsEvents.flatMap((e) => e.ev === "released" ? [{ ev: "completed", read_bytes: "not-a-number", written_bytes: -1 }, e] : [e]).map((e, i) => ({ ...e, seq: i, mono_ms: obsEvents[Math.min(i, obsEvents.length - 1)].mono_ms })) : obsEvents, // PLANT (probe-invalid-completed): a completed event with measurements that cannot be true, in a dial that never left the pending state`,
  ],
  "probe-invalid-read": [
    `                events: obsEvents,`,
    `                events: obsToken !== null && String(obsToken).split(":")[0] === "R9.connect-timer" ? obsEvents.flatMap((e) => e.ev === "released" ? [{ ev: "read_completed", bytes: "not-a-number" }, e] : [e]).map((e, i) => ({ ...e, seq: i, mono_ms: obsEvents[Math.min(i, obsEvents.length - 1)].mono_ms })) : obsEvents, // PLANT (probe-invalid-read): a completed read with a byte count that cannot be true, in a dial that never left the pending state`,
  ],
  // ---- the round-9 counterexamples (the r8 verdict's Required corrections): the first is
  // the exact-binding gap. The release record re-wears the RETAINED exchange's genuine token
  // (read from the run's own tokens.json), with its own genuine correlation, exchange fields
  // and events intact: every run-level binding stood (case published, token issued,
  // correlation seen, exchange matched) and the checker certified the release dial as a
  // trusted handshake. Only the token's own exchange can refuse it. The last three corrupt
  // the probe's pending record: a released twin carrying a byte count that cannot be true
  // (measured clean by the old last-released read), a second dial_start (measured as the
  // dial's own timeline), and a writer_paused after the release (a stage a pending dial
  // cannot have — the dial never connected, so there is no writer to pause). None is a
  // generic record-shape fault the D6 sweep below would double-run, so each is excluded
  // there and gets its own bespoke round pinned at the exact verdict the correction names.
  "tls-issued-token-wrong-exchange": [
    `                token: obsToken,
                correlation_id: meta.correlation || null,
                route: meta.route || "file",
                dashboard: meta.dashboard || null,
                stream: Boolean(stream),
                case: obsToken ? String(obsToken).split(":")[0] : "",`,
    `                token: obsToken !== null && String(obsToken).startsWith("R18.release:") ? JSON.parse(fs.readFileSync(process.env.RELAY_OBSERVATIONS + "/tokens.json", "utf8")).findLast((x) => x.case === "R18.retained").token : obsToken, // PLANT (tls-issued-token-wrong-exchange): the release record re-wears the retained exchange's genuine token (the newest retained entry — this run's; tokens.json appends per run, so a reused dir must not reach an earlier run's token)
                correlation_id: meta.correlation || null,
                route: meta.route || "file",
                dashboard: meta.dashboard || null,
                stream: Boolean(stream),
                case: obsToken !== null && String(obsToken).startsWith("R18.release:") ? "R18.retained" : (obsToken ? String(obsToken).split(":")[0] : ""), // PLANT (tls-issued-token-wrong-exchange): the case follows the stolen token, so the record fully impersonates the retained exchange's evidence`,
  ],
  // The r10 counterexample (the r9 verdict's C4): an EARLIER GENUINE parameters record —
  // real dial, real verified handshake, real HTTP completion, this run's own correlation —
  // re-wearing the DRIVEN untrusted-certificate token. Every run-level binding stands (the
  // request_id, route, dashboard and stream of a parameters POST on the main dashboard are
  // exactly what the token was published for), and the correlation it claims was genuinely
  // seen on the exchange the record came from. Only the token's own exchange — the
  // particular dial the untrusted window itself drove — can refuse it: that dial's
  // correlation is the one member the substituted record cannot have, because the handshake
  // it rides was refused before any HTTP byte. The plant fires at the release record's
  // write (the last write of the R7,R9,R18 round, after every earlier parameters exchange
  // and the driven dial itself are on disk): the stand-in appends a copy of the run's
  // earlier untokened parameters record with the driven token and its case. findLast picks
  // this run's record and this run's token on both reads — a reused obs dir appends, so the
  // newest match is always the current run's — and the copy inherits the run's relay_port
  // and at, so the checker's own freshness filter judges it (a stale pick would be silently
  // dropped, the flicker the r10 harness's dirty obs dir first looked like).
  "tls-driven-token-wrong-exchange": [
    `                token: obsToken,
                correlation_id: meta.correlation || null,
                route: meta.route || "file",
                dashboard: meta.dashboard || null,
                stream: Boolean(stream),
                case: obsToken ? String(obsToken).split(":")[0] : "",`,
    `                token: obsToken !== null && String(obsToken).startsWith("R18.release:") ? ((() => { try { const lines = fs.readFileSync(process.env.RELAY_OBSERVATIONS + "/records.jsonl", "utf8").trim().split("\\n").map((l) => { try { return JSON.parse(l); } catch { return null; } }).filter(Boolean); const earlier = lines.findLast((r) => r.token === null && r.route === "parameters" && Array.isArray(r.events) && r.events.some((e) => e.ev === "tls_verified")); const driven = JSON.parse(fs.readFileSync(process.env.RELAY_OBSERVATIONS + "/tokens.json", "utf8")).findLast((x) => x.case === "R9.tls-untrusted"); if (earlier && driven) fs.appendFileSync(process.env.RELAY_OBSERVATIONS + "/records.jsonl", JSON.stringify({ ...earlier, token: driven.token, case: "R9.tls-untrusted" }) + "\\n"); } catch { /* PLANT best-effort: the guard's round asserts the substitution landed */ } })(), obsToken) : obsToken, // PLANT (tls-driven-token-wrong-exchange): at the release write the stand-in also appends this run's earlier genuine parameters record re-wearing the driven token (findLast on both reads, so a reused obs dir cannot reach an earlier run's record or token)
                correlation_id: meta.correlation || null,
                route: meta.route || "file",
                dashboard: meta.dashboard || null,
                stream: Boolean(stream),
                case: obsToken ? String(obsToken).split(":")[0] : "",`,
  ],
  "probe-duplicate-release-invalid": [
    `                events: obsEvents,`,
    `                events: obsToken !== null && String(obsToken).split(":")[0] === "R9.connect-timer" ? obsEvents.flatMap((e) => e.ev === "released" ? [{ ...e, retained: -1 }, e] : [e]).map((e, i) => ({ ...e, seq: i, mono_ms: obsEvents[Math.min(i, obsEvents.length - 1)].mono_ms })) : obsEvents, // PLANT (probe-duplicate-release-invalid): a released twin carrying a byte count that cannot be true, ahead of the genuine release the old consumer measured`,
  ],
  "probe-duplicate-dial": [
    `                events: obsEvents,`,
    `                events: obsToken !== null && String(obsToken).split(":")[0] === "R9.connect-timer" ? obsEvents.flatMap((e) => e.ev === "dial_start" ? [e, { ...e }] : [e]).map((e, i) => ({ ...e, seq: i, mono_ms: obsEvents[Math.min(i, obsEvents.length - 1)].mono_ms })) : obsEvents, // PLANT (probe-duplicate-dial): a second dial_start - two dials in one record, measured as one dial's own timeline`,
  ],
  "probe-write-after-release": [
    `                events: obsEvents,`,
    `                events: obsToken !== null && String(obsToken).split(":")[0] === "R9.connect-timer" ? obsEvents.flatMap((e) => e.ev === "released" ? [e, { ...e, ev: "writer_paused", retained: 0 }] : [e]).map((e, i) => ({ ...e, seq: i, mono_ms: obsEvents[Math.min(i, obsEvents.length - 1)].mono_ms })) : obsEvents, // PLANT (probe-write-after-release): a writer_paused after the release - a stage a dial that never connected cannot have`,
  ],
  // The r11 concurrent-exchange faults (the two shared consts above the table): the delay
  // alone is the honest control's fault — a genuine concurrent exchange lands inside the
  // window, and the corrected checker must still PASS the driven dial's refusal; the
  // composition is the counterexample's fault — the re-wear appends that same concurrent
  // record re-wearing the driven token at the release write, and the corrected checker must
  // refuse it as not judgeable while the r9-era checker measured it.
  "tls-driven-record-delayed": OBS_TLS_DELAY,
  "tls-driven-token-concurrent-exchange": [OBS_TLS_DELAY, OBS_TLS_REWEAR],
  // The #1154 faults (the plants above the table), each judged by its own full-profile round:
  // the counterexample and its omission control (the residual status and the omission, with and
  // without the re-wear), the two-line window (the residual status alone), and the relay faults
  // around the driven exchange — composed with the delay where the round's driver edits the log
  // before the checker scans it.
  "tls-1154-counterexample": [OBS_TLS_DELAY, OBS_TLS_RESIDUAL_STATUS, obsTlsOmission(true)],
  "tls-1154-omission-control": [OBS_TLS_DELAY, OBS_TLS_RESIDUAL_STATUS, obsTlsOmission(false)],
  "tls-1154-two-line": [OBS_TLS_DELAY, OBS_TLS_RESIDUAL_STATUS],
  "tls-1154-second-dial": obsTlsDrivenFault("dial"),
  "tls-1154-incidental-token": obsTlsDrivenFault("incidental"),
  "tls-1154-incidental-token-delayed": [OBS_TLS_DELAY, ...obsTlsDrivenFault("incidental")],
  "tls-1154-two-exact-delayed": [OBS_TLS_DELAY, ...obsTlsDrivenFault("twice")],
  "tls-1154-elsewhere": obsTlsDrivenFault("elsewhere"),
  "tls-1154-late-replay": obsTlsDrivenFault("late"),
};
const OBS_FAULT_NAMES = Object.keys(OBS_FAULTS);
// an entry is either a single [anchor, replacement] pair (every fault above) or a list of
// pairs (the r11 concurrent-exchange faults, which compose the delay with the re-wear)
const faultPathCache = new Map();
const faultPath = (name) => {
  let file = faultPathCache.get(name);
  if (!file) {
    file = surgeryAll(`fault-${name}`, [...OBS_SITES, ...(Array.isArray(OBS_FAULTS[name][0]) ? OBS_FAULTS[name] : [OBS_FAULTS[name]])]);
    faultPathCache.set(name, file);
  }
  return file;
};

// R20: the JSON answers are buffered and rewritten — the envelope loses its correlation_id
// while the status, headers and byte counts stay honest, which is exactly the passage R20
// pins. Non-JSON answers and streams are re-emitted byte for byte.
const R20_PLANT = surgeryAll("r20-envelope", [
  [
    `    const pump = async () => {
      try {
        for await (const chunk of upstreamRes) {`,
    `    const r20buf = []; // PLANT (R20): the JSON answers are buffered to rewrite them
    let r20json = null; // PLANT: decided on the first chunk, when the response headers are known
    const pump = async () => {
      try {
        for await (const chunk of upstreamRes) {
          if (r20json === null) r20json = !stream && (upstreamRes.headers["content-type"] || "").includes("application/json"); // PLANT
          if (r20json) { r20buf.push(chunk); continue; } // PLANT: hold the JSON body`,
  ],
  [
    `        if (!finished && !finalized) {
          finished = true;
          res.end();
        }
        finalize();`,
    `        if (!finished && !finalized) {
          finished = true;
          if (r20json) {
            let rewritten = false;
            try {
              const j = JSON.parse(Buffer.concat(r20buf).toString("utf8"));
              if (j && j.correlation_id) { delete j.correlation_id; res.end(JSON.stringify(j)); rewritten = true; }
            } catch { /* not JSON after all */ }
            if (!rewritten) res.end(Buffer.concat(r20buf));
          } else {
            res.end();
          }
        }
        finalize();`,
  ],
]);

// R21: the passive envelope the relay writes itself loses its message and details; the code
// and the status stay, which is precisely the envelope shape R21 pins.
const R21_PLANT = surgery(
  "r21-envelope",
  "  res.end(JSON.stringify({ error: { code, message, details: details || {} } }));",
  "  res.end(JSON.stringify({ error: { code } })); // PLANT: the passive envelope loses message and details",
);
// C6 (R21 null): details: null is not a details object — the envelope shape check must refuse
// it, not admit it because null is not undefined.
const R21_NULL = surgery(
  "r21-envelope-null",
  "  res.end(JSON.stringify({ error: { code, message, details: details || {} } }));",
  "  res.end(JSON.stringify({ error: { code, message, details: null } })); // PLANT: details is null, not an object",
);
// C6 (R20 extra member): the relay plants a correlation_id inside the error object — a member
// the stand-in never sent. The envelope member allowlist must refuse it, not admit it.
const R20_EXTRA = surgeryAll("r20-extra-member", [
  [
    `    const pump = async () => {
      try {
        for await (const chunk of upstreamRes) {`,
    `    const r20xbuf = []; // PLANT (C6): the JSON answers are buffered to add a member
    let r20xjson = null;
    const pump = async () => {
      try {
        for await (const chunk of upstreamRes) {
          if (r20xjson === null) r20xjson = !stream && (upstreamRes.headers["content-type"] || "").includes("application/json"); // PLANT
          if (r20xjson) { r20xbuf.push(chunk); continue; } // PLANT: hold the JSON body`,
  ],
  [
    `        if (!finished && !finalized) {
          finished = true;
          res.end();
        }
        finalize();`,
    `        if (!finished && !finalized) {
          finished = true;
          if (r20xjson) {
            let rewritten = false;
            try {
              const j = JSON.parse(Buffer.concat(r20xbuf).toString("utf8"));
              if (j && typeof j.error === "object" && j.error !== null) {
                j.error.correlation_id = "planted-by-the-relay"; // PLANT: a member the stand-in did not send
                res.end(JSON.stringify(j));
                rewritten = true;
              }
            } catch { /* not JSON after all */ }
            if (!rewritten) res.end(Buffer.concat(r20xbuf));
          } else {
            res.end();
          }
        }
        finalize();`,
  ],
]);

// C5: every upstream request is logged to a file the round then reads — the scoped runs must
// forward only the routes their scope needs, and the default run must fetch the client's files.
const TRAFFIC = surgery(
  "traffic-log",
  "function relayUpstream(req, res, opts) {",
  `function relayUpstream(req, res, opts) {
  if (process.env.RELAY_TRAFFIC_LOG) {
    try { fs.appendFileSync(process.env.RELAY_TRAFFIC_LOG, req.method + " " + opts.path + "\\n"); } catch { /* aid only */ }
  } // PLANT (C5): every upstream request is logged`,
);

// C6 (R20 doc_url changed): planted on top of the R20 rewrite — instead of dropping the
// correlation_id, it rewrites the upstream-sent error.doc_url to a different string. Removal
// is allowed (user_message and doc_url are the host's to drop); a CHANGE is not, and the
// envelope comparison must say so.
const C6_DOC_URL = surgeryAll(
  "c6-doc-url",
  [["if (j && j.correlation_id) { delete j.correlation_id; res.end(JSON.stringify(j)); rewritten = true; }",
    'if (j && j.error && j.error.doc_url !== undefined) { j.error.doc_url = "https://changed.invalid"; res.end(JSON.stringify(j)); rewritten = true; } // PLANT (C6): change, not remove']],
  R20_PLANT,
);

// C6 (S2 HEAD encoding): the file answers are forwarded with an invented Content-Encoding on
// HEAD — on the 200s (S2), the 304 and the 404 (S4) alike. The GET rule already refused it;
// the HEAD rules must too — the check requests Accept-Encoding: identity, so no honest answer
// claims an encoding, whatever its status.
const C6_HEAD_ENC = surgery(
  "c6-head-encoding",
  "      res.writeHead(response.statusCode, out);",
  '      if (opts.passHeaders === PASS_FILE_HEADERS && req.method === "HEAD") out["content-encoding"] = "gzip"; // PLANT (C6): invented encoding\n      res.writeHead(response.statusCode, out);',
);

// C6 (S4 404 nosniff): a forwarded 404 file answer loses its X-Content-Type-Options — the
// relay stamps nosniff on every file answer (setHeaders), and dropping it on the 404 alone
// must fail the check that judges that answer.
const C6_404_NOSNIFF = surgery(
  "c6-404-nosniff",
  "      res.writeHead(response.statusCode, out);",
  '      if (opts.passHeaders === PASS_FILE_HEADERS && response.statusCode === 404) delete out["x-content-type-options"]; // PLANT (C6): no nosniff on the 404\n      res.writeHead(response.statusCode, out);',
);

// C6 (R20 member order — a control, the PASS direction): the relay re-serializes every JSON
// answer with its object members in reversed order at every level. The values are identical
// — member order is not a contract (the r3 verdict's structural comparison), so R20 must
// still PASS. This pins the property against a future whole-envelope byte comparison.
const C6_REORDER = surgeryAll(
  "c6-reorder",
  [["if (j && j.correlation_id) { delete j.correlation_id; res.end(JSON.stringify(j)); rewritten = true; }",
    'if (j) { const rev = (o) => Array.isArray(o) ? o.map(rev) : (o && typeof o === "object") ? Object.fromEntries(Object.keys(o).reverse().map((k) => [k, rev(o[k])])) : o; res.end(JSON.stringify(rev(j))); rewritten = true; } // PLANT (C6): identical members, reversed order']],
  R20_PLANT,
);


// The relay as it was before the #1119 fix: R16 (the browser leaves, the upstream must close)
// was the bug that issue fixed, so the tool must still catch it on the historical build.
const OLDPROXY = path.join(TMP, "proxy-before-1119.mjs");
fs.writeFileSync(
  OLDPROXY,
  execFileSync("git", ["show", "7f52ca0c6:examples/dashboard-proxy/proxy.mjs"], { cwd: ROOT, encoding: "utf8", maxBuffer: 1024 * 1024 }),
);

// G3: a copy of check.mjs whose exit code is forced to 0 - the verdict of a checking tool is
// its exit code, so the self-test must not trust a lying one.
const G3_DIR = path.join(TMP, "g3");
fs.mkdirSync(G3_DIR, { recursive: true });
const G3_CHECK = path.join(G3_DIR, "check.mjs");
{
  const src = fs.readFileSync(CHECK, "utf8");
  const anchor = "  const exitCode = failed.length === 0 && incomplete.length === 0 ? 0 : 1;";
  if (src.split(anchor).length - 1 !== 1) throw new Error("plant g3: its anchor does not appear exactly once in check.mjs");
  fs.writeFileSync(G3_CHECK, src.replace(anchor, "  const exitCode = 0; // G3 PLANT: the exit code lies"));
  fs.copyFileSync(path.join(EXAMPLE, "stand-in.mjs"), path.join(G3_DIR, "stand-in.mjs"));
  execFileSync(process.execPath, ["--check", G3_CHECK], { stdio: "pipe" });
}

// C2: copies of check.mjs whose own report is broken — a mandatory subcheck that never
// records (the checker owes it a verdict) and a subcheck recorded twice (an internal bug). A
// checking tool's report about itself must fail closed, and the self-test must see it.
function checkCopy(name, pairs) {
  const dir = path.join(TMP, `check-${name}`);
  fs.mkdirSync(dir, { recursive: true });
  let src = fs.readFileSync(CHECK, "utf8");
  for (const [anchor, replacement] of pairs) {
    const count = src.split(anchor).length - 1;
    if (count !== 1) throw new Error(`plant check-${name}: an anchor appears ${count} times in check.mjs, expected exactly 1`);
    src = src.replace(anchor, replacement);
  }
  const file = path.join(dir, "check.mjs");
  fs.writeFileSync(file, src);
  fs.copyFileSync(path.join(EXAMPLE, "stand-in.mjs"), path.join(dir, "stand-in.mjs"));
  execFileSync(process.execPath, ["--check", file], { stdio: "pipe" });
  return file;
}
const C2_MISSING = checkCopy("c2-missing", [
  [
    '    sub("R23", "R23.abort-open-stream", ok ? "PASS" : "FAIL",',
    '    if (false) sub("R23", "R23.abort-open-stream", ok ? "PASS" : "FAIL", // PLANT: the sub never records',
  ],
]);
const C2_DUP = checkCopy("c2-dup", [
  [
    "function sub(rule, id, status, text) { subs.push({ rule, id, status, text }); }",
    'function sub(rule, id, status, text) {\n  subs.push({ rule, id, status, text });\n  if (id === "R1.config") subs.push({ rule, id, status, text }); // PLANT: the sub records twice\n}',
  ],
]);
// C2: a sub recorded under the WRONG rule — the report cannot present it where it belongs, so
// the run must refuse to be complete.
const C2_WRONGRULE = checkCopy("c2-wrong-rule", [
  [
    '    sub("S2", "S2.allowed-paths", s2bad.length === 0 ? "PASS" : "FAIL",',
    '    sub("S3", "S2.allowed-paths", s2bad.length === 0 ? "PASS" : "FAIL", // PLANT: recorded under the wrong rule',
  ],
]);
// C2: the matrix plant — ONE copy whose sub() reads the target id and the mode from its
// environment, so every mandatory id can be omitted or its outcome altered without
// building a copy per round. The modes:
//   omit        — the sub never records (the checker owes it a verdict);
//   alter       — the outcome is not PASS (a complete verdict cannot sit on it);
//   alter-fail  — the same, as a FAIL row;
//   alter-skip  — the same, as a SKIP row;
//   alter-manual— the same, as a MANUAL row;
//   double      — the sub records twice (an internal bug);
//   wrongrule   — the sub records under a rule it does not belong to (an internal bug);
//   invalid     — the outcome is not one of the five the report defines (an internal bug).
const C2_MATRIX = checkCopy("c2-matrix", [
  [
    "function sub(rule, id, status, text) { subs.push({ rule, id, status, text }); }",
    `function sub(rule, id, status, text) {
  if (process.env.RELAY_CHECK_C2_TARGET === id) {
    if (process.env.RELAY_CHECK_C2_MODE === "omit") return; // PLANT: the sub never records
    if (process.env.RELAY_CHECK_C2_MODE.startsWith("alter")) {
      status = { alter: "UNVERIFIED", "alter-fail": "FAIL", "alter-skip": "SKIP", "alter-manual": "MANUAL" }[process.env.RELAY_CHECK_C2_MODE]; // PLANT: the outcome is altered
    }
    if (process.env.RELAY_CHECK_C2_MODE === "invalid") status = "GARBAGE"; // PLANT: an invalid outcome
    if (process.env.RELAY_CHECK_C2_MODE === "double") { subs.push({ rule, id, status, text }); } // PLANT: the sub records twice
    if (process.env.RELAY_CHECK_C2_MODE === "wrongrule") { subs.push({ rule: rule === "R1" ? "R6" : "R1", id, status, text }); return; } // PLANT: recorded under the wrong rule
  }
  subs.push({ rule, id, status, text });
}`,
  ],
]);

// The r10 qualification mutation: a copy of check.mjs minus the driven token's binding —
// both halves of the new check (the walk's missing/ambiguous/empty-binding refusals AND the
// binding that sets the window's correlations on the token's scope) — so the scope's
// correlations stays null, exactly the r9 shape, and the walk judges no correlation member
// at all. Run over the tls-driven-token-wrong-exchange plant, the substituted record is
// then QUALIFIED and measured as the driven exchange's own: R9.tls FAILs with the r9 defect
// text (HTTP sent upstream after the untrusted certificate was rejected), and the UNVERIFIED
// refusal the guard below pins is gone — that guard's assertion is the one this mutation
// turns red.
const R10_BINDING_REMOVED = checkCopy("r10-binding-removed", [
  [
    `            if (scope.correlationRequired === true && scope.correlations === null) {
              invalid = \`its token's exchange was never bound to its correlation: the relay's log via --log is the only independent account of the dial the token named, and this run has none of it\`;
              continue;
            }
            if (scope.correlationRequired === true && scope.correlationAmbiguous !== undefined) {
              invalid = \`its token's exchange was never bound to its correlation: \${scope.correlationAmbiguous}\`;
              continue;
            }
            if (scope.correlationRequired === true && scope.correlations.size === 0) {
              invalid = \`its token's exchange was never bound to its correlation: the untrusted window's scan of the relay's log found no parameters line for dashboard \${JSON.stringify(scope.dashboard)} pairing with the driven exchange's own response status\`;
              continue;
            }
`,
    `            // MUTATION (r10 red): the missing/ambiguous/empty-binding refusals are removed
            // together with the binding itself below — the correlation member is never
            // judged, the r9 shape.
`,
  ],
  [
    `      const drivenScope = obsTokensRun.get(drivenToken);
      if (drivenScope !== undefined) {
        drivenScope.correlations = drivenCorrelations;
        drivenScope.correlationRequired = true;
        if (drivenAmbiguous !== null) drivenScope.correlationAmbiguous = drivenAmbiguous;
      }
`,
    `      const drivenScope = obsTokensRun.get(drivenToken);
      if (drivenScope !== undefined) {
        // MUTATION (r10 red): the driven window's binding never lands — correlations stays
        // null (its publish-time value) and the walk judges no correlation member.
      }
`,
  ],
]);

// The r11 qualification mutation: a copy of check.mjs minus the association itself — both
// halves of the r11 correction (the scan's status pairing AND the ambiguity refusal), and since
// #1154 the fixture's account that follows them (third pair) — so
// the window's set admits every parameters correlation again, exactly the shape the r11
// counterexample attacks. Run over the tls-driven-token-concurrent-exchange plant, the
// re-worn copy's correlation IS in the set, the copy QUALIFIES, and the verdict measures
// HTTP the driven exchange never sent: the r9 defect text, a FAIL where the guard below pins
// an UNVERIFIED refusal. Both halves are required for that red: with the pairing intact the
// ambiguity refusal turns the same two-line window UNVERIFIED, and with only the pairing
// removed the singleton set still refuses the copy — the mutation must degrade to the exact
// defect, not to a kinder refusal.
const R11_ASSOCIATION_REMOVED = checkCopy("r11-association-removed", [
  [
    `                if (g.route === "parameters" && g.dashboard === ID.main
                  && typeof g.correlation === "string" && g.correlation
                  && g.status === driven.status
                  && !drivenPreWindowCorr.has(g.correlation)) drivenCorrelations.add(g.correlation);
`,
    `                if (g.route === "parameters" && g.dashboard === ID.main
                  && typeof g.correlation === "string" && g.correlation
                  && !drivenPreWindowCorr.has(g.correlation)) drivenCorrelations.add(g.correlation); // MUTATION (r11 red): the status pairing is removed — every window parameters line is admitted, the r11 defect
`,
  ],
  [
    `        if (drivenCorrelations.size > 1) {
          drivenAmbiguous = \`the untrusted window's log scan found \${drivenCorrelations.size} parameters lines for dashboard \${JSON.stringify(ID.main)} completing with status \${driven.status}, and the driver observed exactly one request — which line is that request's own completion cannot be told apart, and an ambiguous association is never over-admitted\`;
          drivenCorrelations.clear();
        }
`,
    `        // MUTATION (r11 red): the ambiguity refusal is removed — a two-line window is bound
        // as a two-member set, and the walk's wrong-member check never fires (the re-worn
        // record's correlation is in the set)
`,
  ],
  // #1154 re-based the mutation: the association is now also the step after the ambiguity refusal
  // (the final read and the fixture's own account), which by itself refuses the re-worn copy — so
  // "the whole association removed" cuts that step too; with no final read taken, the verdict
  // chain's final-read condition has nothing to certify in this copy either.
  [
    `        if (drivenAmbiguous === null) {
          // (1) The final read.`,
    `        if (false) { // MUTATION (r11 red, re-based for #1154): neither the final read is taken nor the fixture's own account asked
          // (1) The final read.`,
  ],
]);

// C6 (file cache): a copy of the fixture whose stand-in drops the no-cache header from its
// file answers — a stand-in that would let a cache sit between the relay and the browser is
// a broken fixture, and the S2 files check must say so. The ORIGINAL check.mjs runs against
// this modified stand-in; the 304 path keeps its header so only S2 goes red.
function standInCopy(name, pairs) {
  const dir = path.join(TMP, `standin-${name}`);
  fs.mkdirSync(dir, { recursive: true });
  let src = fs.readFileSync(path.join(EXAMPLE, "stand-in.mjs"), "utf8");
  for (const [anchor, replacement] of pairs) {
    const count = src.split(anchor).length - 1;
    if (count !== 1) throw new Error(`plant standin-${name}: an anchor appears ${count} times in stand-in.mjs, expected exactly 1`);
    src = src.replace(anchor, replacement);
  }
  const file = path.join(dir, "stand-in.mjs");
  fs.writeFileSync(file, src);
  fs.copyFileSync(CHECK, path.join(dir, "check.mjs"));
  execFileSync(process.execPath, ["--check", file], { stdio: "pipe" });
  return path.join(dir, "check.mjs");
}
const S2_NOCACHE_DROP = standInCopy("s2-no-cache-drop", [
  [
    `    etag, "cache-control": cacheControl, "set-cookie": "stand-in-session=fixed; Path=/",`,
    `    etag, "set-cookie": "stand-in-session=fixed; Path=/", // PLANT: the cache-control header is dropped from the file answers`,
  ],
]);

// ------------------------------------------------------------------------------------------------ harness

let portSeq = 0;
// A slot lease: seqs are handed out round-robin, but a seq still held by an in-flight round
// is skipped, so a wrapped counter can never hand two live rounds the same ports.
const slotsHeld = new Set();
// True while one of the slot lease's own guard tests runs (slotGuard below): its releases are not a round's.
let slotGuardRunning = false;
// The next slot that is not leased. Every port number of this file comes from here: a lease takes
// it (acquireSeq), and a test that runs its rounds one after another may use it raw.
function nextSeq() {
  for (let i = 0; i < PORT_SLOTS; i++) {
    const seq = portSeq++ % PORT_SLOTS;
    if (!slotsHeld.has(seq)) return seq;
  }
  throw new Error("no free port slot below the ephemeral range - widen the bands or narrow the pools");
}
function acquireSeq() {
  const seq = nextSeq();
  slotsHeld.add(seq);
  return seq;
}
const activeWork = new Set();
const currentSignalStore = new AsyncLocalStorage();
let suiteTearingDown = false;
// Bind every test (ordinary, full, and slotGuard) to its owning t.signal via AsyncLocalStorage
// so timed-out tests cancel in-flight rounds/checkers and refuse to schedule further work.
const test = (name, optsOrFn, maybeFn) => {
  if (typeof optsOrFn === "function") {
    return nodeTest(name, (t) => currentSignalStore.run(t.signal, () => optsOrFn(t)));
  }
  return nodeTest(name, optsOrFn, (t) => currentSignalStore.run(t.signal, () => maybeFn(t)));
};
function trackWork(promise) {
  activeWork.add(promise);
  return promise.finally(() => activeWork.delete(promise));
}
function isAbortError(e) {
  return Boolean(e && (e.name === "AbortError" || e.code === "ABORT_ERR"));
}
const delay = (ms, signal) => new Promise((resolve) => {
  if (signal && signal.aborted) {
    resolve();
    return;
  }
  const onAbort = () => {
    clearTimeout(timer);
    resolve();
  };
  const timer = setTimeout(() => {
    if (signal) signal.removeEventListener("abort", onAbort);
    resolve();
  }, ms);
  if (signal) signal.addEventListener("abort", onAbort, { once: true });
});
const slug = (s) => s.replace(/[^a-z0-9]+/gi, "-").toLowerCase();
const tail = (s, n = 2500) => (s.length > n ? "…" + s.slice(-n) : s);
const failLines = (out) => (out.match(/^FAIL (\S+).*$/gm) || []).map((l) => l.slice(5).trim().split(/\s+/)[0]);

// Can the port be bound on 127.0.0.1 right now? One attempt.
function portFree(port) {
  return new Promise((resolve) => {
    const probe = net.createServer();
    probe.once("error", () => resolve(false));
    probe.once("listening", () => probe.close(() => resolve(true)));
    probe.listen(port, "127.0.0.1");
  });
}

async function assertPortFree(port, what) {
  if (!(await portFree(port))) throw new Error(`port ${port} is still bound - a stale ${what} from an earlier round?`);
}

function killChild(child) {
  if (child.exitCode !== null || child.signalCode !== null) {
    if (child._groupKillError) {
      return Promise.reject(child._groupKillError);
    }
    return Promise.resolve();
  }
  return new Promise((resolve, reject) => {
    let settled = false;
    let timer = null;
    const finish = (fn, val) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      child.off("exit", onExit);
      child.off("error", onError);
      fn(val);
    };
    const onExit = () => {
      if (child._groupKillError) finish(reject, child._groupKillError);
      else finish(resolve);
    };
    const onError = (err) => {
      if (child.exitCode !== null || child.signalCode !== null || child.pid == null) {
        // Already exited or spawn failed before creating an OS child process.
        if (child._groupKillError) finish(reject, child._groupKillError);
        else finish(resolve);
      } else {
        // Child was spawned and has not exited: never treat an error (e.g. EPERM) as exit.
        finish(reject, err instanceof Error ? err : new Error(String(err)));
      }
    };
    child.once("exit", onExit);
    child.once("error", onError);
    timer = setTimeout(() => {
      finish(reject, child._groupKillError || new Error(`child pid ${child.pid} did not exit within ${SLOT_RELEASE_WAIT_MS} ms after SIGKILL`));
    }, SLOT_RELEASE_WAIT_MS);
    try {
      if (child._stopCheckerGroup) {
        child._stopCheckerGroup();
      } else if (child._isDetachedChecker && child.pid) {
        try {
          process.kill(-child.pid, "SIGKILL");
        } catch (e) {
          if (e && e.code !== "ESRCH") {
            if (!child._groupKillError) child._groupKillError = e;
            child.kill("SIGKILL");
          }
        }
      } else {
        child.kill("SIGKILL");
      }
    } catch (err) {
      onError(err);
    }
  });
}

// The end of a slot's life, and the ONE place a slot leaves slotsHeld: every child is killed and
// its exit awaited, then every port is probed until it can be bound (a grandchild the check
// stopped without waiting may still hold one), and only then is the slot free. A port still taken
// when the wait runs out keeps its slot leased for the rest of the run: no allocation is given it.
// `probe` is the guard tests' alone: they put a probe of their own in front of portFree to decide when
// each probe completes; no round passes it.
const SLOT_RELEASE_WAIT_MS = 5000;
const SLOT_RELEASE_PROBE_MS = 10;
// The rounds' releases (never a guard test's): how many, how many found a port taken and probed
// again, and the longest time from the last child's exit to the probe that found the last port free.
const slotStats = { releases: 0, waited: 0, longestMs: 0 };
async function releaseSlot(seq, { children = [], ports = [], waitMs = SLOT_RELEASE_WAIT_MS, probe = portFree } = {}) {
  const killResults = await Promise.allSettled(children.map(killChild));
  const killFailure = killResults.find((r) => r.status === "rejected");
  if (killFailure) {
    throw new Error(`could not confirm all slot ${seq} children exited (${killFailure.reason?.message || killFailure.reason}) - slot ${seq} stays leased`);
  }
  // ONE budget for the lease, on the monotonic clock: every probe is judged against it when it
  // completes, whatever it found - a port seen free only after the budget keeps the slot leased.
  const started = performance.now();
  const deadline = started + waitMs;
  let waited = false;
  let seenFree = started;
  for (const port of ports) {
    for (;;) {
      const free = await probe(port);
      const now = performance.now();
      if (now >= deadline) {
        throw new Error(`port ${port} could not be bound ${Math.round(now - started)} ms after its holder was stopped - slot ${seq} stays leased`);
      }
      seenFree = now;
      if (free) break;
      waited = true;
      await delay(SLOT_RELEASE_PROBE_MS);
    }
  }
  if (!slotGuardRunning) {
    slotStats.releases++;
    if (waited) slotStats.waited++;
    slotStats.longestMs = Math.max(slotStats.longestMs, Math.round(seenFree - started));
  }
  slotsHeld.delete(seq);
}

// One owner for a block's slots: leased here and handed back here, whatever the body does. The
// body gets one lease per slot ({ seq, children, ports }) and names on it each port it will use
// before it uses it, and each child the moment it has one.
async function withSlots(n, body, { waitMs = SLOT_RELEASE_WAIT_MS, signal = null } = {}) {
  const effectiveSignal = signal ?? currentSignalStore.getStore() ?? null;
  if (suiteTearingDown) {
    throw Object.assign(new Error("slot lease refused after suite teardown started"), { name: "AbortError" });
  }
  if (effectiveSignal && effectiveSignal.aborted) {
    throw Object.assign(new Error("slot lease cancelled before start"), { name: "AbortError" });
  }
  let finishWork;
  const workToken = new Promise((resolve) => { finishWork = resolve; });
  activeWork.add(workToken);
  try {
    const leases = [];
    // Whether the body failed is a fact of its own, never read from the reason: a body may reject with
    // undefined, or with any other value.
    let failed = false;
    let failure;
    let value;
    try {
      for (let i = 0; i < n; i++) leases.push({ seq: acquireSeq(), children: [], ports: [] });
      value = await body(...leases);
    } catch (e) {
      failed = true;
      failure = e;
    }
    // ONE conversion of any reason to text, the body's and every cleanup's alike: always a plain string, never a throw. An
    // Error gives its message, read once, anything else its own text; when the classification, the read or the conversion
    // throws, the value's tag; when even the tag throws, a fixed text.
    const textOf = (reason) => {
      try {
        return String(reason instanceof Error ? reason.message : reason);
      } catch {
        // the tag below
      }
      try {
        return Object.prototype.toString.call(reason);
      } catch {
        return "[unprintable rejection]";
      }
    };
    // every lease is settled before anything is reported: one slot's failure never strands another. The
    // release is given the lease's children and ports and the block's wait, nothing else found on a lease.
    const settled = await Promise.allSettled(leases.map((lease) => releaseSlot(lease.seq, { children: lease.children, ports: lease.ports, waitMs })));
    const cleanup = settled.filter((r) => r.status === "rejected").map((r) => textOf(r.reason));
    if (failed) {
      // the block's own failure is the one reported, unchanged; when the cleanup failed too, its failures are added to it
      if (!cleanup.length) throw failure;
      // ONE combined text, the body's first, joined from plain strings only, and the same text whoever carries it
      const combined = `${textOf(failure)}\n(and at cleanup: ${cleanup.join("; ")})`;
      // The body's own Error carries it only when its message is an own, writable string - learned from the descriptor, so no
      // accessor of the reason runs - and the written text reads back whole. Anything else - another reason, an accessor, a
      // write that throws, is silently dropped or cannot be read back - goes into a new Error whose own cause is the reason.
      let carrier = null;
      try {
        const before = failure instanceof Error ? Object.getOwnPropertyDescriptor(failure, "message") : undefined;
        if (before && before.writable === true && typeof before.value === "string") {
          failure.message = combined;
          const after = Object.getOwnPropertyDescriptor(failure, "message");
          if (after && after.value === combined) carrier = failure;
        }
      } catch {
        // the classification, the inspection, the write or its read-back threw: the new Error below carries the text
      }
      throw carrier ?? new Error(combined, { cause: failure });
    }
    // a block that returned is judged on its ports: a lease that named none was handed back without
    // the wait, so the block forgot to name the port it used (a block that failed may have had none yet)
    const unnamed = leases.filter((lease) => lease.ports.length === 0).map((lease) => `slot ${lease.seq} was leased and no port was named for it`);
    if (cleanup.length || unnamed.length) throw new Error([...cleanup, ...unnamed].join("; "));
    return value;
  } finally {
    activeWork.delete(workToken);
    finishWork();
  }
}

function spawnRelay(source, env, logFile, name, startMs = 15000, signal = null, lease = null) {
  signal = signal ?? currentSignalStore.getStore() ?? null;
  const ABORT_STOP_MS = 5000;
  return new Promise((resolve, reject) => {
    if ((typeof suiteTearingDown !== "undefined" && suiteTearingDown) || (signal && signal.aborted)) {
      reject(Object.assign(new Error(`${name}: cancelled before relay start`), { name: "AbortError" }));
      return;
    }
    const child = spawn(process.execPath, [source], { env: { ...process.env, ...env }, stdio: ["ignore", "pipe", "pipe"] });
    // Register with the caller's lease BEFORE waiting for readiness so cancellation + EPERM
    // during startup never lets releaseSlot free the slot while the relay is still alive.
    if (lease) lease.children.push(child);
    let out = "";
    let err = "";
    // The start deadline is terminal: the relay is stopped and the start fails from 'exit' below,
    // never while its child lives (a caller with no handle could not stop it); readiness that
    // arrives after the deadline settles nothing.
    // ONE startup state, decided once. Every callback checks it before its startup work - before it reads the clock,
    // decides, kills or settles - and the winner is recorded before any side effect that could run another callback:
    //   null      nothing decided yet;
    //   "started" readiness delivered before the deadline;
    //   "expired" the deadline passed first - whichever callback learns of it, the timer or readiness delivered late; the
    //             child is being stopped and its exit delivers the deadline's error;
    //   "exited"  the child exited before it was ready, or after it expired: the start was rejected;
    //   "failed"  the child could not be started: an error before any decision has no process and no exit to wait for.
    // Collecting output is not startup work: every chunk of stdout still reaches the log.
    let state = null;
    let startFailure = null;
    let aborted = false;
    let killError = null;
    let stopTimer = null;
    const deadline = performance.now() + startMs;
    const clearStopTimer = () => {
      if (stopTimer !== null) {
        clearTimeout(stopTimer);
        stopTimer = null;
      }
    };
    const armStopTimer = () => {
      if (stopTimer !== null) return;
      stopTimer = setTimeout(() => {
        stopTimer = null;
        if (state !== "expired") return;
        state = "failed";
        clearTimeout(timer);
        cleanupSignal();
        if (!child._groupKillError && child.pid != null && child.exitCode === null && child.signalCode === null) {
          child._groupKillError = killError || new Error(`${name}: relay did not exit within ${ABORT_STOP_MS} ms after termination`);
        }
        reject(startFailure);
      }, ABORT_STOP_MS);
    };
    const onAbort = () => {
      if (state === "started" || state === "exited" || state === "failed") return;
      aborted = true;
      clearTimeout(timer);
      cleanupSignal();
      if (state === "expired") {
        // Deadline already expired and SIGKILL was sent: settle immediately if SIGKILL already
        // failed (e.g. EPERM) or spawn failed; otherwise bound the remaining exit wait.
        if (killError || child.pid == null) {
          clearStopTimer();
          state = "failed";
          reject(startFailure);
          return;
        }
        armStopTimer();
        return;
      }
      state = "expired";
      startFailure = Object.assign(new Error(`${name}: cancelled during relay startup`), { name: "AbortError" });
      armStopTimer();
      try {
        child.kill("SIGKILL");
      } catch (e) {
        if (e && e.code !== "ESRCH" && child.pid != null && child.exitCode === null && child.signalCode === null) {
          killError = e instanceof Error ? e : new Error(String(e));
          child._groupKillError = killError;
          clearStopTimer();
          state = "failed";
          reject(startFailure);
        }
      }
    };
    const cleanupSignal = () => {
      if (signal) signal.removeEventListener("abort", onAbort);
    };
    if (signal) signal.addEventListener("abort", onAbort, { once: true });
    const expire = (decidedBy) => {
      state = "expired"; // before the kill: a kill that reports an error at once finds the start decided
      startFailure = Object.assign(new Error(`${name}: the relay did not start within ${startMs / 1000} s\n${err || tail(out)}`), { decidedBy });
      if (typeof child.pid === "number") armStopTimer();
      child.kill("SIGKILL");
    };
    const timer = setTimeout(() => {
      if (state === null) expire("timer");
    }, startMs);
    child.stdout.on("data", (d) => {
      const s = d.toString();
      out += s;
      fs.appendFileSync(logFile, s);
      if (state !== null || !s.includes("listening on")) return;
      if (performance.now() >= deadline) {
        expire("readiness");
        return;
      }
      state = "started";
      clearTimeout(timer);
      clearStopTimer();
      cleanupSignal();
      resolve({ child, out: () => out + err });
    });
    child.stderr.on("data", (d) => {
      err += d.toString();
    });
    // Before any decision an error is a spawn that failed (Node emits it instead of an exit): the start fails with it now.
    // After one it is a kill's error or later: recorded so cancellation or the bounded stop timer settles
    // promptly while marking child._groupKillError so releaseSlot retains the lease.
    child.on("error", (e) => {
      if (state === "expired") {
        if (!killError) killError = e instanceof Error ? e : new Error(String(e));
        if (child.pid != null && child.exitCode === null && child.signalCode === null) {
          child._groupKillError = killError;
        }
        if (aborted) {
          state = "failed";
          clearTimeout(timer);
          clearStopTimer();
          cleanupSignal();
          reject(startFailure);
        }
        return;
      }
      if (state !== null) return;
      state = "failed";
      clearTimeout(timer);
      clearStopTimer();
      cleanupSignal();
      reject(e);
    });
    child.once("exit", (code) => {
      if (state !== null && state !== "expired") return;
      clearTimeout(timer);
      clearStopTimer();
      cleanupSignal();
      const expired = state === "expired";
      state = "exited";
      reject(expired ? startFailure : new Error(`${name}: the relay exited with code ${code} during startup\n${tail(err || out)}`));
    });
  });
}

function waitForStandInReady(standIn, pattern, label, timeoutMs = 10000, signal = null) {
  signal = signal ?? currentSignalStore.getStore() ?? null;
  // Keep a passive error listener attached through caller cleanup so a late async spawn error
  // (e.g. ENOENT) after abort/timeout cannot crash Node before finally/killChild runs.
  standIn.on("error", () => {});
  return new Promise((resolve, reject) => {
    if (signal && signal.aborted) {
      reject(Object.assign(new Error(`${label}: cancelled before stand-in ready`), { name: "AbortError" }));
      return;
    }
    let seen = "";
    let done = false;
    const deadline = performance.now() + timeoutMs;
    const cleanup = () => {
      clearTimeout(timer);
      if (signal) signal.removeEventListener("abort", onAbort);
      standIn.stdout.off("data", onData);
      standIn.off("error", onError);
      standIn.off("exit", onExit);
    };
    const settle = (fn, val) => {
      if (done) return;
      done = true;
      cleanup();
      fn(val);
    };
    const onAbort = () => settle(reject, Object.assign(new Error(`${label}: cancelled while waiting for stand-in`), { name: "AbortError" }));
    const onError = (e) => settle(reject, e);
    const onExit = (code) => settle(reject, new Error(`${label}: the stand-in exited with code ${code} during startup\n${tail(seen)}`));
    const onData = (d) => {
      seen += d.toString();
      const m = seen.match(pattern);
      if (m) {
        if (performance.now() >= deadline) {
          settle(reject, new Error(`${label}: the stand-in did not start within ${timeoutMs / 1000} s`));
        } else {
          settle(resolve, m);
        }
      }
    };
    const timer = setTimeout(() => settle(reject, new Error(`${label}: the stand-in did not start within ${timeoutMs / 1000} s`)), timeoutMs);
    if (signal) signal.addEventListener("abort", onAbort, { once: true });
    standIn.on("error", onError);
    standIn.stdout.on("data", onData);
    standIn.once("exit", onExit);
  });
}

// The check (and the stand-in it spawns) run in their own process group, so a hang is killed
// whole: process.kill(-pid, SIGKILL) takes the stand-in with the check. The harness never
// relies on the check's own cleanup.
const DRIVER_DRAIN_MS = 5000;
const CHECK_CLOSE_DRAIN_MS = 5000;
const CHECK_CLOSE_ON_KILL_ERR_MS = 500;
function spawnCheckerGroup(exe, args, env) {
  const options = { env: { ...process.env, RELAY_CHECK_PROFILE: "fast", ...env }, detached: true };
  // The POSIX group/pipe handshake uses sh. Keep direct launch on Windows.
  if (process.platform === "win32") return spawn(process.execPath, [exe, ...args], { ...options, stdio: ["ignore", "pipe", "pipe"] });
  // The group leader reaps both children on success. Its guard owns the control
  // socket while the checker runs, so losing the leader or caller still stops the
  // group. Both signal their own group; neither needs a saved numeric group id.
  const start = `
    trap 'kill -KILL 0' TERM
    ( IFS= read -r ack <&3 && [ "$ack" = drained ] || kill -KILL 0 ) </dev/null >/dev/null 2>&1 &
    guard=$!
    "$@" </dev/null 3>&- &
    # A lost caller makes status writes fail; the leader must still signal the group.
    trap '' PIPE
    wait "$!"
    status=$?
    if [ "$status" -ge 128 ]; then kill -KILL 0; fi
    printf '.' >&3 || kill -KILL 0
    exec 1>&- 2>&-
    wait "$guard" || kill -KILL 0
    printf '%s\\n' "$status" >&3 || kill -KILL 0
    kill -KILL 0
  `;
  const child = spawn("/bin/sh", ["-c", start, "relay-check-group", process.execPath, exe, ...args], {
    ...options,
    stdio: ["ignore", "pipe", "pipe", "pipe"],
  });
  const control = child.stdio[3];
  let report = "";
  let acknowledged = false;
  let stopped = false;
  child._stopCheckerGroup = () => {
    if (stopped) return;
    stopped = true;
    // Full close also delivers EOF when the workstation forbids socket half-close.
    control.destroy();
    child.kill("SIGTERM");
  };
  // The leader publishes the real status only after its two waits and our output
  // acknowledgement. Its final group signal also stops descendants with closed stdio.
  child._acknowledgedChecker = () => acknowledged;
  child._completedCheckerStatus = () => {
    const status = /^\.(\d+)\n$/.exec(report);
    return acknowledged && !stopped && status ? Number(status[1]) : null;
  };
  const afterOutput = () => {
    if (report !== "." || !child.stdout.readableEnded || !child.stderr.readableEnded || acknowledged || stopped) return;
    acknowledged = true;
    control.write("drained\n", (error) => {
      if (error) { child._groupKillError = error; child._stopCheckerGroup(); }
    });
  };
  control.on("data", (data) => { report += data.toString(); afterOutput(); });
  child.stdout.once("end", afterOutput);
  child.stderr.once("end", afterOutput);
  child.once("exit", (_code, signal) => { if (signal && !acknowledged) child._stopCheckerGroup(); });
  control.on("error", (error) => { child._groupKillError = error; child._stopCheckerGroup(); });
  control.once("end", () => {
    control.destroy();
    if (!acknowledged && !stopped) {
      child._groupKillError = new Error("checker group control lost before cleanup");
      child._stopCheckerGroup();
    }
  });
  return child;
}
function runCheck({ args = [], env = {}, exe = CHECK, during, timeoutMs = 30000, signal = null, lease = null, drainResponse = false }) {
  signal = signal ?? currentSignalStore.getStore() ?? null;
  return trackWork(new Promise((resolve, reject) => {
    if (suiteTearingDown) {
      reject(Object.assign(new Error("the check was refused after suite teardown started"), { name: "AbortError" }));
      return;
    }
    if (signal && signal.aborted) {
      reject(Object.assign(new Error("the check was cancelled before start"), { name: "AbortError" }));
      return;
    }
    const child = spawnCheckerGroup(exe, args, env);
    child._isDetachedChecker = true;
    if (lease) {
      for (const l of (Array.isArray(lease) ? lease : [lease])) l.children.push(child);
    }
    const deadline = performance.now() + timeoutMs;
    const ac = new AbortController();
    let out = "";
    let err = "";
    let driverError = null;
    let driverCompleted = !during;
    let settled = false;
    let childExited = false;
    let childClosed = false;
    let groupKilledBeforeExit = false;
    let killError = null;
    let driverPromise = Promise.resolve();
    const childDone = new Promise((res) => {
      child.once("close", res);
      child.on("error", () => { if (child.pid == null) res(); });
    });
    const killGroup = () => {
      if (child._stopCheckerGroup) {
        child._stopCheckerGroup();
        groupKilledBeforeExit = true;
        return;
      }
      // Never signal a retired/reaped process group after the child has already exited/closed.
      if (childExited || childClosed) return;
      if (child.pid) {
        try {
          process.kill(-child.pid, "SIGKILL");
          groupKilledBeforeExit = true;
        } catch (e) {
          if (e && e.code !== "ESRCH") {
            if (!killError) killError = e;
            child._groupKillError = killError;
            try { child.kill("SIGKILL"); } catch { /* captured in killError */ }
          } else {
            groupKilledBeforeExit = true;
          }
        }
      }
    };
    const cleanupParentSignal = () => {
      if (signal) signal.removeEventListener("abort", onParentAbort);
    };
    const finish = (fn, value, { normalClose = false, terminate = false } = {}) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      cleanupParentSignal();
      if (terminate) killGroup();
      // Most drivers must have applied their complete stimulus at checker close. D6's
      // checker reports the exact record it observed while the driver drains the response.
      const drainingResponse = normalClose && drainResponse;
      if (normalClose && during && !drainingResponse && !driverCompleted && !driverError) {
        driverError = new Error("during() driver did not complete before the check exited");
      }
      if (!drainingResponse) ac.abort();
      let closeTimedOut = false;
      let closeTimer = null;
      const closeBoundMs = killError ? CHECK_CLOSE_ON_KILL_ERR_MS : CHECK_CLOSE_DRAIN_MS;
      const waitChild = childClosed
        ? Promise.resolve()
        : Promise.race([
          childDone,
          new Promise((res) => {
            closeTimer = setTimeout(() => {
              closeTimedOut = true;
              res();
            }, closeBoundMs);
          }),
        ]);
      const finalize = () => {
        clearTimeout(closeTimer);
        if (killError || (closeTimedOut && !childClosed)) {
          const reason = killError
            ? `checker group kill failed (${killError.code || killError.message})`
            : `checker did not close within ${closeBoundMs} ms after termination`;
          if (!child._groupKillError) child._groupKillError = new Error(reason);
          if (fn === reject && value instanceof Error) {
            value.message = `${value.message} (${reason})`;
          }
        }
        fn(value);
      };
      if (!during) {
        if (childClosed) {
          finalize();
        } else {
          waitChild.finally(finalize);
        }
        return;
      }
      let drainTimedOut = false;
      let drainTimer = null;
      const drainTimeout = new Promise((res) => {
        drainTimer = setTimeout(() => {
          drainTimedOut = true;
          ac.abort();
          res();
        }, DRIVER_DRAIN_MS);
      });
      Promise.all([waitChild, Promise.race([driverPromise, drainTimeout])]).finally(() => {
        clearTimeout(drainTimer);
        if (drainTimedOut) {
          const timeoutErr = new Error(`during() driver did not settle within ${DRIVER_DRAIN_MS} ms after the check ended`);
          if (!driverError) driverError = timeoutErr;
          // Retain the slot lease while an undrained driver is still active in the background.
          if (!child._groupKillError) child._groupKillError = timeoutErr;
        }
        finalize();
      });
    };
    const onParentAbort = () => {
      finish(reject, Object.assign(new Error("the check was cancelled (group-killed)"), { name: "AbortError" }), { terminate: true });
    };
    if (signal) signal.addEventListener("abort", onParentAbort, { once: true });
    const timer = setTimeout(() => {
      finish(reject, new Error(`the check did not finish within ${timeoutMs} ms (group-killed; its output so far:\n${tail(out + err)})`), { terminate: true });
    }, timeoutMs);
    child.stdout.on("data", (d) => { out += d.toString(); });
    child.stderr.on("data", (d) => { err += d.toString(); });
    child.on("error", (spawnErr) => {
      if (settled || childClosed) return;
      if (child.pid == null) finish(reject, spawnErr);
    });
    // resolve on 'close', not 'exit': the check prints its whole report in one burst just
    // before process.exit, and 'exit' can fire while that burst is still in the pipe — a
    // race that once ate an entire green round's output under the matrix's pool(6) load.
    child.once("exit", (_code, exitSig) => {
      childExited = true;
      if (exitSig != null && !groupKilledBeforeExit && !child._acknowledgedChecker?.() && !child._groupKillError) {
        child._groupKillError = new Error(`checker terminated by signal ${exitSig} without process-group termination`);
      }
    });
    child.once("close", (code, closeSig) => {
      childExited = true;
      childClosed = true;
      const payloadStatus = closeSig === "SIGKILL" ? child._completedCheckerStatus?.() : null;
      if (payloadStatus != null) code = payloadStatus;
      else if (closeSig != null && !groupKilledBeforeExit) {
        const sigErr = child._groupKillError || new Error(`checker terminated by signal ${closeSig} without process-group termination`);
        child._groupKillError = sigErr;
        finish(reject, sigErr, { terminate: false });
        return;
      }
      if (child._completedCheckerStatus && child.pid && closeSig === null) {
        child._groupKillError ??= new Error(`checker group cleanup exited ${code} without its terminal signal`);
      }
      if (child._groupKillError) {
        finish(reject, child._groupKillError);
        return;
      }
      if (!settled && performance.now() >= deadline) {
        finish(
          reject,
          new Error(`the check did not finish within ${timeoutMs} ms (closed past deadline; its output so far:\n${tail(out + err)})`),
          { terminate: false },
        );
        return;
      }
      finish(resolve, { code, out, err, get driverError() { return driverError; } }, { normalClose: true });
    });
    if (during) {
      driverPromise = trackWork(
        Promise.resolve()
          .then(() => during(child, { signal: ac.signal }))
          .then(() => {
            if (!childExited && !childClosed && !ac.signal.aborted) driverCompleted = true;
          })
          .catch((e) => {
            if (ac.signal.aborted && isAbortError(e)) return;
            if (!driverError) driverError = e;
            if (!settled && !childExited && !childClosed) {
              killGroup();
              if (killError) finish(reject, e);
            }
          }),
      );
    }
  }));
}

function fastEnv(relayPort, standInPort, over = {}) {
  return {
    PORT: String(relayPort),
    DP_BASE_URL: `http://127.0.0.1:${standInPort}`,
    DASHBOARD_KEY: "relay-check-fake-key",
    RELAY_SIGN_IN: "header",
    RELAY_ALLOWED_DASHBOARDS: "*",
    RELAY_CLIENT_FILES: "on",
    RELAY_CONNECT_MS: "100",
    RELAY_HEADERS_MS: "300",
    RELAY_ANSWER_MS: "300",
    RELAY_SILENCE_MS: "300",
    ...over,
  };
}

// A round: one slot, its relay and the check, the slot handed back through withSlots whatever happens.
async function round(name, options) {
  const effectiveSignal = options?.signal ?? currentSignalStore.getStore() ?? null;
  return trackWork(withSlots(1, (lease) => roundOn(lease, name, effectiveSignal && !options?.signal ? { ...options, signal: effectiveSignal } : options), { signal: effectiveSignal }));
}

// A round that also needs one pending/fixture port on the disjoint EXTRA_PORT_BASE band of the same lease.
async function roundWithExtraPort(name, buildOptions, { signal = null } = {}) {
  const effectiveSignal = signal ?? currentSignalStore.getStore() ?? null;
  return trackWork(withSlots(1, async (lease) => {
    const extraPort = EXTRA_PORT_BASE + lease.seq;
    lease.ports.push(extraPort);
    await assertPortFree(extraPort, "pending fixture");
    const opts = buildOptions(extraPort);
    return roundOn(lease, name, effectiveSignal && !opts.signal ? { ...opts, signal: effectiveSignal } : opts);
  }, { signal: effectiveSignal }));
}

async function roundOn(lease, name, { source = PROXY_REF, relayEnv = {}, fast = true, args = [], exe = CHECK, during, timeoutMs = timedFence(30000), checkEnv = {}, omitLog = false, signIn = true, signal = null, verify }) {
  signal = signal ?? currentSignalStore.getStore() ?? null;
  if (signal && signal.aborted) {
    throw Object.assign(new Error(`${name}: cancelled before round start`), { name: "AbortError" });
  }
  const relayPort = RELAY_PORT_BASE + lease.seq;
  const standInPort = STANDIN_PORT_BASE + lease.seq;
  lease.ports.push(relayPort, standInPort);
  const ownArgs = typeof args === "function" ? args(relayPort, standInPort) : args;
  const log = path.join(TMP, `${slug(name)}-relay.log`);
  try { fs.unlinkSync(log); } catch { /* fresh */ }
  await assertPortFree(relayPort, "relay");
  await assertPortFree(standInPort, "stand-in");
  const base = fastEnv(relayPort, standInPort, {});
  if (!fast) {
    // production timers: the relay falls back to its built-in 60 s deadlines
    for (const k of ["RELAY_CONNECT_MS", "RELAY_HEADERS_MS", "RELAY_ANSWER_MS", "RELAY_SILENCE_MS"]) delete base[k];
  }
  // relayEnv may need the round's own ports (the TLS round points the relay at an https
  // stand-in), so it may be a function of them; args may too (the probe rounds point
  // --expect-pending-connect at the round's own relay port).
  const extra = typeof relayEnv === "function" ? relayEnv(relayPort, standInPort) : relayEnv;
  const relay = await spawnRelay(source, { ...base, ...extra }, log, name, 15000, signal, lease);
  const r = await runCheck({
    // omitLog: the round-7 no-log counterexample withholds --log from the CHECK (the relay
    // still writes its own log via spawnRelay — only the check's independent account of the
    // dial's correlation is gone). Every honest round keeps --log, so the correlation scan
    // stays non-empty and the no-log refusal never fires for them.
    // signIn: false withholds the sign-in option from the CHECK (#1124 E-3: the early stop when
    // the relay answers 401 and the tool was told no way to sign in); every other round signs in.
    args: ["--relay", `http://127.0.0.1:${relayPort}`, "--stand-in-port", String(standInPort), ...(signIn ? ["--sign-in-header", "X-Example-User: person-1"] : []), ...(omitLog ? [] : ["--log", log]), ...ownArgs],
    env: checkEnv,
    exe,
    during,
    timeoutMs,
    signal,
    lease,
  });
  if (r.driverError) {
    assert.fail(`${name}: the during() driver failed: ${r.driverError.message}\n---- check output (tail) ----\n${tail(r.out + r.err)}`);
  }
  // Every check run leaves its full terminal output on disk: a round that fails mid-iteration
  // can be diagnosed from the kept TMP directory without re-running anything.
  try {
    fs.writeFileSync(
      path.join(TMP, `${slug(name)}-check.out`),
      `EXIT ${r.code}\n--- stdout ---\n${r.out}\n--- stderr ---\n${r.err}\n`,
    );
  } catch { /* diagnostics only */ }
  const combined = r.out + (r.err ? "\n" + r.err : "");
  try {
    await verify(r.code, combined, { relayPort, standInPort, stdout: r.out, relayOut: relay.out(), log });
  } catch (e) {
    keepTmp = true;
    // #1195: pool() keeps a failure's first 10 lines, and the tail below can lose the verdict that failed; so the
    // lines that did not pass lead, on the first line.
    const notPassing = combined.split("\n").filter((l) => /^\s*(FAIL|UNVERIFIED) /.test(l)).slice(0, 8).map((l) => l.trim().slice(0, 600));
    // #1320: a --json round prints no such line, and the tail can cut its report anywhere; so the total-answer
    // verdict leads too, read from whichever report the round printed, or its absence is said.
    const total = r10TotalVerdict(r.out);
    const totalShown = total ? `${total.status} ${total.text.slice(0, 600)}` : "no verdict in this round's output";
    assert.fail(`${name}: exit ${r.code}; R10.non-stream-total: ${totalShown}; not passing: ${notPassing.length ? notPassing.join(" ; ") : "none"}\n${e.message}\n---- check output (tail) ----\n${tail(combined)}\n---- relay log: ${log}`);
  }
}

// The verdict of R10.non-stream-total in one check's stdout: from its human line, else from its --json report.
// Null when the output holds neither. It runs while a failure is being reported, so it never throws.
function r10TotalVerdict(stdout) {
  const line = stdout.match(/^ *(PASS|FAIL|UNVERIFIED|SKIP|MANUAL) R10\.non-stream-total (.*)$/m);
  if (line) return { status: line[1], text: line[2] };
  let report;
  try { report = JSON.parse(stdout); } catch { return null; }
  const rules = Array.isArray(report?.rules) ? report.rules : [];
  const sub = rules
    .flatMap((rule) => (Array.isArray(rule?.subchecks) ? rule.subchecks : []))
    .find((s) => s?.id === "R10.non-stream-total");
  return sub ? { status: String(sub.status), text: String(sub.text) } : null;
}

// The observation directories: exactly the manifest --print-setup writes, so every claim the
// self-test makes is a claim a person's instrumented run could make too. Each directory is
// claimed once — rounds that need their own claim pass their own name.
const OBS_SCHEDULE_ALL = [{ case: "R18.retained" }, { case: "R18.release" }, { case: "S5.pause-resume" }];
const OBS_SCHEDULE_R18 = [{ case: "R18.retained" }, { case: "R18.release" }];
function makeObsDir(name, { build = BUILD, status = "new", schedule = OBS_SCHEDULE_ALL } = {}) {
  const dir = path.join(TMP, `obs-${slug(name)}`);
  fs.mkdirSync(dir, { recursive: true });
  const runId = crypto.randomUUID();
  fs.writeFileSync(
    path.join(dir, "manifest.json"),
    JSON.stringify({ schema_version: 1, run_id: runId, expected_build: build, created_at: new Date().toISOString(), status, schedule }, null, 2) + "\n",
  );
  return { dir, runId };
}
const obsEnv = (dir, runId, build = BUILD) => ({ RELAY_OBSERVATIONS: dir, RELAY_RUN_ID: runId, RELAY_OBSERVATIONS_BUILD: build });

function parseJson(text, name) {
  const i = text.indexOf("{");
  assert.ok(i >= 0, `${name}: no JSON object in the check's stdout`);
  return JSON.parse(text.slice(i));
}

// Drain an http/https request and reject on request/response errors, premature closure, or abort.
function sendHttpRequest(mod, options, body, pickResult = () => undefined) {
  return new Promise((resolve, reject) => {
    const signal = options.signal ?? currentSignalStore.getStore() ?? null;
    const reqOpts = signal && !options.signal ? { ...options, signal } : options;
    let settled = false;
    let activeRes = null;
    const finish = (fn, value) => {
      if (settled) return;
      settled = true;
      signal?.removeEventListener("abort", onAbort);
      fn(value);
    };
    const onAbort = () => {
      const err = signal.reason instanceof Error ? signal.reason : new Error("request aborted");
      req.destroy(err);
      activeRes?.destroy(err);
      finish(reject, err);
    };
    if (signal?.aborted) {
      const err = signal.reason instanceof Error ? signal.reason : new Error("request aborted");
      reject(err);
      return;
    }
    const req = mod.request(reqOpts, (res) => {
      activeRes = res;
      res.on("error", (err) => finish(reject, err));
      res.once("aborted", () => finish(reject, new Error("response aborted prematurely")));
      res.once("close", () => {
        if (!res.complete) finish(reject, new Error("response closed prematurely"));
      });
      res.once("end", () => {
        if (!res.complete) finish(reject, new Error("response ended prematurely"));
        else finish(resolve, pickResult(res));
      });
      res.resume();
    });
    req.on("error", (err) => finish(reject, err));
    req.once("close", () => {
      if (!activeRes && !settled) finish(reject, new Error("request closed before response"));
    });
    signal?.addEventListener("abort", onAbort, { once: true });
    req.end(body);
  });
}

async function pool(rounds, width, { signal = null } = {}) {
  const effectiveSignal = signal ?? currentSignalStore.getStore() ?? null;
  const failures = [];
  let next = 0;
  let executed = 0;
  const lanes = Array.from({ length: Math.min(width, rounds.length) }, async () => {
    while (next < rounds.length && !(effectiveSignal && effectiveSignal.aborted)) {
      const i = next++;
      executed++;
      try {
        await currentSignalStore.run(effectiveSignal, () => rounds[i]({ signal: effectiveSignal }));
      } catch (e) {
        failures.push(`${i + 1}. ${String(e && e.message ? e.message : e).split("\n").slice(0, 10).join(" | ")}`);
        keepTmp = true;
      }
    }
  });
  await trackWork(Promise.all(lanes));
  if (effectiveSignal && effectiveSignal.aborted) {
    assert.fail(`pool cancelled after ${executed} of ${rounds.length} rounds`);
  }
  assert.equal(executed, rounds.length, `pool executed ${executed} of ${rounds.length} scheduled rounds`);
  if (failures.length) {
    assert.fail(`${failures.length} of ${rounds.length} rounds failed:\n  ${failures.join("\n  ")}`);
  }
}

// node:test takes the hook's FUNCTION first: a hook given a name in that place is accepted and
// never runs (Node v24.21.0), which is how no run removed its scratch directory before #1150.
after(() => {
  // the rounds' slot releases, on one stderr line, only when asked for
  if (!process.env.RELAY_CHECK_SLOT_STATS) return;
  console.error(
    `dashboard-relay-check self-test: slot releases ${slotStats.releases}, waited for a port ${slotStats.waited}, `
      + `longest wait ${slotStats.longestMs} ms (one probe every ${SLOT_RELEASE_PROBE_MS} ms)`,
  );
});

after(async () => {
  suiteTearingDown = true;
  // Drain any in-flight cancelled work before deciding whether to remove TMP.
  while (activeWork.size > 0) {
    await Promise.allSettled([...activeWork]);
  }
  // remove the scratch directory
  if (keepTmp) {
    console.error(`dashboard-relay-check self-test: keeping the scratch directory for diagnosis: ${TMP}`);
    return;
  }
  fs.rmSync(TMP, { recursive: true, force: true });
});

// ------------------------------------------------------------------------------------------------ the slot lease's own guards (#1150)

// A guard test of the slot lease. Its ports come from the lease like a round's, so it never meets a round; its releases are
// kept out of the rounds' statistics.
function slotGuard(title, options, fn) {
  return test(`slot lease: ${title}`, options, (t) => trackWork((async () => {
    slotGuardRunning = true;
    try {
      await fn(t);
    } finally {
      slotGuardRunning = false;
    }
  })()));
}

// A child that holds one port; resolves once it listens.
function startListener(port, signal = null, lease = null) {
  signal = signal ?? currentSignalStore.getStore() ?? null;
  return trackWork(new Promise((resolve, reject) => {
    if (suiteTearingDown || (signal && signal.aborted)) {
      reject(Object.assign(new Error(`listener on port ${port}: cancelled before start`), { name: "AbortError" }));
      return;
    }
    const src = `require("node:net").createServer().listen(${port}, "127.0.0.1", () => console.log("listening"))`;
    const child = spawn(process.execPath, ["-e", src], { stdio: ["ignore", "pipe", "inherit"] });
    // Register with the caller's lease BEFORE waiting for readiness so cancellation + EPERM
    // during startup never lets releaseSlot free the slot while the listener is still alive.
    if (lease) lease.children.push(child);
    let done = false;
    const cleanup = () => {
      if (signal) signal.removeEventListener("abort", onAbort);
      child.stdout.off("data", onData);
      child.off("error", onError);
      child.off("exit", onExit);
    };
    const settle = (fn, val) => {
      if (done) return;
      done = true;
      cleanup();
      fn(val);
    };
    const onData = () => settle(resolve, child);
    const onError = (e) => settle(reject, e);
    const onExit = (code) => settle(reject, new Error(`the listener on port ${port} exited with code ${code} before it listened`));
    const onAbort = () => {
      if (done) return;
      done = true;
      // Keep an error listener attached while draining so a late async spawn error (e.g. ENOENT)
      // cannot become an unhandled 'error' event before killChild settles.
      child.on("error", () => {});
      cleanup();
      killChild(child).then(
        () => reject(Object.assign(new Error(`listener on port ${port}: cancelled during startup`), { name: "AbortError" })),
        (err) => reject(err),
      );
    };
    if (signal) signal.addEventListener("abort", onAbort, { once: true });
    child.stdout.once("data", onData);
    child.once("error", onError);
    child.once("exit", onExit);
  }));
}
const childAlive = (child) => child.exitCode === null && child.signalCode === null;
const pidAlive = (pid) => {
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
};
const holdPort = (server, port) => new Promise((resolve, reject) => {
  server.once("error", reject);
  server.listen(port, "127.0.0.1", resolve);
});
const closeServer = (server) => new Promise((resolve) => (server.listening ? server.close(() => resolve()) : resolve()));

// What is true at the moment a slot leaves slotsHeld, sampled INSIDE the removal: by the time the release has returned, an
// early removal has been repaired by the kill that followed it, so a look afterwards proves nothing. For the length of `act`
// this guard's own function stands in for slotsHeld.delete on that one Set; it samples, then removes.
async function atRemoval(sample, act) {
  const seen = [];
  slotsHeld.delete = function (seq) {
    seen.push({ seq, ...sample(seq) });
    return Set.prototype.delete.call(this, seq);
  };
  try {
    await act();
  } finally {
    delete slotsHeld.delete;
  }
  return seen;
}

async function waitPortFree(port, ms = 5000) {
  const end = Date.now() + ms;
  while (!(await portFree(port))) {
    if (Date.now() > end) throw new Error(`port ${port} is still taken ${ms} ms after its guard test ended`);
    await delay(20);
  }
}

// Holds this file's own event loop, synchronously, until `ready()` is true and at least `minMs` have passed, for at most
// `capMs` (checked on every turn: no test timeout can interrupt a held loop). Whatever fell due meanwhile - a timer, bytes on
// a pipe - is then delivered in the loop's own order.
function holdLoopUntil(ready, minMs, capMs = 10000) {
  const cell = new Int32Array(new SharedArrayBuffer(4));
  const t0 = Date.now();
  for (;;) {
    const elapsed = Date.now() - t0;
    if (elapsed >= minMs && ready()) return true;
    if (elapsed >= capMs) return false;
    Atomics.wait(cell, 0, 0, 10);
  }
}

slotGuard("a slot is handed back only after its child is gone and its port can be bound", { timeout: 120000 }, async (t) => {
  for (let i = 0; i < 50; i++) {
    if (suiteTearingDown || t.signal?.aborted) {
      throw Object.assign(new Error(`iteration ${i}: cancelled`), { name: "AbortError" });
    }
    const seq = acquireSeq();
    const port = RELAY_PORT_BASE + seq;
    const spawned = { children: [] };
    let child;
    try {
      await assertPortFree(port, "relay (slot guard)");
      child = await startListener(port, t.signal, spawned);
      const seen = await atRemoval(
        () => ({ alive: childAlive(child), free: portFree(port) }),
        () => releaseSlot(seq, { children: [child], ports: [port] }),
      );
      assert.equal(seen.length, 1, `iteration ${i}: the release must take the slot out of the lease set exactly once`);
      assert.equal(seen[0].alive, false, `iteration ${i}: slot ${seq} was handed back while its child was still alive`);
      assert.equal(await seen[0].free, true, `iteration ${i}: slot ${seq} was handed back while port ${port} was still bound`);
    } finally {
      for (const c of spawned.children) await killChild(c); // a red guard must END: a child left alive keeps this file's process from exiting
    }
  }
});

slotGuard("a holder that outlives its child keeps the slot until its port can be bound", { timeout: 30000 }, async (t) => {
  const seq = acquireSeq();
  const port = STANDIN_PORT_BASE + seq;
  await assertPortFree(port, "stand-in (slot guard)");
  // the child starts a grandchild that listens on the port and stays 300 ms after the child is gone (its stdin ends with it)
  const grandchild = `require("node:net").createServer().listen(${port}, "127.0.0.1", () => console.log("listening")); `
    + `process.stdin.on("end", () => setTimeout(() => process.exit(0), 300)); process.stdin.resume();`;
  const parent = `const g = require("node:child_process").spawn(process.execPath, ["-e", ${JSON.stringify(grandchild)}], `
    + `{ stdio: ["pipe", "pipe", "inherit"] }); g.stdout.once("data", () => console.log("the grandchild listens")); setInterval(() => {}, 1000);`;
  const child = spawn(process.execPath, ["-e", parent], { stdio: ["ignore", "pipe", "inherit"] });
  try {
    await waitForStandInReady(child, /the grandchild listens\r?\n/, "grandchild slot guard", 10000, t.signal);
    assert.equal(await portFree(port), false, "readiness: the grandchild must hold the port before the release starts");
    const seen = await atRemoval(() => ({ free: portFree(port) }), () => releaseSlot(seq, { children: [child], ports: [port] }));
    assert.equal(seen.length, 1, "the release must take the slot out of the lease set exactly once");
    assert.equal(await seen[0].free, true, `slot ${seq} was handed back while port ${port} was still bound by a process that outlived the child`);
  } finally {
    await killChild(child);
    await waitPortFree(port);
    if (slotsHeld.has(seq)) await releaseSlot(seq, { children: [child], ports: [port] });
  }
});

slotGuard("a port that never frees keeps its slot leased, and the release gives up at its bound", { timeout: 30000 }, async () => {
  const seq = acquireSeq();
  const port = RELAY_PORT_BASE + seq;
  const holder = net.createServer();
  await holdPort(holder, port);
  let watchdog;
  try {
    const gaveUpLate = new Promise((_, reject) => {
      watchdog = setTimeout(() => reject(new Error("the release did not give up within 5 s of a 300 ms bound")), 5000);
    });
    await assert.rejects(Promise.race([releaseSlot(seq, { ports: [port], waitMs: 300 }), gaveUpLate]), (e) => {
      assert.match(e.message, new RegExp(`^port ${port} could not be bound \\d+ ms after its holder was stopped - slot ${seq} stays leased$`));
      return true;
    });
    assert.ok(slotsHeld.has(seq), `slot ${seq}'s port is known to be taken: the slot must stay leased`);
  } finally {
    clearTimeout(watchdog);
    await closeServer(holder);
    await releaseSlot(seq, { ports: [port] }); // the same release, once the port is free; never a removal of this test's own
  }
  assert.ok(!slotsHeld.has(seq), "once its port can be bound the slot is handed back through the same release");
});

slotGuard("a relay that does not become ready is stopped before its start fails", { timeout: 60000 }, async () => {
  // Two relays, each started with a 300 ms deadline that the guard lets pass while it holds its own event loop, so neither case
  // depends on how fast a child starts:
  //   silent - writes its pid, never says it listens, and would bind its port 600 ms after its start;
  //   late   - binds, says it listens and only then writes its pid: its readiness is on the pipe before the deadline is delivered.
  const fixtures = {
    silent: `import fs from "node:fs"; import net from "node:net";
fs.writeFileSync(process.env.SLOT_GUARD_PID_FILE, String(process.pid));
setTimeout(() => net.createServer().listen(Number(process.env.SLOT_GUARD_PORT), "127.0.0.1"), 600);
setTimeout(() => process.exit(0), 8000);
`,
    late: `import fs from "node:fs"; import net from "node:net";
net.createServer().listen(Number(process.env.SLOT_GUARD_PORT), "127.0.0.1", () => {
  fs.writeSync(1, "listening on " + process.env.SLOT_GUARD_PORT + "\\n");
  fs.writeFileSync(process.env.SLOT_GUARD_PID_FILE, String(process.pid));
});
setTimeout(() => process.exit(0), 8000);
`,
  };
  for (const kind of ["silent", "late"]) {
    const source = path.join(TMP, `slot-guard-${kind}-relay.mjs`);
    const pidFile = path.join(TMP, `slot-guard-${kind}-relay.pid`);
    fs.writeFileSync(source, fixtures[kind]);
    const readPid = () => {
      try {
        return Number(fs.readFileSync(pidFile, "utf8")) || 0;
      } catch {
        return 0;
      }
    };
    let port;
    let held = null;
    let seen = [];
    try {
      seen = await atRemoval(
        () => ({ alive: readPid() ? pidAlive(readPid()) : "no pid" }),
        () => assert.rejects(
          withSlots(1, async (lease) => {
            port = RELAY_PORT_BASE + lease.seq;
            lease.ports.push(port);
            await assertPortFree(port, "relay (slot guard)");
            // start from the loop's check phase: from there a due timer is delivered before bytes already waiting on a pipe
            // (measured on Node v24.21.0; from a timer's own callback it is the reverse)
            await new Promise((resolve) => setImmediate(resolve));
            const starting = spawnRelay(source, { SLOT_GUARD_PORT: String(port), SLOT_GUARD_PID_FILE: pidFile }, path.join(TMP, `slot-guard-${kind}-relay.log`), "slot guard", 300, null, lease);
            held = holdLoopUntil(() => readPid() > 0, 400);
            await starting;
          }),
          /slot guard: the relay did not start within 0\.3 s/,
          `${kind}: the start's own failure must be the error reported`,
        ),
      );
      assert.equal(held, true, `${kind}: the fixture never wrote its pid - a fixture setup failure, not a finding about the release`);
      assert.equal(seen.length, 1, `${kind}: the block must hand its slot back exactly once`);
      assert.equal(seen[0].alive, false, `${kind}: slot ${seen[0].seq} was handed back while the relay that failed to start was still alive`);
      await delay(700);
      assert.equal(await portFree(port), true, `${kind}: port ${port} was bound after its slot was handed back - the relay that failed to start bound it late`);
    } finally {
      const pid = readPid();
      if (pid && pidAlive(pid)) process.kill(pid, "SIGKILL"); // a red guard must end
      if (port) await waitPortFree(port);
      for (const s of seen) if (slotsHeld.has(s.seq)) await releaseSlot(s.seq, { ports: [port] });
    }
  }
});

slotGuard("every slot of a block is settled, and the block's own failure is the one reported", { timeout: 30000 }, async () => {
  // (a) a second start that fails: the first child is still stopped and both slots come back
  {
    let first;
    let seqs;
    let leaseAChildren = [];
    try {
      await assert.rejects(
        withSlots(2, async (one, two) => {
          seqs = [one.seq, two.seq];
          leaseAChildren = one.children;
          const port = RELAY_PORT_BASE + one.seq;
          one.ports.push(port);
          two.ports.push(RELAY_PORT_BASE + two.seq);
          first = await startListener(port, null, one);
          throw new Error("the second relay did not start");
        }),
        (e) => {
          assert.equal(e.message, "the second relay did not start", "(a) the block's own failure must be the error reported");
          return true;
        },
      );
      assert.equal(childAlive(first), false, "(a) the first child must be stopped when the block fails after it");
      assert.deepEqual(seqs.map((s) => slotsHeld.has(s)), [false, false], "(a) both slots must be handed back");
    } finally {
      for (const c of leaseAChildren) await killChild(c);
    }
  }
  // (b) one slot's port stays taken: the other slot's child still exits and its slot comes back; the first stays leased
  {
    const holder = net.createServer();
    let a;
    let b;
    let portA;
    let childB;
    let leaseBChildren = [];
    try {
      await assert.rejects(
        withSlots(2, async (one, two) => {
          a = one.seq;
          b = two.seq;
          leaseBChildren = two.children;
          portA = RELAY_PORT_BASE + a;
          one.ports.push(portA);
          await holdPort(holder, portA);
          const portB = RELAY_PORT_BASE + b;
          two.ports.push(portB);
          childB = await startListener(portB, null, two);
        }, { waitMs: 300 }),
        (e) => {
          assert.match(e.message, new RegExp(`^port ${portA} could not be bound \\d+ ms after its holder was stopped - slot ${a} stays leased$`));
          return true;
        },
      );
      assert.equal(childAlive(childB), false, "(b) the other slot's child must be stopped");
      assert.equal(slotsHeld.has(b), false, "(b) the other slot must be handed back");
      assert.equal(slotsHeld.has(a), true, "(b) the slot whose port is taken must stay leased");
    } finally {
      await closeServer(holder);
      if (slotsHeld.has(a)) await releaseSlot(a, { ports: [portA] });
      if (slotsHeld.has(b)) await releaseSlot(b, { children: leaseBChildren, ports: [RELAY_PORT_BASE + b] });
      else for (const c of leaseBChildren) await killChild(c);
    }
  }
  // (c) the block fails AND its cleanup fails: the block's failure is reported first, the cleanup's added to it
  {
    const holder = net.createServer();
    let seq;
    let port;
    try {
      await assert.rejects(
        withSlots(1, async (one) => {
          seq = one.seq;
          port = RELAY_PORT_BASE + seq;
          one.ports.push(port);
          await holdPort(holder, port);
          throw new Error("the round failed");
        }, { waitMs: 200 }),
        (e) => {
          assert.match(e.message, /^the round failed\n/, "(c) the block's own failure must come first");
          assert.match(e.message, new RegExp(`port ${port} could not be bound \\d+ ms after its holder was stopped - slot ${seq} stays leased`));
          return true;
        },
      );
      assert.equal(slotsHeld.has(seq), true, "(c) the slot whose port is taken must stay leased");
    } finally {
      await closeServer(holder);
      if (slotsHeld.has(seq)) await releaseSlot(seq, { ports: [port] });
    }
  }
  // (d) a port taken when the block starts and freed within the wait: the block's own failure alone, and the slot comes back
  {
    const holder = net.createServer();
    let seq;
    let port;
    let freed;
    try {
      await assert.rejects(
        withSlots(1, async (one) => {
          seq = one.seq;
          port = RELAY_PORT_BASE + seq;
          one.ports.push(port);
          await holdPort(holder, port);
          freed = delay(150).then(() => closeServer(holder));
          await assertPortFree(port, "relay (slot guard)");
        }, { waitMs: 3000 }),
        (e) => {
          assert.equal(e.message, `port ${port} is still bound - a stale relay (slot guard) from an earlier round?`, "(d) the block's own failure must be reported, and nothing added to it");
          return true;
        },
      );
      assert.equal(slotsHeld.has(seq), false, "(d) the port freed within the wait: the slot must be handed back");
    } finally {
      await freed;
      await closeServer(holder);
      if (slotsHeld.has(seq)) await releaseSlot(seq, { ports: [port] });
    }
  }
  // (e) a block that returns without naming a port for its slot is refused, and its slot comes back all the same
  {
    let seq;
    try {
      await assert.rejects(
        withSlots(1, async (one) => {
          seq = one.seq;
        }),
        (e) => {
          assert.equal(e.message, `slot ${seq} was leased and no port was named for it`, "(e) a lease that named no port must be refused");
          return true;
        },
      );
      assert.equal(slotsHeld.has(seq), false, "(e) the refused slot must be handed back");
    } finally {
      if (slotsHeld.has(seq)) await releaseSlot(seq);
    }
  }
});

slotGuard("no port is taken from a slot that is still leased", { timeout: 30000 }, async () => {
  const seq = acquireSeq();
  try {
    for (let i = 0; i < 2 * PORT_SLOTS; i++) {
      assert.notEqual(nextSeq(), seq, `draw ${i}: slot ${seq} is leased, yet the counter handed it out`);
    }
  } finally {
    await releaseSlot(seq);
  }
});

slotGuard("the lease set and the counter are each touched in one place", {}, async () => {
  const src = fs.readFileSync(fileURLToPath(import.meta.url), "utf8");
  const count = (needle) => src.split(needle).length - 1;
  // each needle is written in two pieces, so this test does not count itself
  assert.equal(count("slotsHeld" + ".delete("), 1, "a slot leaves the lease set in releaseSlot and nowhere else");
  assert.equal(count("slotsHeld" + ".add("), 1, "a slot enters the lease set in acquireSeq and nowhere else");
  assert.equal(count("portSeq" + "++"), 1, "every port number comes from nextSeq");
  assert.equal(count("after" + '("'), 0, "an end-of-run hook is given its function first: a name in that place is accepted and the hook never runs");
});

// ---- round 3 (#1150): a deadline, a budget and an outcome are each decided once, whichever callback or path gets there first ----

// How a promise ended, read by hand: a rejection whose reason is undefined is still a rejection.
const settle = (promise) => promise.then((value) => ({ fulfilled: true, value }), (reason) => ({ fulfilled: false, reason }));

slotGuard("readiness that is delivered after the start deadline starts nothing", { timeout: 30000 }, async () => {
  // The fixture says it listens only AFTER the deadline (its own timer is longer than the deadline and starts later), and the
  // guard starts the relay from a timer's own callback and holds its loop until the fixture has said so: from there the bytes
  // waiting on the pipe are delivered BEFORE the deadline's timer (Node v24.21.0), the order the round 2 guard never produced.
  const START_MS = 150;
  const source = path.join(TMP, "slot-guard-overdue-relay.mjs");
  const pidFile = path.join(TMP, "slot-guard-overdue-relay.pid");
  const stampFile = path.join(TMP, "slot-guard-overdue-relay.stamp");
  fs.writeFileSync(source, `import fs from "node:fs";
fs.writeFileSync(process.env.SLOT_GUARD_PID_FILE, String(process.pid));
setTimeout(() => {
  const at = process.hrtime.bigint(); // read BEFORE the write: the bytes leave after this instant
  fs.writeSync(1, "listening on nothing\\n");
  fs.writeFileSync(process.env.SLOT_GUARD_STAMP_FILE, String(at));
}, Number(process.env.SLOT_GUARD_SAY_AFTER_MS));
setTimeout(() => process.exit(0), 8000);
`);
  const readPid = () => {
    try {
      return Number(fs.readFileSync(pidFile, "utf8")) || 0;
    } catch {
      return 0;
    }
  };
  let port;
  let held = null;
  let armedBy = null;
  let failure = null;
  let seen = [];
  try {
    seen = await atRemoval(
      () => ({ alive: readPid() ? pidAlive(readPid()) : "no pid" }),
      async () => {
        const ended = await settle(withSlots(1, async (lease) => {
          port = RELAY_PORT_BASE + lease.seq;
          lease.ports.push(port);
          await assertPortFree(port, "relay (slot guard)");
          await new Promise((resolve) => setTimeout(resolve, 0)); // the timers phase
          const env = { SLOT_GUARD_PID_FILE: pidFile, SLOT_GUARD_STAMP_FILE: stampFile, SLOT_GUARD_SAY_AFTER_MS: String(START_MS + 100) };
          const starting = spawnRelay(source, env, path.join(TMP, "slot-guard-overdue-relay.log"), "slot guard", START_MS, null, lease);
          armedBy = process.hrtime.bigint(); // the deadline was armed inside the call: it is no later than this + START_MS
          held = holdLoopUntil(() => fs.existsSync(stampFile), START_MS + 100);
          await starting;
        }));
        failure = ended.fulfilled ? null : ended.reason;
      },
    );
    assert.equal(held, true, "the fixture never said it listens - a fixture setup failure, not a finding about the start");
    const saidAt = BigInt(fs.readFileSync(stampFile, "utf8"));
    assert.ok(saidAt > armedBy + BigInt(START_MS) * 1000000n, "premise: the fixture must say it listens AFTER the deadline - it said so before, so this run tested nothing");
    assert.ok(failure, "readiness delivered after the start deadline started the relay");
    assert.match(failure.message, /^slot guard: the relay did not start within 0\.15 s/, "the start's own failure must be the error reported");
    assert.equal(failure.decidedBy, "readiness", "premise: the readiness must be delivered before the deadline's timer - the timer came first, so this run did not test the readiness side");
    assert.equal(seen.length, 1, "the block must hand its slot back exactly once");
    assert.equal(seen[0].alive, false, `slot ${seen[0].seq} was handed back while the relay that failed to start was still alive`);
  } finally {
    const pid = readPid();
    if (pid && pidAlive(pid)) process.kill(pid, "SIGKILL"); // a red guard must end
    for (const s of seen) if (slotsHeld.has(s.seq)) await releaseSlot(s.seq, { ports: [port] });
  }
});

slotGuard("a relay that became ready in time stays started when it says so again after the deadline", { timeout: 30000 }, async () => {
  const START_MS = 800;
  const source = path.join(TMP, "slot-guard-twice-relay.mjs");
  const againFile = path.join(TMP, "slot-guard-twice-relay.again");
  const saidFile = path.join(TMP, "slot-guard-twice-relay.said");
  fs.writeFileSync(source, `import fs from "node:fs";
fs.writeSync(1, "listening on nothing\\n");
const again = setInterval(() => {
  if (!fs.existsSync(process.env.SLOT_GUARD_AGAIN_FILE)) return;
  clearInterval(again);
  fs.writeSync(1, "listening on nothing, said again\\n");
  fs.writeFileSync(process.env.SLOT_GUARD_SAID_FILE, "said");
}, 20);
setTimeout(() => process.exit(0), 8000);
`);
  const until = async (ready, what) => {
    const t0 = performance.now();
    while (!ready()) {
      if (performance.now() - t0 > 5000) assert.fail(`${what} - a fixture setup failure, not a finding about the start`);
      await delay(10);
    }
  };
  await withSlots(1, async (lease) => {
    const port = RELAY_PORT_BASE + lease.seq;
    lease.ports.push(port);
    const t0 = performance.now();
    const relay = await spawnRelay(source, { SLOT_GUARD_AGAIN_FILE: againFile, SLOT_GUARD_SAID_FILE: saidFile }, path.join(TMP, "slot-guard-twice-relay.log"), "slot guard", START_MS, null, lease);
    await delay(Math.max(0, START_MS + 50 - (performance.now() - t0))); // the deadline has passed
    fs.writeFileSync(againFile, "");
    await until(() => fs.existsSync(saidFile), "the fixture never said it listens a second time");
    await until(() => relay.out().includes("said again"), "the second readiness never reached the start's own handler");
    await delay(100); // a kill sent from the handler would have ended the child by now
    assert.equal(childAlive(relay.child), true, "the relay that started in time was stopped when it said it listens again after the deadline");
  });
});

// One release with a probe of the guard's own in front of the real one: it decides WHEN each probe completes and records what
// each found. `t0` is read before the release is called, so the budget began no earlier.
async function releaseOnSchedule(seq, ports, waitMs, before) {
  const probes = [];
  const t0 = performance.now();
  const probe = async (port) => {
    const entered = performance.now() - t0;
    await before(probes.length, port);
    const free = await portFree(port);
    probes.push({ port, entered, at: performance.now() - t0, free });
    return free;
  };
  const ended = await settle(releaseSlot(seq, { ports, waitMs, probe }));
  return { probes, error: ended.fulfilled ? null : ended.reason };
}
const stayedLeased = (port, seq) => new RegExp(`^port ${port} could not be bound \\d+ ms after its holder was stopped - slot ${seq} stays leased$`);

slotGuard("a port seen free only after the budget keeps its slot leased: the retry came late", { timeout: 30000 }, async () => {
  const WAIT_MS = 200;
  const seq = acquireSeq();
  const port = RELAY_PORT_BASE + seq;
  const holder = net.createServer();
  await holdPort(holder, port);
  try {
    // probe 0 finds the port taken, inside the budget; the retry is held back past the budget and the port is freed only then
    const { probes, error } = await releaseOnSchedule(seq, [port], WAIT_MS, async (n) => {
      if (n !== 1) return;
      await delay(WAIT_MS + 50);
      await closeServer(holder);
    });
    assert.equal(probes.length, 2, "premise: two probes");
    assert.ok(probes[0].free === false && probes[0].at < WAIT_MS, "premise: the first probe must find the port taken, inside the budget - the schedule did not hold, not a finding about the release");
    assert.ok(probes[1].free === true && probes[1].at - probes[0].at > WAIT_MS, "premise: the second probe must find the port free, after the budget - the schedule did not hold, not a finding about the release");
    assert.equal(slotsHeld.has(seq), true, `slot ${seq} was handed back although its port was seen free only after the budget`);
    assert.ok(error, "the release must fail");
    assert.match(error.message, stayedLeased(port, seq));
    await releaseSlot(seq, { ports: [port] }); // the same release, later: the port is free now
    assert.equal(slotsHeld.has(seq), false, "a later release through the same function hands the slot back");
  } finally {
    await closeServer(holder);
    if (slotsHeld.has(seq)) await releaseSlot(seq, { ports: [port] });
  }
});

slotGuard("a port seen free only after the budget keeps its slot leased: the first probe came late", { timeout: 30000 }, async () => {
  const WAIT_MS = 200;
  const seq = acquireSeq();
  const port = RELAY_PORT_BASE + seq;
  try {
    await assertPortFree(port, "relay (slot guard)");
    const { probes, error } = await releaseOnSchedule(seq, [port], WAIT_MS, () => delay(WAIT_MS + 50));
    assert.equal(probes.length, 1, "premise: one probe");
    assert.ok(probes[0].free === true && probes[0].at - probes[0].entered > WAIT_MS, "premise: the only probe must complete after the budget - the schedule did not hold, not a finding about the release");
    assert.equal(slotsHeld.has(seq), true, `slot ${seq} was handed back although its first probe completed after the budget`);
    assert.ok(error, "the release must fail");
    assert.match(error.message, stayedLeased(port, seq));
    await releaseSlot(seq, { ports: [port] });
    assert.equal(slotsHeld.has(seq), false, "a later release through the same function hands the slot back");
  } finally {
    if (slotsHeld.has(seq)) await releaseSlot(seq, { ports: [port] });
  }
});

slotGuard("the budget is the lease's, not each port's: a second port seen free after it keeps the slot leased", { timeout: 30000 }, async () => {
  const WAIT_MS = 600;
  const seq = acquireSeq();
  const first = RELAY_PORT_BASE + seq;
  const second = STANDIN_PORT_BASE + seq;
  try {
    await assertPortFree(first, "relay (slot guard)");
    await assertPortFree(second, "stand-in (slot guard)");
    // the first port takes half the budget, the second less than a whole budget of its own: together they are over it
    const { probes, error } = await releaseOnSchedule(seq, [first, second], WAIT_MS, (n) => delay(n === 0 ? 300 : 400));
    assert.equal(probes.length, 2, "premise: two probes");
    assert.ok(probes[0].free === true && probes[0].at < WAIT_MS, "premise: the first port must be seen free inside the budget - the schedule did not hold, not a finding about the release");
    assert.ok(probes[1].free === true && probes[1].at - probes[0].entered > WAIT_MS, "premise: the second port must be seen free after the lease's budget - the schedule did not hold, not a finding about the release");
    assert.ok(probes[1].at - probes[1].entered < WAIT_MS, "premise: the second port's own probe must take less than one budget - the schedule did not hold, not a finding about the release");
    assert.equal(slotsHeld.has(seq), true, `slot ${seq} was handed back although its second port was seen free only after the lease's budget`);
    assert.ok(error, "the release must fail");
    assert.match(error.message, stayedLeased(second, seq));
    await releaseSlot(seq, { ports: [first, second] });
    assert.equal(slotsHeld.has(seq), false, "a later release through the same function hands the slot back");
  } finally {
    if (slotsHeld.has(seq)) await releaseSlot(seq, { ports: [first, second] });
  }
});

// Reasons a body may reject with that are not an Error: the falsy ones, and one that cannot be converted to text.
const ODD_REASONS = [["undefined", undefined], ["null", null], ["false", false], ["0", 0], ["an empty string", ""], ["an object with no prototype", Object.create(null)]];

slotGuard("a body that rejects before it names a port rejects its block with that reason, whatever its value", { timeout: 30000 }, async () => {
  for (const [name, reason] of ODD_REASONS) {
    let seq;
    try {
      const ended = await settle(withSlots(1, async (one) => {
        seq = one.seq;
        throw reason;
      }));
      assert.equal(ended.fulfilled, false, `${name}: a body that rejected must reject its block`);
      assert.ok(Object.is(ended.reason, reason), `${name}: the body's own rejection must be the one reported, not the refusal of a lease that named no port - got ${ended.reason instanceof Error ? ended.reason.message : typeof ended.reason}`);
      assert.equal(slotsHeld.has(seq), false, `${name}: the slot must be handed back`);
    } finally {
      if (slotsHeld.has(seq)) await releaseSlot(seq);
    }
  }
});

slotGuard("a body that rejects after it named its port rejects its block with that reason, whatever its value", { timeout: 30000 }, async () => {
  for (const [name, reason] of ODD_REASONS) {
    let seq;
    let port;
    try {
      const ended = await settle(withSlots(1, async (one) => {
        seq = one.seq;
        port = RELAY_PORT_BASE + seq;
        one.ports.push(port);
        throw reason;
      }));
      assert.equal(ended.fulfilled, false, `${name}: a body that rejected must reject its block - the block was fulfilled`);
      assert.ok(Object.is(ended.reason, reason), `${name}: the body's own rejection must be the one reported, unchanged`);
      assert.equal(slotsHeld.has(seq), false, `${name}: the slot must be handed back`);
    } finally {
      if (slotsHeld.has(seq)) await releaseSlot(seq, { ports: [port] });
    }
  }
});

slotGuard("a body that rejects and a cleanup that fails: the body's reason first, the cleanup's added, whatever the reason is", { timeout: 30000 }, async () => {
  // three reasons the combined report must survive: no value; a value that cannot be converted to text; an Error whose message cannot be written
  const cases = [
    ["undefined", undefined, "undefined"],
    ["an object with no prototype", Object.create(null), "\\[object Object\\]"],
    ["a frozen Error", Object.freeze(new Error("the round failed, frozen")), "the round failed, frozen"],
  ];
  for (const [name, reason, first] of cases) {
    const holder = net.createServer();
    let seq;
    let port;
    try {
      const ended = await settle(withSlots(1, async (one) => {
        seq = one.seq;
        port = RELAY_PORT_BASE + seq;
        one.ports.push(port);
        await holdPort(holder, port);
        throw reason;
      }, { waitMs: 200 }));
      assert.equal(ended.fulfilled, false, `${name}: a body that rejected must reject its block`);
      assert.ok(ended.reason instanceof Error && ended.reason !== reason, `${name}: both failures are reported in one new Error - got ${ended.reason instanceof Error ? ended.reason.message : typeof ended.reason}`);
      assert.match(ended.reason.message, new RegExp(`^${first}\\n\\(and at cleanup: port ${port} could not be bound \\d+ ms after its holder was stopped - slot ${seq} stays leased\\)$`), `${name}: the body's reason must come first, the cleanup's failure after it`);
      assert.ok(Object.hasOwn(ended.reason, "cause") && Object.is(ended.reason.cause, reason), `${name}: the body's reason is kept as the cause`);
      assert.equal(slotsHeld.has(seq), true, `${name}: the slot whose port is taken must stay leased`);
    } finally {
      await closeServer(holder);
      if (slotsHeld.has(seq)) await releaseSlot(seq, { ports: [port] });
    }
  }
});

slotGuard("a lease cannot change how its release probes: the block's release is given children, ports and the wait, nothing else", { timeout: 30000 }, async () => {
  const holder = net.createServer();
  let seq;
  let port;
  try {
    const ended = await settle(withSlots(1, async (one) => {
      seq = one.seq;
      port = RELAY_PORT_BASE + seq;
      one.ports.push(port);
      await holdPort(holder, port);
      one.probe = async () => true; // a stray property on the lease must not reach the release as its probe
    }, { waitMs: 200 }));
    assert.equal(slotsHeld.has(seq), true, `slot ${seq} was handed back on the word of a probe its own lease supplied, while its port was taken`);
    assert.equal(ended.fulfilled, false, "the release must fail: the port is taken");
    assert.match(ended.reason.message, stayedLeased(port, seq));
  } finally {
    await closeServer(holder);
    if (slotsHeld.has(seq)) await releaseSlot(seq, { ports: [port] });
  }
});

// ---- round 4 (#1150): the start is decided once whatever the child does first, and the combined report is one safe text ----
// Every row below runs the ACTUAL function, built again from its own text in a scope where the guard supplies the names it
// reads from this module: the guard decides when each event arrives, holds the clock, and sees every call the function makes.
// Nothing here binds a port or starts a process, and the lease set the rows use is their own.

function rebuildFrom(fns, names) {
  const source = `"use strict";\n${fns.map((fn) => fn.toString()).join("\n")}\nreturn [${fns.map((fn) => fn.name).join(", ")}];`;
  return new Function(...Object.keys(names), source)(...Object.values(names));
}

// What a row says about a value it did not make, without converting it: the oracle never coerces a hostile input.
const isRealError = (value) => {
  try {
    return value instanceof Error;
  } catch {
    return false;
  }
};
const messageOf = (value) => {
  try {
    const own = Object.getOwnPropertyDescriptor(value, "message");
    if (own && typeof own.value === "string") return own.value;
  } catch {
    // not inspectable: read it below
  }
  try {
    const read = Reflect.get(value, "message");
    return typeof read === "string" ? read : "<no string message>";
  } catch {
    return "<unreadable message>";
  }
};
const ownCauseIs = (value, reason) => {
  try {
    return Object.hasOwn(value, "cause") && Object.is(Object.getOwnPropertyDescriptor(value, "cause").value, reason);
  } catch {
    return false;
  }
};

// A table of independent rows. Each row builds its own double; a row that throws or does not end within its bound fails
// alone, and every red row is reported with each of its failed checks, never only the first.
// RELAY_CHECK_SLOT_ROWS=1 prints every row's verdict on stderr, the green ones included.
const SLOT_ROW_BOUND_MS = 5000;
async function slotRows(table, rows) {
  const ledger = [];
  for (const [label, row] of rows) {
    const failed = [];
    const check = (ok, what) => {
      if (!ok) failed.push(what);
    };
    let bound;
    try {
      await Promise.race([
        row(check),
        new Promise((resolve, reject) => {
          bound = setTimeout(() => reject(new Error(`the row did not end within ${SLOT_ROW_BOUND_MS} ms`)), SLOT_ROW_BOUND_MS);
        }),
      ]);
    } catch (e) {
      failed.push(`the row stopped: ${isRealError(e) ? messageOf(e) : "a thrown value that is not an Error"}`);
    } finally {
      clearTimeout(bound);
    }
    ledger.push({ label, failed });
  }
  if (process.env.RELAY_CHECK_SLOT_ROWS) {
    for (const { label, failed } of ledger) {
      console.error(`${table} | ${failed.length ? "RED" : "green"} | ${label}${failed.length ? ` | ${failed.join(" / ")}` : ""}`);
    }
  }
  const red = ledger.filter((entry) => entry.failed.length);
  const report = red.map((entry) => `  ${entry.label}: ${entry.failed.join(" / ")}`).join("\n");
  assert.equal(red.length, 0, `${table}: ${red.length} of ${ledger.length} rows red\n${report}`);
}

// The start, driven by hand. The double's clock starts at 0, so the deadline is at 50; its timer runs only when a row fires
// it, also after it was cleared (a stale timer). Promise is the function's own, with every attempt to settle recorded - also
// one that a settled promise ignores, which its final value cannot show.
const ROW_START_MS = 50;
const ROW_READY = "listening on 127.0.0.1:1\n";
const rowDeadlineText = (err, out) => `fixture: the relay did not start within ${ROW_START_MS / 1000} s\n${err || tail(out)}`;
const rowExitText = (code, err, out) => `fixture: the relay exited with code ${code} during startup\n${tail(err || out)}`;
// Startup work: what only a callback that still decides the start may do. Collecting output is not startup work.
const startupWork = (events) => events.filter((event) => event === "clock" || event.startsWith("kill") || event === "resolve" || event === "reject");
const settleAttempts = (events) => events.filter((event) => event === "resolve" || event === "reject");
const kills = (events) => events.filter((event) => event.startsWith("kill")).length;

async function startupDouble({ spawnThrows = null, onKill = null, logThrows = null } = {}) {
  const { EventEmitter } = await import("node:events");
  const d = { now: 0, events: [], log: [], threw: [], result: null, timer: null };
  const note = (event) => d.events.push(event);
  const child = Object.assign(new EventEmitter(), { stdout: new EventEmitter(), stderr: new EventEmitter() });
  child.kill = (signal) => {
    note(`kill ${signal}`);
    return onKill ? onKill(child) : true;
  };
  class RecordedPromise extends Promise {
    static get [Symbol.species]() {
      return Promise;
    }
    constructor(executor) {
      super((resolve, reject) => {
        try {
          executor(
            (value) => {
              note("resolve");
              resolve(value);
            },
            (reason) => {
              note("reject");
              reject(reason);
            },
          );
        } catch (e) {
          note("executor threw");
          throw e;
        }
      });
    }
  }
  const [spawnRelayCopy] = rebuildFrom([spawnRelay], {
    currentSignalStore: { getStore: () => null },
    spawn: () => {
      note("spawn");
      if (spawnThrows) throw spawnThrows;
      return child;
    },
    performance: {
      now: () => {
        note("clock");
        return d.now;
      },
    },
    setTimeout: (callback, ms) => {
      note(`timer armed ${ms}`);
      d.timer = callback;
      return "the start timer";
    },
    clearTimeout: () => note("timer cleared"),
    fs: {
      appendFileSync: (file, text) => {
        note("log");
        if (logThrows && logThrows(text)) throw new Error("the log cannot be written");
        d.log.push(text);
      },
    },
    tail,
    Promise: RecordedPromise,
  });
  const act = (what, fn) => {
    try {
      fn();
    } catch {
      d.threw.push(what);
    }
  };
  return Object.assign(d, {
    child,
    start: () => spawnRelayCopy("fixture.mjs", {}, "fixture.log", "fixture", ROW_START_MS).then(
      (value) => {
        d.result = { fulfilled: true, value };
      },
      (reason) => {
        d.result = { fulfilled: false, reason };
      },
    ),
    stdout: (text, at = d.now) => act(`stdout at ${at}`, () => {
      d.now = at;
      child.stdout.emit("data", Buffer.from(text));
    }),
    stderr: (text) => act("stderr", () => child.stderr.emit("data", Buffer.from(text))),
    fire: (at = d.now) => act(`the timer at ${at}`, () => {
      d.now = at;
      d.timer();
    }),
    error: (error) => act("a child error", () => child.emit("error", error)),
    exit: (code) => act(`exit ${code}`, () => child.emit("exit", code, null)),
    turn: () => new Promise((resolve) => setImmediate(resolve)),
    mark: () => d.events.length,
    since: (mark) => d.events.slice(mark),
  });
}

// The start's caller saw one rejection with this deadline error, decided by this callback, after exactly one kill.
function deadlineDelivered(d, check, decidedBy, text) {
  check(d.result && !d.result.fulfilled, "the start must reject once its child has exited");
  if (!d.result || d.result.fulfilled) return;
  check(isRealError(d.result.reason) && messageOf(d.result.reason) === text, `the start must reject with the deadline's own error - got ${JSON.stringify(messageOf(d.result.reason))}`);
  check(isRealError(d.result.reason) && d.result.reason.decidedBy === decidedBy, `the deadline must be decided by the ${decidedBy}`);
  check(settleAttempts(d.events).join() === "reject", `one attempt to settle, a rejection - got ${settleAttempts(d.events).join(", ") || "none"}`);
  check(kills(d.events) === 1, `one kill - got ${kills(d.events)}`);
}

// An expiry that waits for its child: one kill, nothing settled, until the row sends the exit.
function stopping(d, check) {
  check(d.threw.length === 0, `nothing may throw while the start expires - threw: ${d.threw.join(", ")}`);
  check(kills(d.events) === 1, `the expiry must request exactly one kill - got ${kills(d.events)}`);
  check(d.result === null && settleAttempts(d.events).length === 0, "the start must stay pending until its child has exited");
}

// Every terminal state of the start: how a row reaches it, and what the caller must have seen there. `live` marks an expiry
// whose child has not exited yet: its exit is the delivery, sent after the late event, never a late event itself.
function terminalStates() {
  const expiry = (decidedBy, send, exited) => async (d, check) => {
    const text = rowDeadlineText("", decidedBy === "timer" ? "" : ROW_READY);
    send(d);
    await d.turn();
    stopping(d, check);
    const deliver = async () => {
      d.exit(null);
      await d.turn();
      deadlineDelivered(d, check, decidedBy, text);
    };
    if (exited) await deliver();
    return exited ? () => deadlineDelivered(d, check, decidedBy, text) : deliver;
  };
  return [
    ["a spawn error (no process, no exit to wait for)", false, async (d, check) => {
      const reason = new Error("spawn fixture ENOENT");
      d.error(reason);
      await d.turn();
      check(d.threw.length === 0, "the spawn error was not consumed: emitting it threw (no error listener)");
      const verdict = () => {
        check(d.result && !d.result.fulfilled && Object.is(d.result.reason, reason), "the start must reject with the spawn error itself, without waiting for an exit");
        check(settleAttempts(d.events).join() === "reject", `one attempt to settle, a rejection - got ${settleAttempts(d.events).join(", ") || "none"}`);
        check(kills(d.events) === 0, "a child that never started has nothing to kill");
      };
      verdict();
      check(d.events.includes("timer cleared"), "the start timer must be cleared");
      return verdict;
    }],
    ["started in time", false, async (d, check) => {
      d.stdout(ROW_READY, 49);
      await d.turn();
      const verdict = () => {
        check(d.result && d.result.fulfilled && d.result.value.child === d.child, "the start must resolve with its child");
        check(settleAttempts(d.events).join() === "resolve", `one attempt to settle, a resolution - got ${settleAttempts(d.events).join(", ") || "none"}`);
        check(kills(d.events) === 0, `a started relay is not killed by its start - got ${kills(d.events)} kills`);
      };
      verdict();
      return verdict;
    }],
    ["expired by the timer, its child still alive", true, expiry("timer", (d) => d.fire(50), false)],
    ["expired by the timer, its child exited", false, expiry("timer", (d) => d.fire(50), true)],
    ["expired by readiness at the deadline, its child still alive", true, expiry("readiness", (d) => d.stdout(ROW_READY, 50), false)],
    ["expired by readiness at the deadline, its child exited", false, expiry("readiness", (d) => d.stdout(ROW_READY, 50), true)],
    ["expired by readiness past the deadline, its child still alive", true, expiry("readiness", (d) => d.stdout(ROW_READY, 71), false)],
    ["expired by readiness past the deadline, its child exited", false, expiry("readiness", (d) => d.stdout(ROW_READY, 71), true)],
    ["exited before it was ready", false, async (d, check) => {
      d.stdout("starting\n", 10);
      d.exit(7);
      await d.turn();
      const verdict = () => {
        check(d.result && !d.result.fulfilled && isRealError(d.result.reason) && messageOf(d.result.reason) === rowExitText(7, "", "starting\n"), "the start must reject with the exit's own diagnostic");
        check(settleAttempts(d.events).join() === "reject", `one attempt to settle, a rejection - got ${settleAttempts(d.events).join(", ") || "none"}`);
        check(kills(d.events) === 0, `an exited child is not killed - got ${kills(d.events)} kills`);
      };
      verdict();
      return verdict;
    }],
  ];
}

// What may still arrive once the start is decided. A chunk of stdout still belongs in the log.
const LATE_EVENTS = [
  ["readiness strictly before the deadline", (d) => d.stdout(ROW_READY, 49), ROW_READY],
  ["readiness exactly at the deadline", (d) => d.stdout(ROW_READY, 50), ROW_READY],
  ["readiness past the deadline", (d) => d.stdout(ROW_READY, 71), ROW_READY],
  ["the stale start timer", (d) => d.fire(50), null],
  ["a child error", (d) => d.error(new Error("a late child error")), null],
  ["an exit", (d) => d.exit(0), null],
];

function startupRows() {
  const rows = [];
  rows.push(["a spawn that throws: its own rejection once - no timer, no listener, no child, no kill", async (check) => {
    const reason = new Error("spawn threw");
    const d = await startupDouble({ spawnThrows: reason });
    d.start();
    await d.turn();
    check(d.result && !d.result.fulfilled && Object.is(d.result.reason, reason), "the start must reject with the spawn's own error");
    check(d.events.join() === "spawn,executor threw", `nothing may follow a spawn that threw - got ${d.events.join(", ")}`);
  }]);
  rows.push(["output, then readiness strictly before the deadline: kept, one resolution with the child and its output, the timer cleared, no kill", async (check) => {
    const d = await startupDouble();
    d.start();
    d.stdout("booting\n", 10);
    d.stderr("warming\n");
    const mark = d.mark();
    d.stdout(ROW_READY, 49);
    await d.turn();
    check(d.result && d.result.fulfilled && d.result.value.child === d.child, "the start must resolve with its child");
    check(d.result && d.result.fulfilled && d.result.value.out() === `booting\n${ROW_READY}warming\n`, "the started relay's output is its stdout and its stderr");
    check(d.log.join("") === `booting\n${ROW_READY}`, "every chunk of stdout reaches the log");
    check(settleAttempts(d.events).join() === "resolve", `one attempt to settle, a resolution - got ${settleAttempts(d.events).join(", ") || "none"}`);
    check(d.since(mark).includes("timer cleared"), "the start timer must be cleared when the relay starts");
    check(kills(d.events) === 0, "a relay that started is not killed");
  }]);
  rows.push(["stderr that says it listens decides nothing: no clock read, no settling, the timer still decides", async (check) => {
    const d = await startupDouble();
    d.start();
    const mark = d.mark();
    d.stderr(ROW_READY);
    await d.turn();
    check(startupWork(d.since(mark)).length === 0, `stderr did startup work: ${startupWork(d.since(mark)).join(", ")}`);
    check(d.result === null, "stderr must not settle the start");
    d.fire(50);
    await d.turn();
    stopping(d, check);
    d.exit(null);
    await d.turn();
    deadlineDelivered(d, check, "timer", rowDeadlineText(ROW_READY, ""));
  }]);
  for (const [name, at] of [["early (its clock before the deadline)", 49], ["at the deadline", 50]]) {
    rows.push([`the timer fires ${name}: one kill, pending until the exit, then the deadline's error`, async (check) => {
      const d = await startupDouble();
      d.start();
      d.fire(at);
      await d.turn();
      stopping(d, check);
      d.exit(null);
      await d.turn();
      deadlineDelivered(d, check, "timer", rowDeadlineText("", ""));
    }]);
  }
  for (const at of [50, 71]) {
    rows.push([`readiness ${at === 50 ? "exactly at" : "past"} the deadline before the timer: the timer's teardown, decided by readiness`, async (check) => {
      const d = await startupDouble();
      d.start();
      d.stdout(ROW_READY, at);
      await d.turn();
      stopping(d, check);
      d.exit(null);
      await d.turn();
      deadlineDelivered(d, check, "readiness", rowDeadlineText("", ROW_READY));
    }]);
  }
  for (const [name, decide] of [["the timer", (d) => d.fire(50)], ["readiness past the deadline", (d) => d.stdout(ROW_READY, 71)]]) {
    rows.push([`a kill that reports an error at once (${name} decided): consumed, still one kill, the exit delivers the deadline`, async (check) => {
      const d = await startupDouble({
        onKill: (child) => {
          child.emit("error", new Error("kill EPERM"));
          return false;
        },
      });
      d.start();
      decide(d);
      await d.turn();
      stopping(d, check);
      d.exit(null);
      await d.turn();
      deadlineDelivered(d, check, name === "the timer" ? "timer" : "readiness", rowDeadlineText("", name === "the timer" ? "" : ROW_READY));
    }]);
  }
  rows.push(["a kill that throws (the timer decided): the throw reaches the timer, the expiry stands, nothing decides again", async (check) => {
    const d = await startupDouble({
      onKill: () => {
        throw new Error("kill EINVAL");
      },
    });
    d.start();
    d.fire(50);
    check(d.threw.join() === "the timer at 50", `the kill's throw must reach the timer's caller - threw: ${d.threw.join(", ") || "nothing"}`);
    const mark = d.mark();
    d.stdout(ROW_READY, 60);
    d.fire(60);
    await d.turn();
    check(startupWork(d.since(mark)).length === 0, `after the expiry something decided again: ${startupWork(d.since(mark)).join(", ")}`);
    check(d.result === null, "the start must stay pending until its child has exited");
    d.exit(null);
    await d.turn();
    deadlineDelivered(d, check, "timer", rowDeadlineText("", ""));
  }]);
  rows.push(["a log write that throws: the throw reaches the stream, no startup work for that chunk, the next readiness decides", async (check) => {
    const d = await startupDouble({ logThrows: (text) => text.includes("first") });
    d.start();
    const mark = d.mark();
    d.stdout("listening on first\n", 10);
    check(d.threw.join() === "stdout at 10", `the log's throw must reach the stream - threw: ${d.threw.join(", ") || "nothing"}`);
    check(startupWork(d.since(mark)).length === 0, `a chunk the log refused did startup work: ${startupWork(d.since(mark)).join(", ")}`);
    d.stdout(ROW_READY, 20);
    await d.turn();
    check(d.result && d.result.fulfilled && d.result.value.out() === `listening on first\n${ROW_READY}`, "the next readiness starts the relay, with all of its output");
    check(settleAttempts(d.events).join() === "resolve", `one attempt to settle, a resolution - got ${settleAttempts(d.events).join(", ") || "none"}`);
  }]);
  for (const [state, live, reach] of terminalStates()) {
    for (const [late, send, chunk] of LATE_EVENTS) {
      if (live && late === "an exit") continue;
      rows.push([`${state}, then ${late}: no startup work`, async (check) => {
        const d = await startupDouble();
        d.start();
        const after = await reach(d, check);
        const mark = d.mark();
        const logged = d.log.length;
        const threw = d.threw.length;
        send(d);
        await d.turn();
        check(d.threw.length === threw, `${late} threw: ${d.threw.slice(threw).join(", ")}`);
        check(startupWork(d.since(mark)).length === 0, `${late} did startup work after the outcome: ${startupWork(d.since(mark)).join(", ")}`);
        if (chunk) check(d.log.length === logged + 1 && d.log.at(-1) === chunk, `${late}: the chunk must still reach the log`);
        await after();
      }]);
    }
  }
  return rows;
}

slotGuard("the start is decided once: whatever the child does first, no callback after the outcome reads the clock, kills or settles", { timeout: 60000 }, async () => {
  await slotRows("start", startupRows());
});

// The lease's own two functions, built again from their own text over a lease set, a clock and ports of the row's own: port
// 9001 is always taken, every other port is free, a probe takes no time and each pause between probes moves the clock. A row
// may put a release of its own in place of the real one, to decide what each lease's cleanup rejects with.
function leaseDouble(release = null) {
  const held = new Set();
  let now = 0;
  let next = 0;
  let pauses = 0;
  const names = {
    SLOT_RELEASE_WAIT_MS: 100,
    SLOT_RELEASE_PROBE_MS: 10,
    killChild: async () => {},
    performance: { now: () => now },
    delay: async (ms) => {
      if (++pauses > 1000) throw new Error("the release kept probing past any budget");
      now += ms;
    },
    slotsHeld: held,
    activeWork: new Set(),
    currentSignalStore: { getStore: () => null },
    suiteTearingDown: false,
    slotGuardRunning: true,
    slotStats: { releases: 0, waited: 0, longestMs: 0 },
    portFree: async (port) => port !== 9001,
    acquireSeq: () => {
      const seq = next++;
      held.add(seq);
      return seq;
    },
  };
  if (release) {
    const [copy] = rebuildFrom([withSlots], { ...names, releaseSlot: (seq) => release(seq, held) });
    return { withSlots: copy, held };
  }
  const [, copy] = rebuildFrom([releaseSlot, withSlots], names);
  return { withSlots: copy, held };
}

// Reasons no conversion may be trusted with. Each is made fresh for its row, with counters where a row counts accessor calls.
const revokedProxy = () => {
  const { proxy, revoke } = Proxy.revocable({}, {});
  revoke();
  return proxy;
};
const noCoercion = () => ({
  [Symbol.toPrimitive]() {
    throw new TypeError("primitive conversion rejected");
  },
  get [Symbol.toStringTag]() {
    throw new TypeError("tag read rejected");
  },
});
const errorWithMessage = (descriptor) => Object.defineProperty(new Error(), "message", { configurable: true, ...descriptor });
const symbolMessage = () => errorWithMessage({ value: Symbol("original symbol message") });
const unreadableMessage = () => errorWithMessage({
  get() {
    throw new TypeError("message cannot be read");
  },
});
const proxiedError = (traps) => new Proxy(new Error("proxied body error"), traps);
const counted = (get, set) => {
  const calls = { get: 0, set: 0 };
  const reason = errorWithMessage({
    get() {
      calls.get++;
      return get(calls.get);
    },
    set() {
      calls.set++;
      set();
    },
  });
  return { reason, calls };
};

const BUSY_SUFFIX = "\n(and at cleanup: port 9001 could not be bound 100 ms after its holder was stopped - slot 0 stays leased)";

function combinedRows() {
  const plain = (make) => () => ({ reason: make() });
  const cases = [
    ["undefined", plain(() => undefined), "undefined", "a new Error"],
    ["an ordinary Error", plain(() => new Error("original body error")), "original body error", "the reason"],
    ["a frozen Error", plain(() => Object.freeze(new Error("original frozen error"))), "original frozen error", "a new Error"],
    ["an Error whose message getter throws", plain(unreadableMessage), "[object Error]", "a new Error"],
    ["an object with no prototype", plain(() => Object.create(null)), "[object Object]", "a new Error"],
    ["a revoked Proxy", plain(revokedProxy), "[unprintable rejection]", "a new Error"],
    ["an object whose primitive conversion and tag access both throw", plain(noCoercion), "[unprintable rejection]", "a new Error"],
    ["an Error with a symbol-valued message", plain(symbolMessage), "Symbol(original symbol message)", "a new Error"],
    ["an Error whose getter returns its text and whose setter silently ignores the write", () => counted(() => "original accessor error", () => {}), "original accessor error", "a new Error"],
    ["a Symbol", plain(() => Symbol("a symbol reason")), "Symbol(a symbol reason)", "a new Error"],
    ["a Proxy of an Error whose writes are silently dropped", plain(() => proxiedError({ set: () => true })), "proxied body error", "a new Error"],
    ["a Proxy of an Error whose write throws", plain(() => proxiedError({
      set() {
        throw new TypeError("write refused");
      },
    })), "proxied body error", "a new Error"],
    ["a Proxy of an Error whose own-property inspection throws", plain(() => proxiedError({
      getOwnPropertyDescriptor() {
        throw new TypeError("inspection refused");
      },
    })), "proxied body error", "either"],
    ["a Proxy of an Error whose read-back of the written message throws", plain(() => {
      let reads = 0;
      return proxiedError({
        getOwnPropertyDescriptor(target, key) {
          if (key === "message" && ++reads > 1) throw new TypeError("read-back refused");
          return Reflect.getOwnPropertyDescriptor(target, key);
        },
      });
    }), "proxied body error", "either"],
    ["an Error whose getter changes on every read and whose setter throws", () => counted((n) => (n === 1 ? "first read" : "a later read"), () => {
      throw new TypeError("write refused");
    }), "first read", "a new Error"],
    ["an Error whose message is an object that cannot be converted", plain(() => errorWithMessage({ value: Object.create(null), writable: true })), "[object Error]", "a new Error"],
  ];
  return cases.map(([label, make, body, carrier]) => [`a body that rejects with ${label}, a cleanup that fails`, async (check) => {
    const { reason, calls } = make();
    const lease = leaseDouble();
    const ended = await settle(lease.withSlots(2, async (busy, free) => {
      busy.ports.push(9001);
      free.ports.push(9002);
      throw reason;
    }));
    const accessorCalls = calls && { ...calls };
    check([...lease.held].join() === "0", `the busy lease must stay held and the free one be handed back - held: ${[...lease.held].join(", ")}`);
    check(!ended.fulfilled, "the block must reject");
    if (ended.fulfilled) return;
    const got = ended.reason;
    check(isRealError(got), "the block must reject with an Error");
    check(messageOf(got) === `${body}${BUSY_SUFFIX}`, `the body's text first, the whole cleanup diagnostic after it - got ${JSON.stringify(messageOf(got))}`);
    const same = Object.is(got, reason);
    if (carrier === "the reason") check(same, "an ordinary Error with a writable message carries the report itself");
    if (carrier === "a new Error") check(!same, "a new Error must carry the report");
    if (!same) check(ownCauseIs(got, reason), "the new Error's own cause must be the body's reason itself");
    if (accessorCalls) {
      check(accessorCalls.get === 1, `the message is read once - its getter ran ${accessorCalls.get} times`);
      check(accessorCalls.set === 0, `no accessor runs to learn whether the message can be extended - its setter ran ${accessorCalls.set} times`);
    }
  }]);
}

slotGuard("the combined report is one safe text for any body reason: the body's text first, the whole cleanup after it, carried by an Error", { timeout: 60000 }, async () => {
  await slotRows("combined report", combinedRows());
});

function cleanupRows() {
  const free = { free: true };
  const freeUnnamed = { free: true, unnamed: true };
  const rejects = (make) => ({ make });
  const cases = [
    ["a body that rejects with an Error; two cleanups fail with Errors around a free one", () => new Error("the round failed"), [
      rejects(() => new Error("cleanup of slot 0 failed")), free, rejects(() => new Error("cleanup of slot 2 failed")),
    ], "the round failed\n(and at cleanup: cleanup of slot 0 failed; cleanup of slot 2 failed)", "0,2", "the reason"],
    ["a body that rejects with undefined; cleanups reject with a revoked Proxy and an object whose conversion and tag throw", () => undefined, [
      rejects(revokedProxy), free, rejects(noCoercion),
    ], "undefined\n(and at cleanup: [unprintable rejection]; [unprintable rejection])", "0,2", "a new Error"],
    ["a body that rejects with an Error; cleanups reject with undefined, no prototype, a symbol message, a Symbol, an unreadable message", () => new Error("the round failed"), [
      rejects(() => undefined), rejects(() => Object.create(null)), rejects(symbolMessage), rejects(() => Symbol("cleanup symbol")), rejects(unreadableMessage), free,
    ], "the round failed\n(and at cleanup: undefined; [object Object]; Symbol(original symbol message); Symbol(cleanup symbol); [object Error])", "0,1,2,3,4", "the reason"],
    ["a body that returned; cleanups reject with a revoked Proxy and an Error with a symbol message", null, [
      rejects(revokedProxy), rejects(symbolMessage), free,
    ], "[unprintable rejection]; Symbol(original symbol message)", "0,1", "a new Error"],
    ["a body that returned with a lease that named no port; a cleanup rejects with an object with no prototype", null, [
      rejects(() => Object.create(null)), freeUnnamed,
    ], "[object Object]; slot 1 was leased and no port was named for it", "0", "a new Error"],
  ];
  return cases.map(([label, makeReason, outcomes, text, held, carrier]) => [label, async (check) => {
    const reason = makeReason ? makeReason() : null;
    const lease = leaseDouble(async (seq, set) => {
      if (outcomes[seq].free) {
        set.delete(seq);
        return;
      }
      throw outcomes[seq].make();
    });
    const ended = await settle(lease.withSlots(outcomes.length, async (...leases) => {
      leases.forEach((one, i) => {
        if (!outcomes[i].unnamed) one.ports.push(9100 + i);
      });
      if (makeReason) throw reason;
    }));
    check([...lease.held].join() === held, `every lease is settled: the failed ones stay held, the free ones are handed back - held: ${[...lease.held].join(", ")}`);
    check(!ended.fulfilled, "the block must reject");
    if (ended.fulfilled) return;
    const got = ended.reason;
    check(isRealError(got), "the block must reject with an Error");
    check(messageOf(got) === text, `every cleanup's text in lease order - got ${JSON.stringify(messageOf(got))}`);
    if (carrier === "the reason") check(Object.is(got, reason), "an ordinary Error with a writable message carries the report itself");
    if (carrier === "a new Error") check(!Object.is(got, reason), "a new Error must carry the report");
    if (makeReason && !Object.is(got, reason)) check(ownCauseIs(got, reason), "the new Error's own cause must be the body's reason itself");
  }]);
}

slotGuard("the combined report converts every cleanup reason the same way, in lease order, after a body that failed or returned", { timeout: 60000 }, async () => {
  await slotRows("cleanup reasons", cleanupRows());
});

// ------------------------------------------------------------------------------------------------ A.0 the CLI's own refusals

test("usage refusals: no arguments, a pasted dpk key, an unreachable relay", { timeout: 30000 }, async (t) => currentSignalStore.run(t.signal, async () => {
  {
    const r = await runCheck({ args: [] });
    assert.equal(r.code, 2, "no arguments must exit 2 with the usage text");
    assert.match(r.out + r.err, /^usage:/m);
    assert.match(r.out + r.err, /--relay <base-url>/);
  }
  {
    // a dpk_-shaped value in a sign-in option is refused before anything is contacted (D7)
    const r = await runCheck({ args: ["--relay", "http://127.0.0.1:9", "--sign-in-header", "Authorization: Bearer dpk_ABCDEFGHIJKLMNOP"] });
    assert.equal(r.code, 2, "a pasted dashboard key must exit 2");
    assert.match(r.out + r.err, /looks like a real dashboard key/);
    assert.match(r.out + r.err, /this tool never needs one/);
  }
  {
    // an unreachable relay: exit 2, and the stand-in it had already spawned must not be orphaned
    const r = await runCheck({
      args: ["--relay", "http://127.0.0.1:1", "--sign-in-header", "X-Example-User: person-1", "--log", path.join(TMP, "usage-unreachable.log")],
    });
    assert.equal(r.code, 2, "an unreachable relay must exit 2");
    assert.match(r.out + r.err, /could not reach the relay at http:\/\/127\.0\.0\.1:1/);
    await delay(300, t.signal);
    await assertPortFree(STANDIN_DEFAULT, "stand-in (the unreachable-relay run must not orphan it)");
  }
}));

// ------------------------------------------------------------------------------------------------ qualification window (#21..#52)
// Every test below leases its ports from PORT_SLOTS (40) via withSlots/round/roundWithExtraPort and
// writes only to disjoint TMP paths or unique makeObsDir directories; none touches STANDIN_DEFAULT
// (tested above) or nextSeq() raw. Running #21..#52 under bounded suite concurrency overlaps the
// 30 non-matrix tests and H3's 90 s production heartbeat window with C2's 664-round matrix while
// keeping peak simultaneous slot leases (14 + 8 + 5 + 4 + 4 = 35) safely below PORT_SLOTS (40).
let tlsCertsCache = null;
const tlsCerts = () => {
  if (tlsCertsCache) return tlsCertsCache;
  const cert = path.join(TMP, "standin-cert.pem");
  const key = path.join(TMP, "standin-key.pem");
  const certB = path.join(TMP, "standin-cert-b.pem");
  const keyB = path.join(TMP, "standin-key-b.pem");
  for (const [c, k] of [[cert, key], [certB, keyB]]) {
    execFileSync(
      "openssl",
      ["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", k, "-out", c, "-days", "2", "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1"],
      { stdio: "pipe" },
    );
  }
  tlsCertsCache = { cert, key, certB, keyB };
  return tlsCertsCache;
};
const HOST_PARALLELISM = typeof os.availableParallelism === "function" ? os.availableParallelism() : 0;
// #1195: the CI runner has 2 vCPUs. A.1 and A.4 judge the relay's timers to the millisecond, and 4 or 8 rounds at
// once there (three Node processes each) made their verdicts depend on load, not on the relay. On a host with fewer
// than 8 CPUs those two tests run one round per CPU, and every round's and both tests' time fences double. On a
// larger host nothing changes. The C2 matrix keeps its width: it judges verdict bookkeeping, not timers, and at one
// round per CPU it would outgrow the file's Gradle bound (EDITOR_JS_FILE_BOUND_SECONDS). One of its rounds runs alone
// after the rest there (#1320, at the end of C2).
const SMALL_HOST = HOST_PARALLELISM > 0 && HOST_PARALLELISM < 8;
const timedWidth = (width) => (SMALL_HOST ? Math.max(1, Math.min(width, HOST_PARALLELISM)) : width);
const timedFence = (ms) => (SMALL_HOST ? 2 * ms : ms);
// Preserve top-level leaf filtering, including runtimes that filter a suite before
// visiting its children. A filtered invocation never needs an overlapping window.
const hasNameFilter = process.execArgv.some((arg) => /^--test-(name|skip)-pattern(?:=|$)/.test(arg)) ||
  /--test-(name|skip)-pattern/.test(process.env.NODE_OPTIONS || "");
const OVERLAP_C2_AND_H3 = !FULL && !hasNameFilter && Number(process.versions.node.split(".")[0]) >= 22 && HOST_PARALLELISM >= 8;
if (OVERLAP_C2_AND_H3) {
  tlsCerts();
  for (const name of OBS_FAULT_NAMES) faultPath(name);
}
if (OVERLAP_C2_AND_H3) describe("parallelizable qualification window", { concurrency: 5 }, registerQualificationWindow);
else registerQualificationWindow();

function registerQualificationWindow() {
// ------------------------------------------------------------------------------------------------ A.1 the reference relay is clean

test("A.1 the reference relay is clean at both terminal states", { timeout: timedFence(90000) }, async (t) => {
  const obsJson = makeObsDir("a1-instrumented-json");
  const obsHuman = makeObsDir("a1-instrumented-human");
  let humanOut = "";
  let humanCode = 0;
  let jsonOut = "";
  const rounds = [
    () => round("A.1 instrumented", {
      source: INSTRUMENTED,
      relayEnv: obsEnv(obsJson.dir, obsJson.runId),
      args: ["--json", "--observations", obsJson.dir, "--relay-build", BUILD, "--second-sign-in-header", "X-Example-User: person-2"],
      timeoutMs: 60000,
      verify: (code, out, ctx) => {
        assert.equal(code, 0, "the instrumented round must exit 0");
        const j = parseJson(ctx.stdout, "A.1 instrumented");
        assert.equal(j.exit_code, 0);
        assert.equal(j.partial, false);
        assert.deepEqual(j.incomplete_reasons, [], "nothing may be incomplete with --observations");
        // H3 judges only under --through-hops or --only H3, so it stays "—" in this run by
        // design; any rule that SHOULD have judged but did not would surface above as an
        // incomplete_reason, so the loop is free to admit the never-judged marker.
        for (const r of j.rules) {
          assert.ok(["PASS", "MANUAL", "SKIP", "—"].includes(r.status), `rule ${r.rule} is ${r.status}`);
        }
        assert.equal(j.rules.find((r) => r.rule === "R18").status, "PASS", "R18.retained is verified by the observation");
        assert.equal(j.rules.find((r) => r.rule === "S5").status, "PASS", "S5.pause-resume is verified by the observation");
        // the observation contract on disk: the manifest was claimed exactly once, every
        // published token was answered by a record of this run, build and relay, and every
        // record is a life story the checker can walk — stamped seq/mono_ms, dial first,
        // released last, a real read rhythm, and never a read while the writer was paused
        const claimed = JSON.parse(fs.readFileSync(path.join(obsJson.dir, "manifest.claimed.json"), "utf8"));
        assert.equal(claimed.run_id, obsJson.runId);
        const records = fs.readFileSync(path.join(obsJson.dir, "records.jsonl"), "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l));
        assert.ok(records.length >= 3, "the instrumented relay must write observation records");
        const tokens = JSON.parse(fs.readFileSync(path.join(obsJson.dir, "tokens.json"), "utf8"));
        for (const t of tokens) {
          assert.ok(records.some((r) => r.token === t.token), `case ${t.case}: no record was written for its token`);
        }
        for (const rec of records) {
          assert.equal(rec.schema_version, 1);
          assert.equal(rec.run_id, obsJson.runId);
          assert.equal(rec.build, BUILD);
          assert.equal(rec.relay_port, ctx.relayPort);
          assert.ok(Array.isArray(rec.events) && rec.events.length > 0, "every record carries an events array");
          let seqPrev = -1;
          let monoPrev = -1;
          for (const e of rec.events) {
            assert.equal(typeof e.ev, "string");
            assert.ok(Number.isInteger(e.seq) && e.seq === seqPrev + 1, `event ${e.ev}: seq must be 0..n-1 in order`);
            seqPrev = e.seq;
            assert.ok(typeof e.mono_ms === "number" && Number.isFinite(e.mono_ms) && e.mono_ms >= 0, `event ${e.ev}: mono_ms must be finite and non-negative`);
            assert.ok(e.mono_ms >= monoPrev, `event ${e.ev}: mono_ms must be non-decreasing`);
            monoPrev = e.mono_ms;
          }
          assert.equal(rec.events[0].ev, "dial_start", "every record begins with the dial");
          assert.equal(rec.events.at(-1).ev, "released", "every record ends with the release");
        }
        const retained = records.find((r) => (r.events || []).some((e) => e.ev === "writer_paused"));
        assert.ok(retained, "the retained-byte record must show at least one writer pause");
        const retainedNames = retained.events.map((e) => e.ev);
        assert.ok(retainedNames.includes("read_requested") && retainedNames.includes("read_completed"), "the retained record shows the read rhythm — the iterator wrap is part of the contract");
        {
          // the reader's discipline: a read event while a pause is open is the violation the
          // checker pins, so the reference must never show one
          let paused = false;
          let resumed = 0;
          for (const e of retained.events) {
            if (e.ev === "writer_paused") { assert.ok(!paused, "a second pause before any resume — the drain event must resume the writer"); paused = true; }
            else if (e.ev === "writer_resumed") { paused = false; resumed++; }
            else if (e.ev === "read_requested" || e.ev === "read_completed") {
              assert.ok(!paused, `${e.ev} while the writer was paused — the reference relay reads only after the drain`);
            }
          }
          assert.ok(!paused, "the completed stream's pauses must all have resumed");
          assert.ok(resumed >= 1, "at least one pause must have been resumed by the drain event");
        }
        const released = records.find((r) => (r.events || []).some((e) => e.ev === "disconnected"));
        assert.ok(released, "the release record must show the browser leaving");
        assert.equal(released.events.at(-1).ev, "released", "the release record ends with the release");
      },
    }),
    () => round("A.1 plain human", {
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1, "without --observations the run is INCOMPLETE (exit 1)");
        assert.doesNotMatch(out, /^ FAIL /m);
        assert.doesNotMatch(out, /^  FAIL /m);
        assert.match(out, /^  UNVERIFIED R18\.retained retained bytes need the instrumented build \(--observations with --relay-build\); run the self-test's instrumented round$/m);
        assert.match(out, /^  UNVERIFIED S5\.pause-resume the file passed on as it arrives needs the instrumented build \(--observations\); run the self-test's instrumented round$/m);
        assert.match(out, /^SKIP R18$/m);
        assert.match(out, /^SKIP S5$/m);
        assert.match(out, /^SKIP R25$/m);
        assert.match(out, /^  SKIP R25 no --origin given: a same-origin page needs none of this$/m);
        assert.match(out, /^  PASS R16 at once$/m);
        assert.match(out, /^MANUAL R19 \(served 20 of 20 together\)/m);
        assert.match(out, /^RESULT: 19 rules PASS, 0 FAIL, 7 MANUAL, 4 SKIP — INCOMPLETE: R18\.retained is unverified without --observations; R18\.release is unverified without a claimable observation run; S5\.pause-resume is unverified without --observations$/m);
        humanOut = out;
        humanCode = code;
      },
    }),
    () => round("A.1 plain json", {
      args: ["--json"],
      timeoutMs: 60000,
      verify: (code, out, ctx) => {
        assert.equal(code, 1);
        const j = parseJson(ctx.stdout, "A.1 plain json");
        assert.equal(j.exit_code, 1);
        assert.equal(j.partial, false);
        assert.deepEqual(j.incomplete_reasons, [
          "R18.retained is unverified without --observations",
          "R18.release is unverified without a claimable observation run",
          "S5.pause-resume is unverified without --observations",
        ]);
        jsonOut = ctx.stdout;
      },
    }),
    () => round("A.1 instrumented human", {
      source: INSTRUMENTED,
      relayEnv: obsEnv(obsHuman.dir, obsHuman.runId),
      args: ["--observations", obsHuman.dir, "--relay-build", BUILD],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 0, "the instrumented human round must exit 0 too");
        assert.doesNotMatch(out, /^ {2}FAIL /m);
        assert.doesNotMatch(out, /INCOMPLETE/);
        assert.match(out, /^PASS R18$/m);
        assert.match(out, /^  PASS R18\.retained the writer paused and resumed in order, read nothing while paused, and held at most \d+ bytes of one stream \(bound 1048576\)$/m);
        assert.match(out, /^PASS S5$/m);
        assert.match(out, /^  PASS S5\.pause-resume the blocked file read resumed and completed, read nothing while paused, and held at most \d+ bytes \(bound 1048576\)$/m);
      },
    }),
  ];
  await pool(rounds, timedWidth(4), { signal: t.signal });

  // human/JSON identity: every sub-check the human output prints appears in the JSON with the
  // same status (R19 prints its single sentence as the rule line itself, and R16's second sub
  // prints unindented, so they are excluded)
  const j = parseJson(jsonOut, "A.1 identity");
  const humanSubs = {};
  for (const line of humanOut.split("\n")) {
    const m = line.match(/^  (PASS|FAIL|MANUAL|SKIP|UNVERIFIED) (\S+)/);
    if (m) humanSubs[m[2]] = m[1];
  }
  const jsonSubs = {};
  for (const r of j.rules) for (const s of r.subchecks) jsonSubs[s.id] = s.status;
  for (const [id, status] of Object.entries(jsonSubs)) {
    if (id === "R16" || id === "R19") continue;
    assert.ok(id in humanSubs, `sub ${id} is missing from the human output`);
    assert.equal(humanSubs[id], status, `sub ${id}: the human output says ${humanSubs[id]}, the JSON says ${status}`);
  }
  for (const id of Object.keys(humanSubs)) {
    if (id === "R16" || id === "R19") continue;
    assert.ok(id in jsonSubs, `sub ${id} is missing from the JSON output`);
  }
  assert.equal(j.exit_code, humanCode, "the exit code must not depend on --json");
});

// ------------------------------------------------------------------------------------------------ A.1b

test("A.1b a relay that does not host the client's files", { timeout: 40000 }, async (t) => {
  const rounds = [
    () => round("A.1b files off", {
      relayEnv: { RELAY_CLIENT_FILES: "off" },
      args: ["--only", "S2,S3,S4,S5"],
      verify: (code, out) => {
        assert.equal(code, 1, "a partial run is INCOMPLETE (exit 1)");
        for (const rule of ["S2", "S3", "S4", "S5"]) assert.match(out, new RegExp(`^SKIP ${rule}$`, "m"));
        assert.match(out, /the page must load them from the Datapipelines address/);
        assert.match(out, /partial run \(--only S2,S3,S4,S5\)/);
        assert.doesNotMatch(out, /^ {2}FAIL /m);
      },
    }),
    () => round("A.1b files expected", {
      relayEnv: { RELAY_CLIENT_FILES: "off" },
      args: ["--only", "S2", "--expect-client-files"],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^FAIL S2$/m);
        assert.match(out, /^  FAIL S2\.allowed-paths /m);
        assert.match(out, /--expect-client-files was given/);
      },
    }),
  ];
  await pool(rounds, 2, { signal: t.signal });
});

// ------------------------------------------------------------------------------------------------ A.4 the plants

test("A.4 every rule turns red when its behavior is removed (the G2 ledger)", { timeout: timedFence(150000) }, async (t) => {
  const trafficFile = (n) => {
    const p = path.join(TMP, `traffic-${n}.log`);
    try { fs.unlinkSync(p); } catch { /* fresh */ }
    return p;
  };
  assert.equal((fs.readFileSync(STAND_IN, "utf8").match(/setImmediate/g) || []).length, 0,
    "stand-in.mjs must pace its drip with timers: a setImmediate busy loop holds a CPU while the relay and the check still have to deliver the total-answer witness (#1320)");
  // #1320: what the round "A.4 R10 valid cut with its witness under the old floor" owes. Always: exit 1 (a partial
  // run) and its two sibling timers at PASS. Then the total-answer line at PASS. One other outcome is let through:
  // the lower bound uncertified on a printed witness under 275 ms — the host delivered that far behind the cut, and
  // the check is right to certify nothing.
  const verifyValidCut = (code, out) => {
    assert.equal(code, 1, "valid cut: a partial run (--only R10) exits 1");
    assert.match(out, /^  PASS R10\.stream-idle /m, "valid cut: R10.stream-idle must pass");
    assert.match(out, /^  PASS R10\.idle-reset /m, "valid cut: R10.idle-reset must pass");
    const line = (out.match(/^  [A-Z]+ R10\.non-stream-total .*$/m) || ["(no R10.non-stream-total line)"])[0].trim();
    if (line.startsWith("PASS ")) return;
    const witness = line.startsWith("UNVERIFIED ") && line.includes("leaving the lower bound uncertified")
      ? Number((line.match(/drip witness was written at (\d+(?:\.\d+)?) ms/) || [])[1])
      : NaN;
    assert.ok(witness < 275, `valid cut: R10.non-stream-total must pass, or be uncertified on a witness under 275 ms: ${line.slice(0, 600)}`);
  };
  {
    // the rule itself, on written-out outputs, before any relay starts: no real relay shows these on demand
    const idle = "  PASS R10.stream-idle a stream that goes silent\n";
    const reset = "  PASS R10.idle-reset a stream that writes one frame\n";
    const drip = (status, rest) => `  ${status} R10.non-stream-total a drip that outlives the total-answer deadline: the read ended error ${rest}\n`;
    const lowerUncertified = (witness, floor) => drip("UNVERIFIED", `with dial-inclusive close upper bound 350 ms and close ceiling 351 ms (<= 400 ms ceiling), but the last authenticated drip witness was written at ${witness} ms (< ${floor} ms floor), leaving the lower bound uncertified; 38912 bytes arrived`);
    verifyValidCut(1, drip("PASS", "at 283.5 ms (expected 300 ± 25/100); 38912 bytes arrived") + idle + reset);
    verifyValidCut(1, lowerUncertified(270, 275) + idle + reset);
    const totalMustPass = /R10\.non-stream-total must pass/;
    assert.throws(() => verifyValidCut(1, lowerUncertified(286, 290) + idle + reset), totalMustPass, "a witness between the two floors must be certified");
    assert.throws(() => verifyValidCut(0, lowerUncertified(270, 275) + idle + reset), /exits 1/, "the let-through line still owes exit 1");
    assert.throws(() => verifyValidCut(1, lowerUncertified(270, 275) + idle + "  FAIL R10.idle-reset cut early\n"), /R10\.idle-reset must pass/, "the let-through line still owes R10.idle-reset");
    assert.throws(() => verifyValidCut(1, lowerUncertified(270, 275) + "  UNVERIFIED R10.stream-idle no close\n" + reset), /R10\.stream-idle must pass/, "the let-through line still owes R10.stream-idle");
    assert.throws(() => verifyValidCut(1, drip("UNVERIFIED", "with authenticated drip witness at 283 ms (>= 275 ms floor, <= 400 ms ceiling), but the close upper bound reached 410 ms (> 400 ms ceiling) without a post-ceiling drip witness, leaving the upper bound uncertified; 38912 bytes arrived") + idle + reset), totalMustPass, "an uncertified upper bound is not let through");
    assert.throws(() => verifyValidCut(1, drip("FAIL", "at 240 ms (expected 300 ± 25/100); 30720 bytes arrived") + idle + reset), totalMustPass, "an early cut is not let through");
  }
  const traffic1 = trafficFile(1);
  const traffic2 = trafficFile(2);
  const traffic3 = trafficFile(3);
  const rounds = [
    // longest rounds first so the pool's critical path is the plant that takes longest
    () => round("A.4 no-upstream-close", {
      source: NOCLOSE,
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["R16"], "the plant removes only the close-on-leave behavior - only R16 may fail");
        assert.match(out, /^  FAIL R16 the relay never closed the upstream within 3000 ms after the browser left/m);
        // the plant's precision: every other leave-adjacent behavior stays green. The R18
        // release socket itself still closed fast (the plant touches only the R16 probe's
        // upstream) — but unobserved, the release's ownership half can only be UNVERIFIED (C1).
        assert.match(out, /^PASS R17$/m);
        assert.match(out, /^  PASS R18\.backpressure /m);
        assert.match(out, /^  UNVERIFIED R18\.release .*; but the release's ownership half is unverified without the relay's observation record/m);
      },
    }),
    () => round("A.4 late-frame full run", {
      source: LATE,
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["R10", "R14", "R15", "R17"], "R14 (and its derived R15.report), R10.idle-reset and R17: the plant's uniform 160 ms hold shifts every write-timing measurement - the idle window (300 + 100) cannot absorb 160 + 300, and the upstream break beats the delayed writes");
        assert.match(out, /^  FAIL R14\.frame-latency /m);
        assert.match(out, /^  FAIL R14\.headers-first /m);
        assert.match(out, /^  FAIL R15\.report /m);
        assert.match(out, /^  FAIL R17\.upstream-break .*after 0 frames/m);
        assert.match(out, /^  FAIL R10\.idle-reset /m);
        assert.match(out, /^  PASS R10\.stream-idle /m);
        assert.match(out, /^  PASS R10\.non-stream-total /m);
        for (const rule of ["R1", "R13", "R23", "S2", "S3", "S4"]) assert.match(out, new RegExp(`^PASS ${rule}$`, "m"));
        assert.match(out, /^SKIP R18$/m);
        assert.match(out, /^SKIP S5$/m);
        assert.match(out, /^SKIP R25$/m);
      },
    }),
    () => round("A.4 R21 envelope loses message and details", {
      source: R21_PLANT,
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^FAIL R21$/m);
        assert.match(out, /^  FAIL R21\.envelope-passive /m);
        assert.match(out, /message|details/);
      },
    }),
    () => round("A.4 C5 the default run fetches the client files", {
      source: TRAFFIC,
      relayEnv: { RELAY_TRAFFIC_LOG: traffic3 },
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        const traffic = fs.readFileSync(traffic3, "utf8");
        assert.match(traffic, /^GET \/js\//m, "the default run fetches the js bundle");
        assert.match(traffic, /^GET \/css\//m, "the default run fetches the css bundle");
        assert.match(traffic, /^POST .*\/abort$/m, "the default run exercises the abort route");
      },
    }),
    () => round("A.4 answer-60000", {
      relayEnv: { RELAY_ANSWER_MS: "60000" },
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  FAIL R10\.non-stream-total /m, "the trickle finishes normally at ~810 ms - outside the [275,400] window");
        assert.match(out, /^  PASS R10\.stream-idle /m, "the silence cut is a different timer and stays green");
        assert.match(out, /^FAIL R10$/m);
      },
    }),
    () => round("A.4 answer-240 early cut", {
      relayEnv: { RELAY_ANSWER_MS: "240" },
      args: ["--only", "R10"],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  FAIL R10\.non-stream-total /m, "an early 240 ms non-stream cut fails below the 275 ms floor");
        assert.match(out, /^  PASS R10\.stream-idle /m);
        assert.match(out, /^  PASS R10\.idle-reset /m);
        assert.match(out, /^FAIL R10$/m);
      },
    }),
    () => round("A.4 answer-450 late cut", {
      relayEnv: { RELAY_ANSWER_MS: "450" },
      args: ["--only", "R10"],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  FAIL R10\.non-stream-total /m, "a late 450 ms non-stream cut fails above the 400 ms ceiling");
        assert.match(out, /^  PASS R10\.stream-idle /m);
        assert.match(out, /^  PASS R10\.idle-reset /m);
        assert.match(out, /^FAIL R10$/m);
      },
    }),
    () => round("A.4 R10 pending upstream close polls waitRecord", {
      source: R10_TIMING_PLANT,
      relayEnv: { PLANT_R10_UPSTREAM_CLOSE_DELAY_MS: "180" },
      args: ["--only", "R10"],
      verify: (code, out) => {
        assert.equal(code, 1, "delayed upstream close leaves R10 unverified (exit 1), never an uncaught exit 2");
        assert.doesNotMatch(out, /TypeError|\? ms/, "waitRecord must poll until closedMono settles without throwing");
        assert.match(out, /^  UNVERIFIED R10\.non-stream-total .*leaving the upper bound uncertified; \d+ bytes arrived$/m);
        assert.doesNotMatch(out, /^  PASS R10\.non-stream-total /m);
        assert.match(out, /^  PASS R10\.stream-idle /m);
        assert.match(out, /^  PASS R10\.idle-reset /m);
      },
    }),
    // #1195: a relay that cuts on time but whose upstream close reaches the stand-in after the browser
    // has seen the end. The rows wait for the close, so they pass; judged on the first snapshot they
    // printed "cut at ? ms" and failed.
    () => round("A.4 R9/R10 stream upstream close lands after the browser's end", {
      source: R10_TIMING_PLANT,
      relayEnv: { PLANT_R10_STREAM_CLOSE_DELAY_MS: "40" },
      args: ["--only", "R9,R10"],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.doesNotMatch(out, /\? ms/, "a timer-cut row judged before the upstream close settled");
        assert.match(out, /^  PASS R9\.no-headers /m);
        assert.match(out, /^  PASS R10\.stream-idle /m);
        assert.match(out, /^  PASS R10\.idle-reset /m);
      },
    }),
    // #1195, the other half: a relay that never closes upstream after those cuts still fails all three.
    () => round("A.4 R9/R10 stream upstream never closed", {
      source: R10_TIMING_PLANT,
      relayEnv: { PLANT_R10_STREAM_CLOSE_DELAY_MS: "600000" },
      args: ["--only", "R9,R10"],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  FAIL R9\.no-headers .*the relay cut at \? ms/m);
        assert.match(out, /^  FAIL R10\.stream-idle .*at \? ms after the headers/m);
        assert.match(out, /^  FAIL R10\.idle-reset .*at \? ms after the last write/m);
      },
    }),
    () => round("A.4 R10 post-dispatch prewarmed socket early cut", {
      source: R10_TIMING_PLANT,
      relayEnv: { PLANT_R10_PREWARM_MS: "65", RELAY_ANSWER_MS: "240" },
      args: ["--only", "R10"],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  UNVERIFIED R10\.non-stream-total .*leaving the lower bound uncertified; \d+ bytes arrived$/m);
        assert.doesNotMatch(out, /^  PASS R10\.non-stream-total /m, "pre-timer socket warm time after browser dispatch must not credit an early 240 ms cut");
        assert.match(out, /^  PASS R10\.stream-idle /m);
        assert.match(out, /^  PASS R10\.idle-reset /m);
      },
    }),
    // #1320: the one round that tells the 275 ms floor from the 290 ms it replaced. The relay's timer starts 65 ms
    // after the browser's dispatch and fires 284 ms later: 349 ms in all, a valid cut. The last line it delivers was
    // written shortly before 284 ms, between the two floors: PASS at 275, lower bound uncertified at 290.
    () => round("A.4 R10 valid cut with its witness under the old floor", {
      source: R10_TIMING_PLANT,
      relayEnv: { PLANT_R10_PREWARM_MS: "65", RELAY_ANSWER_MS: "284" },
      args: ["--only", "R10"],
      verify: verifyValidCut,
    }),
    () => round("A.4 R10 long-prewarmed pooled socket valid cut", {
      source: R10_TIMING_PLANT,
      relayEnv: { PLANT_R10_EARLY_PREWARM: "1", RELAY_ANSWER_MS: "300" },
      args: ["--only", "R10,R13"],
      verify: (code, out) => {
        assert.equal(code, 1, "partial run (--only R10,R13) exits 1 while R10 and R13 subchecks pass");
        assert.match(out, /^  PASS R13\.stream-hash /m);
        assert.match(out, /^  PASS R10\.non-stream-total /m, "a pooled socket pre-warmed >2 s earlier (>850 ms fast totalMs) still drips across the cut window");
        assert.match(out, /^  PASS R10\.stream-idle /m);
        assert.match(out, /^  PASS R10\.idle-reset /m);
        assert.match(out, /^PASS R10$/m);
      },
    }),
    () => round("A.4 silence-600000", {
      relayEnv: { RELAY_SILENCE_MS: "600000" },
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  FAIL R10\.stream-idle /m, "no silence cut arrives: the stream times out instead");
        assert.match(out, /^  PASS R10\.non-stream-total /m, "the answer cut is a different timer and stays green");
        assert.match(out, /^FAIL R10$/m);
      },
    }),
    () => round("A.4 late-frame narrow", {
      source: LATE,
      args: ["--only", "R14"],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^FAIL R14$/m);
        assert.match(out, /^  FAIL R14\.headers-first /m);
        assert.match(out, /^  FAIL R14\.frame-latency /m);
        assert.match(out, /partial run \(--only R14\)/);
      },
    }),
    () => round("A.4 G3 lying exit code", {
      source: LATE,
      exe: G3_CHECK,
      args: ["--only", "R14"],
      verify: (code, out) => {
        assert.equal(code, 0, "the G3 plant forces exit 0 - the self-test must not trust it");
        assert.match(out, /^FAIL R14$/m, "the FAIL lines are still printed");
        assert.match(out, /^  FAIL R14\.frame-latency /m);
      },
    }),
    () => round("A.4 silence-50", {
      relayEnv: { RELAY_SILENCE_MS: "50" },
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  FAIL R10\.stream-idle /m, "the 50 ms silence cut fires between the frames");
        assert.match(out, /^  PASS R10\.non-stream-total /m);
        assert.match(out, /^FAIL R10$/m);
      },
    }),
    () => round("A.4 headers-cut-early", {
      relayEnv: { RELAY_HEADERS_MS: "50" },
      args: ["--only", "R9"],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["R9"], "the headers deadline is the only behavior the plant removes");
        assert.match(out, /^  FAIL R9\.no-headers the stand-in accepted and never answered; the relay cut at \d+(?:\.\d+)? ms \(expected 300 ± 10\/100\) with 504 proxy\.upstream_timeout$/m, "the relay cut at ~50 ms instead of 300 ms");
        assert.match(out, /^  PASS R9\.redirect /m);
        assert.match(out, /^  PASS R9\.port-closed /m);
      },
    }),
    // C4: the headers deadline read through the CONFIG ROUTE is a standing connection that the
    // deadline-removal plant (RELAY_HEADERS_MS=600000) cuts on the ANSWER timer (~300 ms) — the
    // config answer looks fine. The stream route never answers, so the deadline, when removed,
    // shows itself there: the client must wait the full window and the verdict must say the
    // relay never cut.
    () => round("A.4 headers-never-cut masked on the config route", {
      relayEnv: { RELAY_HEADERS_MS: "600000", RELAY_ANSWER_MS: "300" },
      args: ["--only", "R9"],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["R9"], "only the headers deadline is removed");
        assert.match(out, /^  FAIL R9\.no-headers /m);
        assert.match(out, /never cut/, "the verdict says the relay never cut, instead of green-walking past the masked route");
        assert.match(out, /^  PASS R9\.redirect /m);
        assert.match(out, /^  PASS R9\.port-closed /m);
      },
    }),
    () => round("A.4 R20 envelope correlation dropped", {
      source: R20_PLANT,
      args: ["--only", "R11,R20"],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["R20"], "only R20 may fail: the plant rewrites only the JSON answer bodies, byte for byte unless it drops the correlation_id");
        assert.match(out, /^  FAIL R20\.error-passage /m);
        assert.match(out, /correlation_id/);
        assert.match(out, /^  PASS R11\.statuses /m, "the statuses themselves are untouched");
      },
    }),
    () => round("A.4 R20 envelope extra member", {
      source: R20_EXTRA,
      args: ["--only", "R11,R20"],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["R20"], "only R20 may fail: the plant only adds an error member the stand-in did not send");
        assert.match(out, /^  FAIL R20\.error-passage /m);
        assert.match(out, /error member 'correlation_id' appeared that the stand-in did not send/);
        assert.match(out, /^  PASS R11\.statuses /m, "the statuses themselves are untouched");
      },
    }),
    () => round("A.4 R21 envelope details null", {
      source: R21_NULL,
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^FAIL R21$/m);
        assert.match(out, /^  FAIL R21\.envelope-passive /m);
        assert.match(out, /details/);
      },
    }),
    () => round("A.4 R20 doc_url changed, not removed", {
      source: C6_DOC_URL,
      args: ["--only", "R11,R20"],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["R20"], "only R20 may fail: the plant rewrites only the doc_url inside the JSON answer bodies");
        assert.match(out, /^  FAIL R20\.error-passage /m);
        assert.match(out, /error\.doc_url differs \(only removal is allowed\)/);
        assert.match(out, /^  PASS R11\.statuses /m, "the statuses themselves are untouched");
      },
    }),
    () => round("A.4 HEAD file answers invent an encoding", {
      source: C6_HEAD_ENC,
      args: ["--only", "S2,S4"],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["S2", "S4"], "the plant invents a Content-Encoding on every HEAD file answer: the 200s belong to S2, the 304 and the 404 to S4");
        assert.match(out, /^  FAIL S2\.allowed-paths /m);
        assert.match(out, /HEAD \/js\/datapipelines\.js: 200 with 0 bytes \(content-encoding gzip on an identity request\)/);
        assert.match(out, /^  FAIL S4\.conditional /m);
        assert.match(out, /HEAD: content-encoding gzip on an identity request/);
        assert.match(out, /^  FAIL S4\.upstream-404 /m);
        assert.match(out, /^  PASS S3\.file-headers /m, "the invention is browser-side only: the upstream headers stay clean");
      },
    }),
    () => round("A.4 S4 forwarded 404 without nosniff", {
      source: C6_404_NOSNIFF,
      args: ["--only", "S2,S4"],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["S4"], "only S4 may fail: the plant drops nosniff from the forwarded 404 alone");
        assert.match(out, /^  FAIL S4\.upstream-404 /m);
        assert.match(out, /no nosniff on the forwarded 404/);
        assert.match(out, /^  PASS S2\.allowed-paths /m, "the 200 file answers keep their nosniff");
      },
    }),
    () => round("A.4 R20 envelope re-serialized in reversed member order", {
      source: C6_REORDER,
      args: ["--only", "R11,R20"],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), [], "member order is not a contract: a relay that re-serializes the envelope in any order still passes");
        assert.match(out, /^  PASS R20\.error-passage /m);
        assert.match(out, /^  PASS R11\.statuses /m);
      },
    }),
    () => round("A.4 S2 file answers carry no-cache", {
      exe: S2_NOCACHE_DROP,
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1, "the stand-in's file answers lost their no-cache header - the run must not be green");
        assert.match(out, /^FAIL S2$/m);
        assert.match(out, /^  FAIL S2\.allowed-paths /m);
        assert.match(out, /cache-control/, "the failure names the missing header");
        assert.match(out, /^  PASS S4\.conditional /m, "the 304 path keeps its cache-control and stays green");
      },
    }),
    () => round("A.4 C5 scoped run forwards only the scoped routes", {
      source: TRAFFIC,
      relayEnv: { RELAY_TRAFFIC_LOG: traffic1 },
      args: ["--only", "R16"],
      verify: (code, out) => {
        assert.equal(code, 1);
        const lines = fs.readFileSync(traffic1, "utf8").split("\n").filter(Boolean);
        assert.ok(lines.length >= 2, "the scoped run must forward its own routes");
        assert.ok(lines.length <= 3, "the scoped run must forward nothing beyond the config probe and the stream");
        for (const l of lines) assert.match(l, /^(GET|POST) \/api\/v1\/dashboards\/[0-9a-f-]+\/runtime\/(config|visualizations)$/, "a scoped run must touch only the routes its scope needs");
        assert.match(lines[0], /^GET .*\/runtime\/config$/);
        assert.match(lines.at(-1), /^POST .*\/runtime\/visualizations$/);
      },
    }),
    () => round("A.4 C5 hop-restricted run forwards only runtime routes", {
      source: TRAFFIC,
      relayEnv: { RELAY_TRAFFIC_LOG: traffic2 },
      args: ["--through-hops"],
      verify: (code, out) => {
        assert.equal(code, 1);
        const lines = fs.readFileSync(traffic2, "utf8").split("\n").filter(Boolean);
        assert.ok(lines.length >= 8, "the hop-restricted run must still forward its runtime routes");
        for (const l of lines) assert.match(l, /^(GET|POST) \/api\/v1\/dashboards\//, "the hop-restricted run must not fetch client files");
        assert.doesNotMatch(lines.join("\n"), /\/js\/|\/css\/|\/vendor\//);
      },
    }),
    () => round("A.4 leaky-log", {
      source: LEAKYLOG,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^FAIL R24$/m);
        assert.match(out, /^  FAIL R24\.log-hygiene .*the key/m);
      },
    }),
    () => round("A.4 key-on-file", {
      source: KEYONFILE,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^FAIL S3$/m);
        assert.match(out, /^  FAIL S3\.file-headers /m);
        assert.match(out, /DP-API-Key sent to a public file/);
      },
    }),
    () => round("A.4 own-404", {
      source: OWN404,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["S4"], "the plant removes only the forwarding of unknown client files - only S4 may fail");
        assert.match(out, /^FAIL S4$/m);
        assert.match(out, /^  FAIL S4\.upstream-404 /m);
        assert.match(out, /the stand-in never saw the request/);
        assert.match(out, /^PASS S2$/m);
        assert.match(out, /^  PASS S4\.conditional /m);
      },
    }),
    () => round("A.4 no-retry-after", {
      source: NORETRY,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^FAIL R12$/m);
        assert.match(out, /^  FAIL R12\.pass-headers .*retry-after did not pass/m);
      },
    }),
    // C5 (D5): the heartbeat-only stream cut mid-window must FAIL the hop check — the relay's
    // upstream-idle clock resets on every heartbeat, so a cut inside the window can only be
    // the hop's (the plant stands in for one), and a MANUAL verdict would hide it. The plant
    // is scoped to the hop heartbeat's own dashboard id, so the rest of the hop evidence must
    // still pass: the FAIL is the new subcheck's, not collateral damage.
    () => round("A.4 C5 the hop heartbeat stream cut mid-window", {
      source: C5_HOP_CUT,
      args: ["--only", "H3"],
      timeoutMs: 90000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^FAIL H3$/m);
        assert.match(out, /  FAIL H3\.heartbeat-arrival .*ended after \d+ ms/);
        assert.match(out, /  FAIL H3 .*H3\.heartbeat-arrival failed/);
        assert.match(out, /^PASS R14$/m);
        assert.match(out, /^PASS R12$/m);
        assert.doesNotMatch(out, /  FAIL (?!H3)/, "nothing outside the hop verdict fails — the cut is scoped");
      },
    }),
  ];
  await pool(rounds, timedWidth(8), { signal: t.signal });
});

// Regression: the LATE plant exists to delay streaming SSE frames/heartbeats (R14/R15/R10.idle-reset/
// R17). Non-stream routes (like S2's 3 MiB /js/datapipelines.js file) carry a cumulative 300 ms
// answer timer; holding < 1 KiB TCP segments on non-stream routes made two small segments exceed
// 300 ms and truncate the file (FAIL S2.allowed-paths /js/datapipelines.js: 200).
test("A.4 late-frame plant: small chunks on a non-stream file route do not trip the answer timer, while stream chunks still delay", { timeout: 30000 }, async () => {
  await withSlots(1, async (lease) => {
    const relayPort = RELAY_PORT_BASE + lease.seq;
    const upstreamPort = EXTRA_PORT_BASE + lease.seq;
    lease.ports.push(relayPort, upstreamPort);
    await assertPortFree(relayPort, "late-frame relay");
    await assertPortFree(upstreamPort, "late-frame stub upstream");

    const fileChunks = [Buffer.alloc(400, 0x61), Buffer.alloc(400, 0x62), Buffer.alloc(400, 0x63)];
    const expectedFile = Buffer.concat(fileChunks);
    const streamPayload = Buffer.from("data: ok\n\n");

    const upstream = http.createServer((req, res) => {
      req.socket.setNoDelay(true);
      if (req.url === "/js/datapipelines.js") {
        res.writeHead(200, {
          "content-type": "text/javascript",
          "content-length": String(expectedFile.length),
          etag: "stub-js-etag",
          "cache-control": "no-cache",
        });
        res.flushHeaders();
        (async () => {
          for (let i = 0; i < fileChunks.length; i++) {
            if (res.destroyed) return;
            res.write(fileChunks[i]);
            if (i + 1 < fileChunks.length) await delay(60);
          }
          if (!res.destroyed) res.end();
        })();
        return;
      }
      if (req.url === "/api/v1/dashboards/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa01/runtime/visualizations") {
        req.resume();
        res.writeHead(200, { "content-type": "text/event-stream" });
        res.flushHeaders();
        res.end(streamPayload);
        return;
      }
      res.writeHead(404);
      res.end();
    });
    await new Promise((resolve, reject) => {
      upstream.once("error", reject);
      upstream.listen(upstreamPort, "127.0.0.1", resolve);
    });
    try {
      const log = path.join(TMP, "late-frame-scope-relay.log");
      try { fs.unlinkSync(log); } catch { /* fresh */ }
      const relay = await spawnRelay(LATE, fastEnv(relayPort, upstreamPort, { RELAY_ANSWER_MS: "300" }), log, "late-frame scope");
      lease.children.push(relay.child);

      // 1. Non-stream file route delivered in three 400-byte (< 1 KiB) chunks must arrive whole
      //    without tripping the 300 ms non-stream answer timer.
      const fileRes = await new Promise((resolve, reject) => {
        const req = http.get({ host: "127.0.0.1", port: relayPort, path: "/js/datapipelines.js" }, (res) => {
          const parts = [];
          let ended = "unknown";
          res.on("data", (d) => parts.push(d));
          res.on("end", () => { ended = "end"; resolve({ status: res.statusCode, body: Buffer.concat(parts), ended }); });
          res.on("error", (err) => resolve({ status: res.statusCode, body: Buffer.concat(parts), ended: `error:${err.message}` }));
          res.on("aborted", () => resolve({ status: res.statusCode, body: Buffer.concat(parts), ended: "aborted" }));
        });
        req.on("error", reject);
      });
      assert.equal(fileRes.status, 200, `file route status (ended=${fileRes.ended})`);
      assert.equal(fileRes.ended, "end", "file route must end cleanly, not be cut by the answer timer");
      assert.equal(Buffer.compare(fileRes.body, expectedFile), 0, `file route body complete (${fileRes.body.length} of ${expectedFile.length} bytes)`);

      // 2. Streaming route (< 1 KiB SSE frame) must still incur the 160 ms plant hold.
      const streamRes = await new Promise((resolve, reject) => {
        let tHeaders = null;
        let tFirst = null;
        const req = http.request({
          host: "127.0.0.1",
          port: relayPort,
          method: "POST",
          path: "/api/v1/dashboards/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa01/runtime/visualizations",
          headers: { "x-example-user": "person-1", "content-type": "application/json", "content-length": "2" },
        }, (res) => {
          tHeaders = performance.now();
          const parts = [];
          res.on("data", (d) => {
            if (tFirst === null) tFirst = performance.now();
            parts.push(d);
          });
          res.on("end", () => resolve({ status: res.statusCode, body: Buffer.concat(parts), delayMs: tFirst === null ? null : tFirst - tHeaders }));
          res.on("error", reject);
        });
        req.on("error", reject);
        req.end("{}");
      });
      assert.equal(streamRes.status, 200);
      assert.equal(Buffer.compare(streamRes.body, streamPayload), 0);
      assert.ok(streamRes.delayMs !== null && streamRes.delayMs >= 140, `stream chunk must still be held ~160 ms (observed ${streamRes.delayMs} ms)`);
    } finally {
      upstream.closeAllConnections();
      await new Promise((resolve) => upstream.close(() => resolve()));
    }
  });
});

// ------------------------------------------------------------------------------------------------ C2 the report's own integrity

test("C2 a missing or doubled subcheck makes the run refuse to be complete", { timeout: 90000 }, async (t) => {
  const rounds = [
    // A mandatory subcheck that never records: the checker owes it a verdict, so the run must
    // be INCOMPLETE, not quietly green. The round runs UNSCOPED because a scoped run marks an
    // absent sub "scoped out" - only a complete run can owe one.
    () => round("C2 missing mandatory sub", {
      exe: C2_MISSING,
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  SKIP R23\.abort-open-stream this mandatory subcheck never ran — the checker owes it; please report$/m);
        assert.match(out, /R23\.abort-open-stream never ran \(a complete verdict requires it\)/);
        assert.deepEqual(failLines(out), [], "the missing sub is an incompleteness, not a FAIL");
        assert.match(out, /^SKIP R23$/m, "the rule the sub belongs to is not judged green either");
        assert.match(out, /, 0 FAIL, /);
      },
    }),
    // The same sub recorded twice: an internal checker bug, reported as one, in any run - even
    // a scoped one that has nothing to say about R23.
    () => round("C2 doubled sub", {
      exe: C2_DUP,
      args: ["--only", "R1"],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  PASS R1\.config /m, "the doubled sub still records its real verdict");
        assert.match(out, /internal: R1\.config was recorded 2 times — a checker bug, please report it/);
        assert.deepEqual(failLines(out), [], "a doubled sub is not a FAIL either");
      },
    }),
    // A sub recorded under the wrong rule: the verdict the run owes cannot be presented where it
    // belongs, so the run refuses to be complete — unscoped, like the missing-sub round.
    () => round("C2 sub recorded under the wrong rule", {
      exe: C2_WRONGRULE,
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /internal: S2\.allowed-paths was recorded under rule S3 — a checker bug, please report it/);
        assert.deepEqual(failLines(out), [], "a misfiled sub is an incompleteness, not a FAIL");
        assert.match(out, /INCOMPLETE/);
      },
    }),
  ];
  await pool(rounds, 3, { signal: t.signal });
});

// #1124, R7: the end user's id is fixture-owned (the owner's amendment to #1121, inherited by
// #1124). The tool sends no DP-End-User-Id and no end_user_id, and judges none: it prints ONE row,
// R7.end-user, MANUAL on every run, naming each example's own tests. T1 the reference, human; T2
// the same row in the JSON; T3 a relay that forwards the browser's header and one that sends one
// fixed id get exactly the reference's R7 rows — the tool does not judge this, and says whose it
// is; T4 a complete fast round with ONE sign-in names no identity row and no second sign-in in its
// incomplete reasons. The two short reports print the row too (#1124 r3): E-2 the connect probe's
// JSON (E-1, its human twin, is in the R9 probe test's "probe in window"), E-3 and E-4 the early
// stop at a 401 with no sign-in given, human and JSON; E-5 the row is one in every report.
const END_USER_LINE = '  if (endUser !== null) headers["dp-end-user-id"] = endUser;';
const R7_END_USER_TEXT = "on every one of the four routes the relay sends the signed-in person's own id, taken from its own sign-in " +
  "record — never anything the browser sent, and none when nobody is signed in; this tool sends no end user's id and did not " +
  "check this — each relay's own tests do: for the Node example modules/web/src/test/js/dashboard-proxy.test.mjs, for the " +
  "Spring example examples/dashboard-relay-spring/src/test/kotlin/com/example/dashboardrelay/EndUserIdentityTest.kt; for " +
  "another relay, that relay's own tests or a person";
const r7HumanRows = (out) => out.split("\n").filter((l) => /^ {2}\S+ R7\.\S+ /.test(l))
  .map((l) => { const m = l.match(/^ {2}(\S+) (R7\.\S+) (.*)$/); return { id: m[2], status: m[1], text: m[3] }; });
const r7JsonRows = (stdout, name) => {
  const j = parseJson(stdout, name);
  return j.rules.find((r) => r.rule === "R7").subchecks.map((x) => ({ id: x.id, status: x.status, text: x.text }));
};
const END_USER_FORWARDED = surgery("end-user-forwarded", END_USER_LINE, '  headers["dp-end-user-id"] = req.headers["dp-end-user-id"] || endUser;');
const END_USER_FIXED = surgery("end-user-fixed", END_USER_LINE, '  if (endUser !== null) headers["dp-end-user-id"] = "everyone";');
test("#1124 R7 the end user's id is MANUAL on every run: the tool neither sends nor judges it (T1-T4, E-2 to E-5)", { timeout: 240000 }, async (t) => {
  const forwarded = END_USER_FORWARDED;
  const fixed = END_USER_FIXED;
  const seen = {};
  const human = (key, source) => () => round(`1124 ${key} human`, {
    source,
    args: ["--only", "R7"],
    verify: (code, out) => {
      assert.equal(code, 1, "--only is a partial run");
      assert.doesNotMatch(out, /R7\.end-user-/, "no automatic identity row");
      assert.match(out, /^ {2}PASS R7\.closed-set /m);
      assert.ok(out.includes(`  MANUAL R7.end-user ${R7_END_USER_TEXT}\n`), "the one MANUAL row with its sentence");
      assert.doesNotMatch(out, /judged in R7|is judged/, "the closed-set sentence judges no end user's id");
      seen[`${key} human`] = r7HumanRows(out);
    },
  });
  const json = (key, source) => () => round(`1124 ${key} json`, {
    source,
    args: ["--only", "R7", "--json"],
    verify: (code, out, ctx) => {
      assert.equal(code, 1);
      assert.doesNotMatch(ctx.stdout, /R7\.end-user-/);
      seen[`${key} json`] = r7JsonRows(ctx.stdout, `1124 ${key} json`);
    },
  });
  const rounds = [
    human("reference", PROXY_REF), json("reference", PROXY_REF),
    human("forwarded", forwarded), json("forwarded", forwarded),
    human("fixed", fixed), json("fixed", fixed),
    () => round("1124 T4 one sign-in, complete fast round", {
      args: ["--json"],
      timeoutMs: 60000,
      verify: (code, out, ctx) => {
        const j = parseJson(ctx.stdout, "1124 T4");
        assert.equal(j.partial, false, "a complete round");
        assert.equal(code, j.exit_code);
        const identity = j.incomplete_reasons.filter((r) => /end.user|second.sign.in|identity/i.test(r));
        assert.deepEqual(identity, [], `no incomplete reason names an identity row or a second sign-in: ${JSON.stringify(j.incomplete_reasons)}`);
        const row = j.rules.find((r) => r.rule === "R7").subchecks.find((x) => x.id === "R7.end-user");
        assert.deepEqual(row && { status: row.status, text: row.text }, { status: "MANUAL", text: R7_END_USER_TEXT });
        seen["complete json"] = [row];
      },
    }),
    // E-2: the connect probe's own universe, --json, the unmodified tool (its human twin is E-1,
    // the R9 test's "probe in window"). R7 holds exactly the one MANUAL row; the probe's exit and
    // its single incomplete reason are as before.
    async () => {
      await withSlots(1, async (lease) => {
        const p = EXTRA_PORT_BASE + lease.seq;
        lease.ports.push(p);
        await assertPortFree(p, "pending fixture");
        const obs = makeObsDir("1124-probe-json", { schedule: [{ case: "R9.connect-timer" }] });
        await round("1124 E-2 probe json", {
          source: INSTRUMENTED,
          relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
          args: ["--expect-pending-connect", String(p), "--json", "--observations", obs.dir, "--relay-build", BUILD],
          timeoutMs: 30000,
          verify: (code, out, ctx) => {
            const j = parseJson(ctx.stdout, "1124 E-2");
            assert.equal(code, 1, "E-2: the probe still exits 1");
            assert.equal(j.exit_code, 1);
            assert.deepEqual(j.incomplete_reasons, ["the run stopped after the connect-deadline probe (--expect-pending-connect)"], "E-2: the probe's one reason, nothing added");
            assert.equal(j.rules.find((r) => r.rule === "R9").subchecks.find((x) => x.id === "R9.connect-timer").status, "PASS");
            seen["probe json"] = r7JsonRows(ctx.stdout, "1124 E-2");
            assert.deepEqual(seen["probe json"], [{ id: "R7.end-user", status: "MANUAL", text: R7_END_USER_TEXT }], "E-2: R7 has exactly the one MANUAL row");
          },
        });
      });
    },
    // E-3 / E-4: the early stop — the reference relay requires a sign-in, the tool is given none,
    // the config route answers 401 and the run ends there. The obligation is printed all the same.
    () => round("1124 E-3 early stop human", {
      signIn: false,
      verify: (code, out) => {
        assert.equal(code, 1, "E-3: the early stop is honestly incomplete");
        assert.match(out, /^SKIP R3$/m, "E-3: SKIP R3");
        assert.match(out, /^MANUAL R7$/m, "E-3: the R7 line holds only the MANUAL row");
        seen["early human"] = r7HumanRows(out);
        assert.deepEqual(seen["early human"], [{ id: "R7.end-user", status: "MANUAL", text: R7_END_USER_TEXT }], "E-3: one MANUAL R7.end-user line with its sentence");
        assert.match(out, /^RESULT: .* — INCOMPLETE: R3 could not be checked \(no sign-in given and the relay answers 401\)$/m, "E-3: the one reason");
      },
    }),
    () => round("1124 E-4 early stop json", {
      signIn: false,
      args: ["--json"],
      verify: (code, out, ctx) => {
        const j = parseJson(ctx.stdout, "1124 E-4");
        assert.equal(code, 1);
        assert.equal(j.exit_code, 1);
        assert.deepEqual(j.incomplete_reasons, ["R3 could not be checked (no sign-in given and the relay answers 401)"], "E-4: the one reason");
        seen["early json"] = r7JsonRows(ctx.stdout, "1124 E-4");
        assert.deepEqual(seen["early json"], [{ id: "R7.end-user", status: "MANUAL", text: R7_END_USER_TEXT }], "E-4: R7 has exactly the one MANUAL row");
      },
    }),
  ];
  await pool(rounds, 4, { signal: t.signal });
  // T1/T2: the reference's row, the same in both forms.
  const reference = seen["reference human"];
  assert.ok(reference && reference.length >= 2, "the reference's R7 rows were read");
  assert.deepEqual(reference.find((r) => r.id === "R7.end-user"), { id: "R7.end-user", status: "MANUAL", text: R7_END_USER_TEXT });
  assert.deepEqual(seen["reference json"], reference, "T2: the JSON carries the human page's R7 rows");
  // T3: neither copy changes a single R7 row, in either form.
  for (const key of ["forwarded human", "forwarded json", "fixed human", "fixed json"]) {
    assert.deepEqual(seen[key], reference, `T3 ${key}: the tool does not judge the end user's id`);
  }
  // E-5: the row's id, status and text are one in every report — the complete run (T1, T2, T4),
  // the connect probe (E-2 here; E-1, its human twin, asserts the same constant in the R9 test)
  // and the early stop (E-3, E-4).
  const row = reference.find((r) => r.id === "R7.end-user");
  for (const key of ["reference json", "complete json", "probe json", "early human", "early json"]) {
    assert.deepEqual(seen[key].find((r) => r.id === "R7.end-user"), row, `E-5 ${key}: the same R7.end-user row`);
  }
});

// C2: the matrix — every id a complete run owes, in every configuration that owes it: the
// ordinary ids (fast, files-on, no-origin, no-observation), the observation-gated rows
// (mandatory only in a run that claimed the observation round), the full profile's TLS row,
// the full profile's connect-timer row (the r4 review's C2 correction: an ordinary full run
// owes the connect row too — without the probe it records honestly as UNVERIFIED, and the
// report's central did-not-pass loop must carry that into the incompleteness), and the
// connect-deadline probe's own single-row universe. The r3/r4 reviews demanded the exact
// crossing — each enabled ID × each outcome, in the human page, the JSON, and the process
// exit — so every id is crossed with the complete mode set: omitted (the checker owes it a
// verdict), altered through every forbidden outcome (a complete verdict cannot sit on a
// non-PASS row), recorded twice and recorded under the wrong rule (internal bugs), each
// round run twice — once for the human page, once through --json for the program reading it.
// The ordinary rounds are SCOPED (--only the sub's rule) so each round is its own small
// verdict: a sub that goes missing while its exchange ran is reported "never ran", which is
// the central rejection this matrix proves. R24 rides no exchange (its region runs whenever
// --log is given), so its rounds are unscoped.
test("C2 the matrix: every mandatory subcheck is owed its verdict and its pass", { timeout: 9 * 60 * 1000 }, async (t) => {
  const ids = [
    ["R1", "R1.config"], ["R1", "R1.parameters"], ["R1", "R1.abort"], ["R1", "R1.visualizations"],
    ["R6", "R6.headers"], ["R6", "R6.bodies"],
    ["R7", "R7.closed-set"],
    ["R8", "R8.at-limit-declared"], ["R8", "R8.at-limit-chunked"],
    ["R9", "R9.redirect"], ["R9", "R9.no-headers"], ["R9", "R9.port-closed"],
    ["R10", "R10.non-stream-total"], ["R10", "R10.stream-idle"], ["R10", "R10.idle-reset"],
    ["R11", "R11.statuses"],
    ["R12", "R12.pass-headers"], ["R12", "R12.set-headers"], ["R12", "R12.forbidden-absent"],
    ["R13", "R13.stream-hash"],
    ["R14", "R14.headers-first"], ["R14", "R14.frame-latency"],
    ["R15", "R15.report"],
    ["R16", "R16"], ["R16", "R16.heartbeat-arrival"],
    ["R17", "R17.upstream-break"], ["R17", "R17.normal-end"],
    ["R18", "R18.backpressure"], ["R18", "R18.ordered-completion"],
    ["R20", "R20.error-passage"],
    ["R21", "R21.envelope-passive"],
    ["R23", "R23.abort-open-stream"],
    ["R24", "R24.log-hygiene"],
    ["S2", "S2.allowed-paths"], ["S3", "S3.file-headers"],
    ["S4", "S4.conditional"], ["S4", "S4.upstream-404"],
    ["S5", "S5.completeness"],
  ];
  const rx = (s) => s.replace(/\./g, "\\.");
  // every forbidden outcome a mandatory row can carry, plus the two report-integrity plants:
  // together the complete mode set the r3/r4 reviews demanded, crossed over every id.
  const ALTER_STATUS = { alter: "UNVERIFIED", "alter-fail": "FAIL", "alter-skip": "SKIP", "alter-manual": "MANUAL" };
  const MODES = ["omit", "alter", "alter-fail", "alter-skip", "alter-manual", "double", "wrongrule"];
  const verifyMatrix = (id, mode) => (code, out) => {
    if (mode === "omit") {
      assert.equal(code, 1, `${id}: a run missing a mandatory subcheck must refuse to be complete`);
      assert.match(out, new RegExp(`^  SKIP ${rx(id)} this mandatory subcheck never ran — the checker owes it; please report$`, "m"), `${id}: the row says the checker owes it`);
      assert.match(out, new RegExp(`${rx(id)} never ran \\(a complete verdict requires it\\)`), `${id}: the incompleteness names it`);
    } else if (mode === "double") {
      assert.equal(code, 1, `${id}: a sub recorded twice must refuse to be complete`);
      assert.match(out, new RegExp(`internal: ${rx(id)} was recorded 2 times — a checker bug, please report it`), `${id}: the doubled sub is reported as the internal bug it is`);
    } else if (mode === "wrongrule") {
      assert.equal(code, 1, `${id}: a sub recorded under the wrong rule must refuse to be complete`);
      assert.match(out, new RegExp(`internal: ${rx(id)} was recorded under rule (?:R1|R6) — a checker bug, please report it`), `${id}: the mis-ruled sub is reported as the internal bug it is`);
    } else {
      const status = ALTER_STATUS[mode];
      assert.equal(code, 1, `${id}: a run whose mandatory subcheck did not pass must refuse to be complete`);
      assert.match(out, new RegExp(`^  ${status} ${rx(id)} `, "m"), `${id}: the altered row is shown as it was recorded`);
      assert.match(out, new RegExp(`${rx(id)} did not pass \\(${status}\\) — a complete verdict requires it`), `${id}: the incompleteness names it`);
    }
  };
  // the JSON twin: the same planted run through --json — the refusal must be legible to a
  // program (exit_code 1 and the named reason), not only on the human page.
  const matrixJsonFragment = (id, mode) =>
    mode === "omit" ? `${id} never ran`
      : mode === "double" ? `${id} was recorded 2 times`
        : mode === "wrongrule" ? `${id} was recorded under rule`
          : `${id} did not pass (${ALTER_STATUS[mode]})`;
  const verifyMatrixJson = (id, mode) => (code, out, ctx) => {
    assert.equal(code, 1, `${id} ${mode} json: the process exit is the refusal a script would see`);
    const j = parseJson(ctx.stdout, `C2 matrix ${mode} ${id} json`);
    assert.equal(j.exit_code, 1, `${id} ${mode} json: the JSON's own exit_code must agree with the process exit`);
    assert.ok(j.incomplete_reasons.some((r) => r.includes(matrixJsonFragment(id, mode))), `${id} ${mode} json: the reason must be named: ${JSON.stringify(j.incomplete_reasons)}`);
  };
  const started = []; // the name of every round this matrix started, in start order
  const c2Round = (name, options) => {
    started.push(name);
    return round(name, { ...options, signal: t.signal });
  };
  const c2RoundWithExtraPort = (name, buildOptions) => {
    started.push(name);
    return roundWithExtraPort(name, (p) => ({ ...buildOptions(p), signal: t.signal }));
  };
  const rounds = [];
  // #1320: two rounds owe exit 0 on a complete run, timers included: the two files-off ones. The hosted runner
  // failed the origin one inside the pool of six, so on a small host that one runs alone after the pool.
  const afterPool = [];
  for (const [rule, id] of ids) {
    const args = rule === "R24" ? [] : ["--only", rule];
    for (const mode of MODES) {
      rounds.push(() => c2Round(`C2 matrix ${mode} ${id}`, {
        exe: C2_MATRIX,
        args,
        checkEnv: { RELAY_CHECK_C2_TARGET: id, RELAY_CHECK_C2_MODE: mode },
        timeoutMs: 60000,
        verify: verifyMatrix(id, mode),
      }));
      rounds.push(() => c2Round(`C2 matrix ${mode} ${id} json`, {
        exe: C2_MATRIX,
        args: [...args, "--json"],
        checkEnv: { RELAY_CHECK_C2_TARGET: id, RELAY_CHECK_C2_MODE: mode },
        timeoutMs: 60000,
        verify: verifyMatrixJson(id, mode),
      }));
    }
  }

  // ---- the observation-gated rows: mandatory only in a run that claimed the observation
  // round. R18.retained/R18.release are owed then whatever the relay serves; S5.pause-resume
  // additionally only while the relay hosts the client's files — the files-off round below
  // pins that gate. Each row gets every mode, against an instrumented relay whose records the
  // checker can judge (the A.1 round proves the un-planted baseline passes).
  for (const [rule, id, schedule] of [
    ["R18", "R18.retained", OBS_SCHEDULE_R18],
    ["R18", "R18.release", OBS_SCHEDULE_R18],
    ["S5", "S5.pause-resume", [{ case: "S5.pause-resume" }]],
  ]) {
    for (const mode of MODES) {
      rounds.push(async () => {
        const obs = makeObsDir(`matrix-${id}-${mode}`, { schedule });
        await c2Round(`C2 matrix ${mode} ${id}`, {
          exe: C2_MATRIX,
          source: INSTRUMENTED,
          relayEnv: obsEnv(obs.dir, obs.runId),
          args: ["--only", rule, "--observations", obs.dir, "--relay-build", BUILD],
          checkEnv: { RELAY_CHECK_C2_TARGET: id, RELAY_CHECK_C2_MODE: mode },
          timeoutMs: 60000,
          verify: verifyMatrix(id, mode),
        });
      });
      rounds.push(async () => {
        const obs = makeObsDir(`matrix-${id}-${mode}-json`, { schedule });
        await c2Round(`C2 matrix ${mode} ${id} json`, {
          exe: C2_MATRIX,
          source: INSTRUMENTED,
          relayEnv: obsEnv(obs.dir, obs.runId),
          args: ["--only", rule, "--json", "--observations", obs.dir, "--relay-build", BUILD],
          checkEnv: { RELAY_CHECK_C2_TARGET: id, RELAY_CHECK_C2_MODE: mode },
          timeoutMs: 60000,
          verify: verifyMatrixJson(id, mode),
        });
      });
    }
  }

  // ---- the files gate: a relay that serves no client files owes no file-pause observation.
  // The manifest promises only the stream cases, and a complete verdict must not demand
  // S5.pause-resume — a files-off relay can never satisfy it (the round-3 inventory did).
  {
    const obs = makeObsDir("matrix-files-off", { schedule: OBS_SCHEDULE_R18 });
    rounds.push(() => c2Round("C2 matrix files-off owes no S5.pause-resume", {
      source: INSTRUMENTED,
      relayEnv: { ...obsEnv(obs.dir, obs.runId), RELAY_CLIENT_FILES: "off" },
      args: ["--observations", obs.dir, "--relay-build", BUILD, "--second-sign-in-header", "X-Example-User: person-2"],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 0, "a clean files-off instrumented run whose manifest promises only the stream cases must be complete");
        assert.match(out, /^  PASS R18\.retained /m);
        assert.match(out, /^  PASS R18\.release /m);
        assert.doesNotMatch(out, /S5\.pause-resume/, "the run must not owe a file observation it cannot run");
      },
    }));
  }

  // ---- the connect-deadline probe: its own universe, owing exactly R9.connect-timer. The
  // rounds host the pending fixture like the R9 test's in-window round; the plant withholds
  // or alters the one row that universe exists to produce.
  for (const mode of MODES) {
    rounds.push(async () => {
      const obs = makeObsDir(`matrix-probe-${mode}`, { schedule: [{ case: "R9.connect-timer" }] });
      await c2RoundWithExtraPort(`C2 matrix ${mode} R9.connect-timer`, (p) => ({
        exe: C2_MATRIX,
        source: INSTRUMENTED,
        relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
        args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
        checkEnv: { RELAY_CHECK_C2_TARGET: "R9.connect-timer", RELAY_CHECK_C2_MODE: mode },
        timeoutMs: 30000,
        verify: verifyMatrix("R9.connect-timer", mode),
      }));
    });
    rounds.push(async () => {
      const obs = makeObsDir(`matrix-probe-${mode}-json`, { schedule: [{ case: "R9.connect-timer" }] });
      await c2RoundWithExtraPort(`C2 matrix ${mode} R9.connect-timer json`, (p) => ({
        exe: C2_MATRIX,
        source: INSTRUMENTED,
        relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
        args: ["--expect-pending-connect", String(p), "--json", "--observations", obs.dir, "--relay-build", BUILD],
        checkEnv: { RELAY_CHECK_C2_TARGET: "R9.connect-timer", RELAY_CHECK_C2_MODE: mode },
        timeoutMs: 30000,
        verify: verifyMatrixJson("R9.connect-timer", mode),
      }));
    });
  }

  // ---- the full profile's TLS row: mandatory only in a full-profile run, judged from the
  // relay's TLS handshake observation records against the check's own trusted/untrusted
  // pair (shared cached throwaway certificates — never committed, and never regenerating
  // synchronously via execFileSync while concurrent rounds are forwarding relay stdout).
  const { cert, key, certB, keyB } = tlsCerts();
  for (const mode of MODES) {
    rounds.push(async () => {
      const obs = makeObsDir(`matrix-tls-${mode}`);
      await c2Round(`C2 matrix ${mode} R9.tls`, {
        exe: C2_MATRIX,
        source: INSTRUMENTED,
        relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
        args: ["--only", "R9", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
        checkEnv: { RELAY_CHECK_PROFILE: "full", RELAY_CHECK_C2_TARGET: "R9.tls", RELAY_CHECK_C2_MODE: mode },
        timeoutMs: 60000,
        verify: verifyMatrix("R9.tls", mode),
      });
    });
    rounds.push(async () => {
      const obs = makeObsDir(`matrix-tls-${mode}-json`);
      await c2Round(`C2 matrix ${mode} R9.tls json`, {
        exe: C2_MATRIX,
        source: INSTRUMENTED,
        relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
        args: ["--only", "R9", "--json", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
        checkEnv: { RELAY_CHECK_PROFILE: "full", RELAY_CHECK_C2_TARGET: "R9.tls", RELAY_CHECK_C2_MODE: mode },
        timeoutMs: 60000,
        verify: verifyMatrixJson("R9.tls", mode),
      });
    });
  }
  // ---- the full profile's connect row: an ordinary full-profile run — no probe — owes
  // R9.connect-timer a verdict too. The row records honestly as UNVERIFIED (the dial ceiling
  // is not visible without the probe), and the report's central did-not-pass loop must carry
  // that nonpassing row into the incompleteness: the r4 review's C2 correction, "it must not
  // silently lose a required ID". The round shape mirrors the TLS rows (full profile,
  // observations, the TLS pair) so R9.tls judges PASS beside it and the connect row is the
  // one row the plant withholds or breaks.
  for (const mode of MODES) {
    rounds.push(async () => {
      const obs = makeObsDir(`matrix-full-connect-${mode}`);
      await c2Round(`C2 matrix full-connect ${mode} R9.connect-timer`, {
        exe: C2_MATRIX,
        source: INSTRUMENTED,
        relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
        args: ["--only", "R9", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
        checkEnv: { RELAY_CHECK_PROFILE: "full", RELAY_CHECK_C2_TARGET: "R9.connect-timer", RELAY_CHECK_C2_MODE: mode },
        timeoutMs: 60000,
        verify: verifyMatrix("R9.connect-timer", mode),
      });
    });
    rounds.push(async () => {
      const obs = makeObsDir(`matrix-full-connect-${mode}-json`);
      await c2Round(`C2 matrix full-connect ${mode} R9.connect-timer json`, {
        exe: C2_MATRIX,
        source: INSTRUMENTED,
        relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
        args: ["--only", "R9", "--json", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
        checkEnv: { RELAY_CHECK_PROFILE: "full", RELAY_CHECK_C2_TARGET: "R9.connect-timer", RELAY_CHECK_C2_MODE: mode },
        timeoutMs: 60000,
        verify: verifyMatrixJson("R9.connect-timer", mode),
      });
    });
  }
  // ---- the origin profile: R25's three rows are mandatory the moment --origin is given, and
  // the r5 matrix never enabled it — the rows had no rounds at all. The plant withholds or
  // breaks each in turn like every other mandatory row; the relay allows the origin so the
  // un-planted rows sit at PASS (the baseline round pins that — a relay that stops answering
  // the preflight or the real answers turns it red). `--only R25` scopes every other rule out
  // as an honest SKIP, so the R25 rows are the only ones this run owes.
  const ORIGIN = "https://app.example.test";
  for (const [rule, id] of [
    ["R25", "R25.preflight"],
    ["R25", "R25.real-answers"],
    ["R25", "R25.wildcard-credentials"],
  ]) {
    for (const mode of MODES) {
      rounds.push(() => c2Round(`C2 matrix ${mode} ${id}`, {
        exe: C2_MATRIX,
        relayEnv: { RELAY_ALLOWED_ORIGIN: ORIGIN },
        args: ["--only", "R25", "--origin", ORIGIN],
        checkEnv: { RELAY_CHECK_C2_TARGET: id, RELAY_CHECK_C2_MODE: mode },
        timeoutMs: 60000,
        verify: verifyMatrix(id, mode),
      }));
      rounds.push(() => c2Round(`C2 matrix ${mode} ${id} json`, {
        exe: C2_MATRIX,
        relayEnv: { RELAY_ALLOWED_ORIGIN: ORIGIN },
        args: ["--only", "R25", "--origin", ORIGIN, "--json"],
        checkEnv: { RELAY_CHECK_C2_TARGET: id, RELAY_CHECK_C2_MODE: mode },
        timeoutMs: 60000,
        verify: verifyMatrixJson(id, mode),
      }));
    }
  }
  // the un-planted baseline in the planted round's own shape: the three rows record PASS
  // against the reference relay, and the partial run's only incompleteness is its own scope.
  rounds.push(() => c2Round("C2 matrix origin baseline", {
    relayEnv: { RELAY_ALLOWED_ORIGIN: ORIGIN },
    args: ["--only", "R25", "--origin", ORIGIN],
    timeoutMs: 60000,
    verify: (code, out) => {
      assert.equal(code, 1, "a partial run is incomplete by its own scope and nothing else");
      assert.match(out, /^  PASS R25\.preflight /m);
      assert.match(out, /^  PASS R25\.real-answers /m);
      assert.match(out, /^  PASS R25\.wildcard-credentials /m);
      assert.match(out, /— INCOMPLETE: partial run \(--only R25\)$/m);
    },
  }));
  // and a complete one: the optional-files gate preserved under the origin profile — a
  // files-off instrumented run that allows the origin is complete, owes no file observation,
  // and its three R25 rows sit at PASS beside the R18 pair.
  (SMALL_HOST ? afterPool : rounds).push(async () => {
    const obs = makeObsDir("matrix-origin-files-off", { schedule: OBS_SCHEDULE_R18 });
    await c2Round("C2 matrix origin files-off completes", {
      source: INSTRUMENTED,
      relayEnv: { ...obsEnv(obs.dir, obs.runId), RELAY_CLIENT_FILES: "off", RELAY_ALLOWED_ORIGIN: ORIGIN },
      args: ["--observations", obs.dir, "--relay-build", BUILD, "--origin", ORIGIN, "--second-sign-in-header", "X-Example-User: person-2"],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 0, "a clean files-off instrumented run with the origin profile must be complete");
        assert.match(out, /^  PASS R18\.retained /m);
        assert.match(out, /^  PASS R18\.release /m);
        assert.match(out, /^  PASS R25\.preflight /m);
        assert.match(out, /^  PASS R25\.real-answers /m);
        assert.match(out, /^  PASS R25\.wildcard-credentials /m);
        assert.doesNotMatch(out, /S5\.pause-resume/, "the run must not owe a file observation it cannot run");
      },
    });
  });
  // an outcome outside the five the report defines is an internal bug, reported as one
  rounds.push(() => c2Round("C2 matrix invalid outcome", {
    exe: C2_MATRIX,
    args: ["--only", "R13"],
    checkEnv: { RELAY_CHECK_C2_TARGET: "R13.stream-hash", RELAY_CHECK_C2_MODE: "invalid" },
    timeoutMs: 60000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /R13\.stream-hash recorded an invalid outcome \(GARBAGE\) — a checker bug, please report it/);
    },
  }));
  // the twins above prove every rejection through --json already; these two extra JSON
  // rounds pin what the twins do not: the refusal's rule-level drag — an altered subcheck
  // pulls its rule's own verdict off green (or onto FAIL), so a program reading the JSON
  // cannot take the run as passing at the rule level either.
  rounds.push(() => c2Round("C2 matrix alter json", {
    exe: C2_MATRIX,
    args: ["--only", "R16", "--json"],
    checkEnv: { RELAY_CHECK_C2_TARGET: "R16.heartbeat-arrival", RELAY_CHECK_C2_MODE: "alter" },
    timeoutMs: 60000,
    verify: (code, out, ctx) => {
      assert.equal(code, 1);
      const j = parseJson(ctx.stdout, "C2 matrix alter json");
      assert.equal(j.exit_code, 1);
      assert.ok(j.incomplete_reasons.some((r) => r.includes("R16.heartbeat-arrival did not pass")), JSON.stringify(j.incomplete_reasons));
      assert.equal(j.rules.find((r) => r.rule === "R16").status, "SKIP", "an altered sub drags its rule off green");
    },
  }));
  rounds.push(async () => {
    const obs = makeObsDir("matrix-json-obs", { schedule: OBS_SCHEDULE_R18 });
    await c2Round("C2 matrix obs alter json", {
      exe: C2_MATRIX,
      source: INSTRUMENTED,
      relayEnv: obsEnv(obs.dir, obs.runId),
      args: ["--only", "R18", "--json", "--observations", obs.dir, "--relay-build", BUILD],
      checkEnv: { RELAY_CHECK_C2_TARGET: "R18.retained", RELAY_CHECK_C2_MODE: "alter-fail" },
      timeoutMs: 60000,
      verify: (code, out, ctx) => {
        assert.equal(code, 1);
        const j = parseJson(ctx.stdout, "C2 matrix obs alter json");
        assert.equal(j.exit_code, 1);
        assert.ok(j.incomplete_reasons.some((r) => r.includes("R18.retained did not pass (FAIL)")), JSON.stringify(j.incomplete_reasons));
        assert.equal(j.rules.find((r) => r.rule === "R18").status, "FAIL", "an altered FAIL row fails its rule too");
      },
    });
  });
  assert.equal(rounds.length + afterPool.length, 664, `C2 matrix expected 664 rounds, got ${rounds.length} in the pool and ${afterPool.length} after it`);
  await pool(rounds, OVERLAP_C2_AND_H3 ? 14 : 6, { signal: t.signal });
  const startedInPool = started.length;
  await pool(afterPool, 1, { signal: t.signal });
  // judged by the names that were started: the lists' lengths cannot tell which round each one holds
  const ranAlone = started.slice(startedInPool);
  const owedAlone = SMALL_HOST ? ["C2 matrix origin files-off completes"] : [];
  assert.deepEqual(ranAlone, owedAlone, `C2 matrix: the rounds that ran alone after the pool were ${JSON.stringify(ranAlone)}, expected ${JSON.stringify(owedAlone)}`);
  for (const name of ["C2 matrix files-off owes no S5.pause-resume", "C2 matrix origin files-off completes"]) {
    const times = started.filter((n) => n === name).length;
    assert.equal(times, 1, `C2 matrix: "${name}" was started ${times} times, expected once`);
  }
  if (ranAlone.length > 0) t.diagnostic(`${ranAlone.join(", ")} ran alone after the pool of ${rounds.length} rounds`);
});

// H3 stays MANUAL under --through-hops: runs beside C2's matrix on capable hosts so its 90 s
// production heartbeat wait overlaps with the matrix instead of adding serial tail, and runs
// its three independent rounds concurrently so the two fast 3 s checks overlap the 90 s check.
test("H3: the hop verdict stays MANUAL under --through-hops", { timeout: 240000 }, async (t) => {
  await pool([
    () => round("H3 hop round", {
      args: ["--through-hops"],
      timeoutMs: 90000,
      signal: t.signal,
      verify: (code, out) => {
        assert.equal(code, 1, "a partial (hop-only) run still exits 1");
        assert.match(out, /^MANUAL H3$/m, "the hop verdict is a person's judgment, not a checker's");
        assert.doesNotMatch(out, /^PASS H3/m, "an automatic hop PASS is exactly what C5 removed");
        assert.match(out, /PASS H3\.heartbeat-arrival /, "the hop check's own heartbeat observation ran and passed");
        assert.match(out, /heartbeat comments arrived over the whole 3000 ms window/, "the long window (3 s fast) is the arrival evidence");
        assert.match(out, /distinct from R16's short 300 ms \/ 1500 ms disconnect evidence/, "the short arrival evidence is distinguished from the long window");
        assert.match(out, /settings a person must collect from each hop/, "the per-hop cutoff settings stay a person's to collect");
        assert.match(out, /R10\.stream-idle/, "the cutoff checks that need --slow are named");
        assert.match(out, /run again with --slow/);
      },
    }),
    // the machine reading agrees with the page (round 5, the h3-json-aggregate counterexample):
    // the JSON's rules[].status must be the verdict the human row printed, not the aggregate a
    // PASSing heartbeat subcheck would lift it to — a pipeline consuming --json must never be
    // told a hop PASS the person holding the page never had.
    () => round("H3 hop JSON round", {
      args: ["--through-hops", "--json"],
      timeoutMs: 90000,
      signal: t.signal,
      verify: (code, out, ctx) => {
        assert.equal(code, 1, "a partial (hop-only) run still exits 1");
        const j = parseJson(ctx.stdout, "H3 hop JSON round");
        const h3 = j.rules.find((r) => r.rule === "H3");
        assert.ok(h3, "the JSON has an H3 row");
        assert.equal(h3.status, "MANUAL", "the JSON's H3 status is the row's verdict, not the aggregate the heartbeat PASS would lift it to");
        const verdictSub = h3.subchecks.find((s) => s.id === "H3");
        assert.ok(verdictSub, "the verdict subcheck is present in the JSON");
        assert.equal(verdictSub.status, "MANUAL");
        const hbSub = h3.subchecks.find((s) => s.id === "H3.heartbeat-arrival");
        assert.ok(hbSub, "the heartbeat subcheck is present in the JSON");
        assert.equal(hbSub.status, "PASS", "the heartbeat evidence passing is exactly the condition that must NOT lift the JSON status");
        assert.match(hbSub.text, /over the whole 3000 ms window/, "the fast window is the arrival evidence");
      },
    }),
    // and at the production shape the same holds: the full profile's 90 s heartbeat window with
    // the relay's own production timers is the run a real person holds — the JSON must stay
    // MANUAL there too. Scoped to H3 so the long window is the round's only cost.
    () => round("H3 long-window JSON round", {
      fast: false,
      args: ["--only", "H3", "--json"],
      checkEnv: { RELAY_CHECK_PROFILE: "full" },
      timeoutMs: 115000,
      signal: t.signal,
      verify: (code, out, ctx) => {
        assert.equal(code, 1, "a scoped (--only H3) run still exits 1");
        const j = parseJson(ctx.stdout, "H3 long-window JSON round");
        const h3 = j.rules.find((r) => r.rule === "H3");
        assert.ok(h3, "the JSON has an H3 row");
        assert.equal(h3.status, "MANUAL", "the 90 s production window does not change the verdict");
        const verdictSub = h3.subchecks.find((s) => s.id === "H3");
        assert.ok(verdictSub, "the verdict subcheck is present in the JSON");
        assert.equal(verdictSub.status, "MANUAL");
        const hbSub = h3.subchecks.find((s) => s.id === "H3.heartbeat-arrival");
        assert.ok(hbSub, "the heartbeat subcheck is present in the JSON");
        assert.equal(hbSub.status, "PASS", "the long window's heartbeat evidence passed");
        assert.match(hbSub.text, /over the whole 90000 ms window/, "the arrival evidence is the full profile's 90 s window");
      },
    }),
  ], 3, { signal: t.signal });
});

// ------------------------------------------------------------------------------------------------ printSetup

test("printSetup: the manifest flow is one claim per run", { timeout: 90000 }, async (t) => currentSignalStore.run(t.signal, async () => {
  const dir = path.join(TMP, "printsetup");
  fs.mkdirSync(dir, { recursive: true });
  {
    const r = await runCheck({ args: ["--print-setup", "--observations", dir] });
    assert.equal(r.code, 2, "--print-setup without --relay-build is a usage error");
    assert.match(r.out + r.err, /--observations also needs --relay-build <sha256>/);
  }
  {
    const r = await runCheck({ args: ["--print-setup", "--observations", dir, "--relay-build", BUILD] });
    assert.equal(r.code, 0);
    assert.match(r.out, /^dashboard relay check — instrumented-run setup$/m);
    const manifest = JSON.parse(fs.readFileSync(path.join(dir, "manifest.json"), "utf8"));
    assert.equal(manifest.schema_version, 1);
    assert.equal(manifest.expected_build, BUILD);
    assert.equal(manifest.status, "new");
    assert.deepEqual(manifest.schedule.map((s) => s.case), ["R18.retained", "R18.release", "S5.pause-resume"]);
    assert.match(r.out, new RegExp(`RELAY_OBSERVATIONS=${dir} RELAY_RUN_ID=${manifest.run_id}`), "the setup text names the dir and the run id it just minted");
  }
  {
    const r = await runCheck({ args: ["--print-setup", "--observations", dir, "--relay-build", BUILD] });
    assert.equal(r.code, 2, "a second setup on the same directory must be refused");
    assert.match(r.out + r.err, /manifest\.json already exists — a run is set up or unfinished; move the directory away to start a fresh one/);
  }
  fs.renameSync(path.join(dir, "manifest.json"), path.join(dir, "manifest.claimed.json"));
  {
    const r = await runCheck({ args: ["--print-setup", "--observations", dir, "--relay-build", BUILD] });
    assert.equal(r.code, 2, "a claimed directory must also be refused");
    assert.match(r.out + r.err, /manifest\.claimed\.json already exists — a run is set up or unfinished; move the directory away to start a fresh one/);
  }
  // The documented flow end to end (C3): a setup run mints the manifest, the instrumented run
  // that follows claims it and completes the R18/S5 cases it scheduled, and a competing second
  // claim on the same directory is refused as UNVERIFIED — one claim per manifest, the loser
  // never gets a verdict either way.
  const flow = path.join(TMP, "printsetup-flow");
  fs.mkdirSync(flow, { recursive: true });
  {
    const r = await runCheck({ args: ["--print-setup", "--observations", flow, "--relay-build", BUILD] });
    assert.equal(r.code, 0);
    const manifest = JSON.parse(fs.readFileSync(path.join(flow, "manifest.json"), "utf8"));
    await round("printSetup: the setup-minted manifest is claimed and completed by the instrumented run", {
      source: INSTRUMENTED,
      relayEnv: obsEnv(flow, manifest.run_id),
      args: ["--observations", flow, "--relay-build", BUILD],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 0, "the instrumented run over the setup-minted manifest must exit 0");
        assert.match(out, /^  PASS R18\.retained /m, "R18.retained is judged from the setup-minted manifest's own records");
        assert.match(out, /^  PASS R18\.release /m);
        assert.match(out, /^  PASS S5\.pause-resume /m);
        assert.match(out, / — the relay passed every transport check this tool can see/);
        assert.ok(fs.existsSync(path.join(flow, "manifest.claimed.json")), "the manifest was claimed (renamed) exactly once");
        assert.ok(!fs.existsSync(path.join(flow, "manifest.json")), "no manifest.json remains after the claim");
      },
    });
    await round("printSetup: a competing claim on the same manifest is refused as UNVERIFIED", {
      source: INSTRUMENTED,
      relayEnv: obsEnv(flow, manifest.run_id),
      args: ["--only", "R18", "--observations", flow, "--relay-build", BUILD],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1, "the run that lost the claim is INCOMPLETE (exit 1), never a verdict");
        assert.match(out, /the observation manifest could not be claimed: ENOENT/);
        assert.match(out, /^  UNVERIFIED R18\.retained /m, "the lost claim leaves R18.retained unverified, never judged");
      },
    });
  }
}));

// ------------------------------------------------------------------------------------------------ D6/D6-2 the observation contract

test("D6 the observation contract refuses every fault it exists to catch", { timeout: 120000 }, async (t) => {
  const emptyDir = path.join(TMP, "obs-d6-empty");
  fs.mkdirSync(emptyDir, { recursive: true });
  const wrongBuild = makeObsDir("d6-wrong-build", { schedule: OBS_SCHEDULE_R18 });
  const stale = makeObsDir("d6-stale-claim", { status: "claimed", schedule: OBS_SCHEDULE_R18 });
  const noRecord = makeObsDir("d6-no-record", { schedule: OBS_SCHEDULE_R18 });
  const twoRelays = makeObsDir("d6-two-relays", { schedule: OBS_SCHEDULE_R18 });
  const faultDirs = {};
  for (const name of OBS_FAULT_NAMES) faultDirs[name] = makeObsDir(`d6-${name}`, { schedule: OBS_SCHEDULE_R18 });
  // the D6-2 sweep's exclusions: the faults whose own rounds below (or in the TLS/probe tests)
  // are the only place their verdict lands — see the comment at the sweep element itself
  const sweepExcluded = new Set([
    "no-file-pause", "extra-read", "no-backpressure",
    "single-request-no-completions", "overlapping-read-requests", "missing-connected-dial-ms",
    "tls-case-only", "tls-refused-request-only", "tls-missing-connected",
    "probe-wrong-correlation", "probe-negative-release",
    "missing-terminal-balanced", "reads-after-release",
    "tls-unrelated-untokened-case", "tls-published-wrong-case", "tls-release-invalid-completed",
    "tls-unpublished-token", "probe-invalid-completed", "probe-invalid-read",
    "tls-issued-token-wrong-exchange", "tls-driven-token-wrong-exchange",
    "probe-duplicate-release-invalid", "probe-duplicate-dial", "probe-write-after-release",
    // the r11 concurrent-exchange faults: their verdicts land in their own TLS rounds below
    // (the delay needs the driven dial's window, the re-wear the release write — an R18-only
    // round publishes no R9 token, so both plants are no-ops there)
    "tls-driven-record-delayed", "tls-driven-token-concurrent-exchange",
    // the #1154 faults: R9-only — each acts on the driven token's exchange or on a request only its
    // round's driver sends, and an R18-only round publishes no driven token, so every one of them
    // is a no-op there; their verdicts land in their own full-profile rounds
    "tls-1154-counterexample", "tls-1154-omission-control", "tls-1154-two-line",
    "tls-1154-second-dial", "tls-1154-incidental-token", "tls-1154-incidental-token-delayed",
    "tls-1154-two-exact-delayed", "tls-1154-elsewhere", "tls-1154-late-replay",
  ]);
  // A record the checker cannot trust must be refused as UNVERIFIED (never a FAIL, never a
  // PASS); a record that proves the relay reads while paused, releases with bytes still held,
  // or pauses over the bound must FAIL. The new texts are the round-3 counterexamples' exact
  // shapes: a record from another exchange (binding, wrong-real-binding), a backwards clock, a
  // missing read lifecycle, an unknown member, a foreign schema — untrustworthy evidence, each
  // refused without a verdict either way.
  const faultTexts = {
    "events-empty": /^  UNVERIFIED R18\.retained .*carries no events/m,
    "wrong-run": /^  UNVERIFIED R18\.retained .*run id/m,
    "stale-record": /^  UNVERIFIED R18\.retained .*stale/m,
    reversed: /^  UNVERIFIED R18\.retained .*not strictly increasing/m,
    binding: /^  UNVERIFIED R18\.retained .*(case is|request_id is|relay endpoint)/m,
    "wrong-real-binding": /^  UNVERIFIED R18\.retained .*(route is|dashboard is|correlation_id)/m,
    clock: /^  UNVERIFIED R18\.retained .*(negative monotonic|not nondecreasing)/m,
    "missing-reads": /^  UNVERIFIED R18\.retained .*no upstream read lifecycle/m,
    // the round-5 record-shape counterexamples: broken counts and broken lifecycles are refused
    // without a verdict, exactly like a missing lifecycle
    "missing-read-completions": /^  UNVERIFIED R18\.retained .*read pairs do not balance/m,
    "nonnumeric-read-bytes": /^  UNVERIFIED R18\.retained .*invalid byte count/m,
    "negative-retained": /^  UNVERIFIED R18\.retained .*negative retained byte measurement/m,
    "malformed-lifecycle": /^  UNVERIFIED R18\.retained .*event order was wrong/m,
    // the round-6 read-pairing counterexamples: an unbalanced completed stream, an overlapping
    // request, a missing required measurement — each refused without a verdict
    "single-request-no-completions": /^  UNVERIFIED R18\.retained .*read pairs do not balance/m,
    "overlapping-read-requests": /^  UNVERIFIED R18\.retained .*while another read was still outstanding/m,
    "missing-connected-dial-ms": /^  UNVERIFIED R18\.retained .*missing its dial_ms measurement/m,
    // the round-7 lifecycle counterexamples (the r6 verdict's C3): a count balance that
    // cannot see a missing terminal pull, reads past the window the release had already
    // closed — each refused without a verdict, like every untrustworthy record
    "missing-terminal-balanced": /^  UNVERIFIED R18\.retained .*terminal pull/m,
    "reads-after-release": /^  UNVERIFIED R18\.retained .*outside the read window/m,
    // the round-5 exchange-identity counterexample: a lying writer is refused by the request
    // binding exactly like a lying case or relay endpoint
    "probe-wrong-request": /^  UNVERIFIED R18\.retained .*request_id is/m,
    "nonnumeric-hwm": /^  UNVERIFIED R18\.retained .*member the schema does not define/m,
    malformed: /^  UNVERIFIED R18\.retained .*schema_version is not 1/m,
    "released-one-byte": /^  FAIL R18\.retained .*zero required/m,
    "oversized-pause": /^  FAIL R18\.retained .*paused holding/m,
    "extra-read": /^  FAIL R18\.retained .*while the writer is paused/m,
    "fake-drain": /^  FAIL R18\.retained .*while the writer is paused/m,
    "no-backpressure": /^  FAIL R18\.retained .*while the writer is paused/m,
    "no-file-pause": /^  UNVERIFIED S5\.pause-resume .*no paused and resumed writer/m,
  };
  const faultIsProof = (name) => name === "extra-read" || name === "fake-drain" || name === "released-one-byte" || name === "oversized-pause";
  const rounds = [
    () => round("D6 no manifest", {
      args: ["--only", "R18", "--observations", emptyDir, "--relay-build", BUILD],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /the observation manifest could not be claimed: ENOENT/);
        // a claim that failed is exactly the no-observations state: the sub is UNVERIFIED, never
        // a verdict - an unclaimable manifest must not be able to flip R18.retained either way
        assert.match(out, /^  UNVERIFIED R18\.retained /m);
        assert.match(out, /R18\.retained is unverified without --observations/);
        assert.doesNotMatch(out, /^  (PASS|FAIL) R18\.retained /m, "an unclaimable manifest must not produce a verdict");
      },
    }),
    () => round("D6 wrong build", {
      source: INSTRUMENTED,
      relayEnv: obsEnv(wrongBuild.dir, wrongBuild.runId, "ref-not-the-build-under-test"),
      args: ["--only", "R18", "--observations", wrongBuild.dir, "--relay-build", BUILD],
      verify: (code, out) => {
        assert.equal(code, 1);
        // a record from another build is a record the checker cannot trust: UNVERIFIED with an
        // incomplete run, never a verdict either way
        assert.match(out, /^SKIP R18$/m);
        assert.match(out, /^  UNVERIFIED R18\.retained /m);
        assert.match(out, /the observation record's build does not match --relay-build/);
        assert.match(out, /R18\.retained's observation record is not judgeable/);
        assert.doesNotMatch(out, /^  (PASS|FAIL) R18\.retained /m, "an untrustworthy record must not produce a verdict");
      },
    }),
    () => round("D6 stale claim", {
      args: ["--only", "R18", "--observations", stale.dir, "--relay-build", BUILD],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /already claimed/);
        assert.doesNotMatch(out, /could not be claimed/);
      },
    }),
    // D6-2 (a): a claimed manifest and an uninstrumented relay - a promised record that never
    // arrives is missing evidence: the case is UNVERIFIED, the run INCOMPLETE (still exit 1),
    // and no FAIL - absence of a record cannot prove the relay misbehaved.
    () => round("D6-2 no record", {
      args: ["--only", "R18", "--observations", noRecord.dir, "--relay-build", BUILD],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), []);
        assert.match(out, /^  UNVERIFIED R18\.retained .*the instrumented relay wrote no observation record for this exchange \(token never matched\)$/m);
        assert.match(out, /^  UNVERIFIED R18\.release .*the instrumented relay wrote no observation record for it \(token never matched\)$/m);
        assert.match(out, /R18\.retained has no observation record to judge/);
        assert.match(out, /R18\.release has no observation record to judge/);
      },
    }),
    // the no-file-pause fault only changes FILE records, so it gets its own S5 round below; the
    // extra-read and no-backpressure faults get their own producer-stop rounds below (the
    // counts they must prove are the record's own, not the checker's output alone); the three
    // round-6 read-pairing faults get their own rounds below too — each asserted at its own row
    // FIRST, so the red-before run fails on the verdict the correction names, never on the
    // exit code alone. The five round-6 C4 corruptions (case, refusal request line, connected
    // stage, probe correlation, probe release measurement) are TLS- and probe-specific: the
    // sweep runs against R18, where their rounds' verdicts never land, so they are excluded
    // here and judged by their own bespoke TLS/probe rounds instead.
    ...OBS_FAULT_NAMES.filter((name) => !sweepExcluded.has(name)).map((name) => () => round(`D6-2 fault: ${name}`, {
      source: faultPath(name),
      relayEnv: obsEnv(faultDirs[name].dir, faultDirs[name].runId),
      args: ["--only", "R18", "--observations", faultDirs[name].dir, "--relay-build", BUILD],
      timeoutMs: 45000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, faultTexts[name]);
        if (faultIsProof(name)) {
          // a well-formed record that proves the violation: the FAIL the contract exists for
          assert.deepEqual(failLines(out), ["R18"], `fault ${name}: only R18 may fail - the plant touches only the observation record`);
          assert.match(out, /^  FAIL R18\.retained /m);
        } else {
          // a broken record is not a broken relay: no FAIL anywhere, the run is INCOMPLETE
          // instead — which is itself exit 1, so the fault is still refused
          assert.doesNotMatch(out, /^  FAIL /m, `fault ${name}: a broken record must not be able to fail the relay`);
          assert.match(out, /^SKIP R18$/m);
          assert.match(out, /R18\.retained's observation record is not judgeable/);
        }
      },
    })),
    // C3 (r5, correction 2): the producer side of the bound — the pump must stop at the FIRST
    // real extra read, so a faulty reader never drains the whole upstream into the block window.
    // The record's own counts prove the stop: at most one completed read after the pause (the
    // one the wrapper discarded — observed as read, never written), and neither total anywhere
    // near the flood. Pre-fix this record showed eight completed reads after the pause and a
    // fully consumed 48 MiB upstream.
    async () => {
      const dir = faultDirs["extra-read"];
      await round("D6-2 fault: extra-read (producer stop)", {
        source: faultPath("extra-read"),
        relayEnv: obsEnv(dir.dir, dir.runId),
        args: ["--only", "R18", "--observations", dir.dir, "--relay-build", BUILD],
        timeoutMs: 45000,
        verify: (code, out) => {
          assert.equal(code, 1);
          assert.match(out, faultTexts["extra-read"]);
          // a well-formed record that proves the violation: the FAIL the contract exists for
          assert.deepEqual(failLines(out), ["R18"], "fault extra-read: only R18 may fail - the plant touches only the pump's drain wait");
          const lines = fs.readFileSync(path.join(dir.dir, "records.jsonl"), "utf8").trim().split("\n").map((l) => JSON.parse(l));
          const rec = lines.filter((r) => r.case === "R18.retained").at(-1);
          assert.ok(rec, "the instrumented relay wrote the retained record");
          const evs = rec.events;
          // count the reads that completed while the writer was actually paused — the early
          // HWM-level pause drains in milliseconds and the resumed window's reads are legal,
          // so "after the first pause" is the wrong window; "while paused" is the stop's own
          // semantics: the first completing read while paused ends the iteration
          let paused = false;
          let readsWhilePaused = 0;
          let bytesWhilePaused = 0;
          for (const e of evs) {
            if (e.ev === "writer_paused") paused = true;
            else if (e.ev === "writer_resumed") paused = false;
            else if (e.ev === "read_completed" && paused) { readsWhilePaused += 1; bytesWhilePaused += e.bytes || 0; }
          }
          assert.ok(evs.some((e) => e.ev === "writer_paused"), "the browser's window did pause the writer");
          assert.equal(readsWhilePaused, 1, `the pump stopped at the first extra read (${readsWhilePaused} completed reads while the writer was paused, exactly 1 allowed)`);
          assert.ok(bytesWhilePaused < 16 * 1024 * 1024, `the extra read pulled a chunk, not the flood (${bytesWhilePaused} bytes while the writer was paused)`);
          const completed = evs.find((e) => e.ev === "completed");
          assert.ok(completed, "the record carries the completed measurement");
          assert.ok(completed.read_bytes < 50331648, `the flood was never consumed (${completed.read_bytes} bytes read of the 50331648-byte flood)`);
          const readObserved = evs.filter((e) => e.ev === "read_completed").reduce((a, e) => a + (e.bytes || 0), 0);
          assert.ok(readObserved > completed.written_bytes, `the fault read's chunk is observed as read but never written (observed ${readObserved} read, ${completed.written_bytes} written)`);
          // the status line the stop implies — asserted after the counts, so a flood-form red
          // (the stop signal withheld) fails at the count assertions, never here first
          assert.match(out, /^  FAIL R18\.ordered-completion /m, "the early-ended stream is not certified as ordered either - the pump's own stop is honest");
        },
      });
    },
    // C3 (r6, correction 2): NOBP itself, as a bounded producer. The r5 fixture was the plain
    // `res.write(chunk) || true` flood consumer — uninstrumented, stopped only by the checker's
    // browser cut, and its record proved nothing (no pause was ever recorded, so the guard could
    // only assert report status, never the producer's own counts). The verdict's fix is the
    // producer's own stop: the write gate is ignored (a real backpressured write records the
    // pause, the drain wait is never taken), the pump's next pull is a REAL extra read while the
    // writer is paused — and the observation wrapper's stop (site (a)) ends the pump at the first
    // one. The counts are asserted BEFORE the status lines, so a flood-form red (the stop signal
    // withheld) fails at the count, never at an earlier status assertion.
    async () => {
      const dir = faultDirs["no-backpressure"];
      await round("D6-2 fault: no-backpressure (producer stop)", {
        source: faultPath("no-backpressure"),
        relayEnv: obsEnv(dir.dir, dir.runId),
        args: ["--only", "R18", "--observations", dir.dir, "--relay-build", BUILD],
        timeoutMs: 45000,
        verify: (code, out) => {
          assert.equal(code, 1);
          assert.match(out, faultTexts["no-backpressure"]);
          // a well-formed record that proves the violation: the FAIL the contract exists for
          assert.deepEqual(failLines(out), ["R18"], "fault no-backpressure: only R18 may fail - the plant touches only the retained exchange's pump");
          const lines = fs.readFileSync(path.join(dir.dir, "records.jsonl"), "utf8").trim().split("\n").map((l) => JSON.parse(l));
          const rec = lines.filter((r) => r.case === "R18.retained").at(-1);
          assert.ok(rec, "the instrumented relay wrote the retained record");
          const evs = rec.events;
          // count the reads that completed while the writer was actually paused — the same
          // window the extra-read round pins: "while paused" is the stop's own semantics
          let paused = false;
          let readsWhilePaused = 0;
          let bytesWhilePaused = 0;
          for (const e of evs) {
            if (e.ev === "writer_paused") paused = true;
            else if (e.ev === "writer_resumed") paused = false;
            else if (e.ev === "read_completed" && paused) { readsWhilePaused += 1; bytesWhilePaused += e.bytes || 0; }
          }
          assert.ok(evs.some((e) => e.ev === "writer_paused"), "the browser's window did pause the writer");
          assert.equal(readsWhilePaused, 1, `the pump stopped at the first extra read (${readsWhilePaused} completed reads while the writer was paused, exactly 1 allowed)`);
          assert.ok(bytesWhilePaused < 16 * 1024 * 1024, `the extra read pulled a chunk, not the flood (${bytesWhilePaused} bytes while the writer was paused)`);
          const completed = evs.find((e) => e.ev === "completed");
          assert.ok(completed, "the record carries the completed measurement");
          assert.ok(completed.read_bytes < 50331648, `the flood was never consumed (${completed.read_bytes} bytes read of the 50331648-byte flood)`);
          const readObserved = evs.filter((e) => e.ev === "read_completed").reduce((a, e) => a + (e.bytes || 0), 0);
          assert.ok(readObserved > completed.written_bytes, `the fault read's chunk is observed as read but never written (observed ${readObserved} read, ${completed.written_bytes} written)`);
          // the status lines the stop implies — asserted after the counts, so a flood-form red
          // (the stop signal withheld) fails at the count assertions, never here first
          assert.match(out, /^  FAIL R18\.ordered-completion /m, "the early-ended stream is not certified as ordered either - the pump's own stop is honest");
          // the plant is scoped by the observation token to the retained exchange, so the
          // release exchange keeps exact reference semantics and still passes
          assert.match(out, /^  PASS R18\.release /m, "the release exchange is untouched - the plant is scoped to the retained exchange");
        },
      });
    },
    // C3 (r6, correction 1): the read-pairing counterexamples — a completed stream no read
    // accounts for, a second request before the first completed, a connected event without its
    // dial measurement — must each be refused as UNVERIFIED, never accepted as complete
    // evidence. Each round asserts its own row FIRST: the red-before run (the walk before this
    // correction) shows the row as PASS and a complete exit-0 run, so the failure lands on the
    // verdict the correction names.
    ...["single-request-no-completions", "overlapping-read-requests", "missing-connected-dial-ms"].map((name) => () => round(`D6-2 fault: ${name}`, {
      source: faultPath(name),
      relayEnv: obsEnv(faultDirs[name].dir, faultDirs[name].runId),
      args: ["--only", "R18", "--observations", faultDirs[name].dir, "--relay-build", BUILD],
      timeoutMs: 45000,
      verify: (code, out) => {
        assert.match(out, faultTexts[name]);
        assert.equal(code, 1);
        assert.doesNotMatch(out, /^  FAIL /m, `fault ${name}: a broken record must not be able to fail the relay`);
        assert.match(out, /^SKIP R18$/m);
        assert.match(out, /R18\.retained's observation record is not judgeable/);
      },
    })),
    // C3 (r7, the r6 verdict's counterexamples): two lifecycle corruptions the count balance
    // cannot see — the terminal pull removed TOGETHER with its request (the counts stay
    // balanced while no pull ever found the stream's end), every read moved past the release
    // (the window had already closed; the non-read events keep their honest timings, so the
    // release's timing measurement stays honest too). Pre-fix both records certified a
    // complete run (PASS, exit 0), so each round asserts its own row FIRST: the failure
    // lands on the verdict the correction names. The release record is honest in the
    // missing-terminal round (the plant is scoped to the retained token), so the release
    // row must still PASS — only the lying record is refused.
    async () => {
      const dir = faultDirs["missing-terminal-balanced"];
      await round("D6-2 fault: missing-terminal-balanced", {
        source: faultPath("missing-terminal-balanced"),
        relayEnv: obsEnv(dir.dir, dir.runId),
        args: ["--only", "R18", "--observations", dir.dir, "--relay-build", BUILD],
        timeoutMs: 45000,
        verify: (code, out) => {
          assert.match(out, faultTexts["missing-terminal-balanced"]);
          assert.equal(code, 1);
          assert.doesNotMatch(out, /^  FAIL /m, "fault missing-terminal-balanced: a broken record must not be able to fail the relay");
          assert.doesNotMatch(out, /^  PASS R18\.retained /m, "fault missing-terminal-balanced: a balanced count with no terminal pull must not certify a complete stream");
          // the release record is honest (the plant is scoped to the retained token), so the
          // release row must still carry its honest PASS — only the lying record is refused
          assert.match(out, /^  PASS R18\.release /m, "the scoped plant leaves the release record honest and its timing measurement intact");
          assert.match(out, /^SKIP R18$/m);
          assert.match(out, /R18\.retained's observation record is not judgeable/);
        },
      });
    },
    async () => {
      const dir = faultDirs["reads-after-release"];
      await round("D6-2 fault: reads-after-release", {
        source: faultPath("reads-after-release"),
        relayEnv: obsEnv(dir.dir, dir.runId),
        args: ["--only", "R18", "--observations", dir.dir, "--relay-build", BUILD],
        timeoutMs: 45000,
        verify: (code, out) => {
          assert.match(out, faultTexts["reads-after-release"]);
          assert.equal(code, 1);
          assert.doesNotMatch(out, /^  FAIL /m, "fault reads-after-release: a broken record must not be able to fail the relay");
          assert.doesNotMatch(out, /^  PASS R18\.retained /m, "fault reads-after-release: reads past the closed window must not certify a complete stream");
          assert.doesNotMatch(out, /^  PASS R18\.release /m, "fault reads-after-release: reads past the closed release window must not certify the release either");
          assert.match(out, /^  UNVERIFIED R18\.release .*outside the read window/m, "the release record's own reads moved past its release too");
          assert.match(out, /^SKIP R18$/m);
          assert.match(out, /R18\.retained's observation record is not judgeable/);
        },
      });
    },
    // The file counterexample: the record shows no paused and resumed writer — the exact
    // evidence S5.pause-resume exists to judge — so the case is UNVERIFIED and the run
    // incomplete, never a green walk past the missing pause.
    async () => {
      const s5Dir = makeObsDir("d6-no-file-pause-s5", { schedule: [{ case: "S5.pause-resume" }] });
      await round("D6-2 fault: no-file-pause (S5)", {
        source: faultPath("no-file-pause"),
        relayEnv: obsEnv(s5Dir.dir, s5Dir.runId),
        args: ["--only", "S5", "--observations", s5Dir.dir, "--relay-build", BUILD],
        timeoutMs: 45000,
        verify: (code, out) => {
          assert.equal(code, 1);
          assert.match(out, faultTexts["no-file-pause"]);
          assert.doesNotMatch(out, /^  (PASS|FAIL) S5\.pause-resume /m, "a record without the pause evidence must not produce a verdict");
          assert.match(out, /S5\.pause-resume's observation record is not judgeable/);
        },
      });
    },
    // C3: a manifest written for a previous session (created_at two hours old) — the claim
    // itself refuses it, and an unclaimed manifest can produce no verdict, either way.
    async () => {
      const dir = makeObsDir("d6-stale-manifest", { schedule: OBS_SCHEDULE_R18 });
      const m = JSON.parse(fs.readFileSync(path.join(dir.dir, "manifest.json"), "utf8"));
      m.created_at = new Date(Date.now() - 2 * 60 * 60 * 1000).toISOString();
      fs.writeFileSync(path.join(dir.dir, "manifest.json"), JSON.stringify(m) + "\n");
      await round("D6-2 stale manifest", {
        source: INSTRUMENTED,
        relayEnv: obsEnv(dir.dir, dir.runId),
        args: ["--only", "R18", "--observations", dir.dir, "--relay-build", BUILD],
        timeoutMs: 45000,
        verify: (code, out) => {
          assert.equal(code, 1);
          assert.match(out, /the observation manifest is stale/);
          assert.match(out, /^  UNVERIFIED R18\.retained /m);
          assert.match(out, /R18\.retained is unverified without --observations/);
          // C1: a stale manifest the claim refused must not certify the release on the
          // stand-in socket's closure alone either — the ownership half is unverified.
          assert.match(out, /^  UNVERIFIED R18\.release .*; but the release's ownership half is unverified without the relay's observation record/m);
          assert.match(out, /R18\.release is unverified without a claimable observation run/);
          assert.doesNotMatch(out, /^  (PASS|FAIL) R18\.retained /m, "a stale manifest must not produce a verdict");
          assert.doesNotMatch(out, /^  (PASS|FAIL) R18\.release /m, "a stale manifest must not certify the release");
        },
      });
    },
    // Two relays share one manifest: the record the check validates was written by the OTHER
    // relay - the contract must catch it by the relay_port the record carries, and a record
    // from a relay this run never talked to is untrustworthy evidence (UNVERIFIED, run
    // incomplete), never a FAIL of the relay under test.
    async () => {
      const obsDir = twoRelays.dir;
      const runId = twoRelays.runId;
      // both slots in one lease block: a second start that fails still has the first relay stopped and both slots handed back
      await withSlots(2, async (leaseB, leaseA) => {
        const pB = RELAY_PORT_BASE + leaseB.seq;
        const spB = STANDIN_PORT_BASE + leaseB.seq;
        const pA = RELAY_PORT_BASE + leaseA.seq;
        const spA = STANDIN_PORT_BASE + leaseA.seq;
        leaseB.ports.push(pB, spB);
        leaseA.ports.push(pA, spA);
        await assertPortFree(pB, "relay B");
        await assertPortFree(spB, "stand-in B");
        await assertPortFree(pA, "relay A");
        await assertPortFree(spA, "stand-in A");
        const logA = path.join(TMP, "d6-two-relays-a.log");
        const logB = path.join(TMP, "d6-two-relays-b.log");
        // A: instrumented, sharing the manifest, with a dead upstream - a 502 still finalizes,
        // so it writes the record the check will read. B: the plain reference the check talks to.
        await spawnRelay(INSTRUMENTED, { ...fastEnv(pA, spA), ...obsEnv(obsDir, runId) }, logA, "relay A", 15000, null, leaseA);
        await spawnRelay(PROXY_REF, fastEnv(pB, spB), logB, "relay B", 15000, null, leaseB);
        const r = await runCheck({
          args: [
            "--relay", `http://127.0.0.1:${pB}`,
            "--stand-in-port", String(spB),
            "--sign-in-header", "X-Example-User: person-1",
            "--log", logB,
            "--only", "R18",
            "--observations", obsDir,
            "--relay-build", BUILD,
          ],
          lease: [leaseB, leaseA],
          drainResponse: true,
          during: async (_child, { signal } = {}) => {
            // wait for the check to publish the R18.retained token, then make relay A answer
            // it: the POST body is where a runtime route's token rides (R7).
            const tokenFile = path.join(obsDir, "tokens.json");
            const deadline = Date.now() + 30000;
            let token = null;
            while (Date.now() < deadline && !signal?.aborted) {
              try {
                const entries = JSON.parse(fs.readFileSync(tokenFile, "utf8"));
                const found = entries.filter((e) => e.case === "R18.retained");
                if (found.length) { token = found.at(-1).token; break; }
              } catch { /* not written yet, or mid-write */ }
              await delay(25, signal);
            }
            if (signal?.aborted) return;
            assert.ok(token, "the check never published an R18.retained token");
            await sendHttpRequest(
              http,
              { hostname: "127.0.0.1", port: pA, path: "/api/v1/dashboards/11111111-1111-4111-8111-111111111111/runtime/parameters", method: "POST", headers: { "x-example-user": "person-1", "content-type": "application/json" }, signal },
              JSON.stringify({ relay_check_case: token }),
            );
          },
          timeoutMs: 60000,
        });
        assert.equal(r.code, 1, "the two-relay round must end incomplete");
        assert.doesNotMatch(r.out, /^FAIL R18$/m, "a record another relay wrote is untrustworthy evidence, not a FAIL of the relay under test");
        assert.match(r.out, /^  UNVERIFIED R18\.retained /m, "the record that did arrive came from another relay - refused without a verdict");
        assert.match(r.out, new RegExp(`the observation record's relay port ${pA} is not ${pB}`));
        assert.match(r.out, /R18\.retained's observation record is not judgeable/);
        assert.match(r.out, /^  UNVERIFIED R18\.release .*no observation record for it/m, "the release token was never answered - missing evidence, not a FAIL");
        assert.match(r.out, /R18\.release has no observation record to judge/);
        assert.equal(r.driverError, null, `the driver failed: ${r.driverError && r.driverError.message}`);
      });
    },
  ];
  await pool(rounds, 4, { signal: t.signal });
});

// ------------------------------------------------------------------------------------------------ R18 ordered completion waits for the end

// Issue 1185: every byte of the 48 MiB stream can arrive before the stream's end does, and the
// end is a separate event. A relay whose end follows its last byte by 200 ms must PASS ordered
// completion (the check waits for the end, bounded by its endWaitMs); a relay that never ends
// the stream must still FAIL, within that bound. Both plants sit on the one place where the
// reference relay ends a normally finished answer.
const R18_END_ANCHOR = "          finished = true;\n          res.end();\n";
const R18_LATE_END = surgery(
  "r18-late-end",
  R18_END_ANCHOR,
  "          finished = true;\n          await new Promise((r) => setTimeout(r, 200)); // PLANT: the answer's end follows its last byte by 200 ms\n          res.end();\n",
);
const R18_NO_END = surgery(
  "r18-no-end",
  R18_END_ANCHOR,
  "          finished = true;\n          if (writtenBytes < 48 * 1024 * 1024) res.end(); // PLANT: the 48 MiB stream is never ended after its last byte\n",
);

test("R18.ordered-completion: the verdict waits for the stream's end", { timeout: 60000 }, async () => {
  await round("R18 late end", {
    source: R18_LATE_END,
    args: ["--only", "R18"],
    verify: (code, out) => {
      assert.equal(code, 1, "a partial run (--only R18) exits 1");
      assert.match(out, /^  PASS R18\.ordered-completion /m, "an end 200 ms after the last byte is waited for, not judged missing");
      assert.match(out, /^  PASS R18\.backpressure /m);
      assert.deepEqual(failLines(out), [], "the late end is no fault of the relay");
    },
  });
  await round("R18 missing end", {
    source: R18_NO_END,
    args: ["--only", "R18"],
    timeoutMs: 15000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  FAIL R18\.ordered-completion .*read ended null with 50331648 of 50331648 bytes/m, "a stream that never ends is refused within the bound");
      assert.deepEqual(failLines(out), ["R18"], "the missing end is the only behavior the plant removes");
    },
  });
});

// ------------------------------------------------------------------------------------------------ TLS (full profile)

// ------------------------------------------------------------------------------------------------ H3

// C5: the hop verdict is a person's judgment, not a checker's. The tool walks loopback — it
// cannot certify a real proxy hop; the best it can do is name what it judged (the hop-adjacent
// checks plus the heartbeat-only stream's own long window, distinct from R16's short one) and
// what still needs --slow. The round must NOT print PASS H3 — and with the heartbeat-arrival
// subcheck now PASSing under the row, that assertion is also the guard on the report's H3 row
// special case: the evidence beneath a verdict must not lift the verdict to PASS.
// Round 5 adds the same guard on the machine reading: the JSON's rules[].status takes the
// row's verdict too (the r4 review's h3-json-aggregate counterexample — the page said MANUAL
// while the JSON said PASS), both at the fast window and at the full profile's 90 s window
// with production relay timers.
// H3 moved above into the "C2 matrix and H3 hop window" describe block so its 90 s window
// overlaps with C2's width-6 matrix on capable hosts.

// ------------------------------------------------------------------------------------------------ TLS
// tlsCerts() is declared at module scope above registerQualificationWindow() so both the fast TLS
// guards and the standalone FULL section share the single synchronously cached certificate pair.

test("TLS: the full profile verifies the relay's own TLS handshake upstream", { timeout: 5 * 60 * 1000 }, async (t) => {
  // two throwaway certificates (regenerated every run; never committed): the trusted one the
  // relay's CA store includes, and the fixture's own, which the relay must NOT trust
  const { cert, key, certB, keyB } = tlsCerts();

  // 1. the verified round: the relay completes TLS handshakes upstream because it was given the
  //    certificate to trust, and every handshake it reports is bound to an answer this run saw.
  //    The untrusted pair makes the check drive the second half itself: it swaps the stand-in
  //    onto certB for one exchange, and the relay — which was NOT given certB — must refuse the
  //    handshake before any HTTP byte. A PASS now certifies BOTH halves on this run's own wire.
  const obs = makeObsDir("tls");
  await round("TLS round", {
    signal: t.signal,
    source: INSTRUMENTED,
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
    args: ["--only", "R9", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 40000,
    verify: (code, out) => {
      assert.equal(code, 1, "a partial run still exits 1 (R9 scoped)");
      assert.match(out, /^  PASS R9\.tls the relay completed \d+ verified TLS handshake\(s\) upstream, each bound to an answer this run saw, and refused the fixture's untrusted certificate before any HTTP byte$/m, "a PASS needs both halves: trusted handshakes bound to this run, and the refusal of the untrusted certificate it drove itself");
      assert.match(out, /^  UNVERIFIED R9\.connect-timer /m, "without the connect probe the timer subproperty is honestly unverified");
      assert.doesNotMatch(out, /^ {2}FAIL /m);
      assert.match(out, /^  SKIP R9\.no-headers it takes the relay's 60 s; run again with --slow$/m);
      const records = fs.readFileSync(path.join(obs.dir, "records.jsonl"), "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l));
      assert.ok(records.some((r) => (r.events || []).some((e) => e.ev === "tls_verified")), "at least one record carries a tls_verified event");
      assert.ok(records.some((r) => (r.events || []).some((e) => e.ev === "tls_refused")), "the driven exchange's record carries the tls_refused event");
    },
  });

  // 2. the fixture's refusal is real: with no check involved, a relay that was NOT given the
  //    fixture's certificate answers 502, the fixture never sees a completed request, and the
  //    observation record shows the refused handshake. This round is green on both the old and
  //    the new checker — it proves the fixture, not the checker.
  await withSlots(1, async (lease) => {
    const fixPort = EXTRA_PORT_BASE + lease.seq;
    const drivePort = RELAY_PORT_BASE + lease.seq;
    lease.ports.push(fixPort, drivePort);
    await assertPortFree(fixPort, "fixture stand-in");
    await assertPortFree(drivePort, "drive relay");
    const driveObs = makeObsDir("tls-direct");
    const driveLog = path.join(TMP, "tls-direct-relay.log");
    try { fs.unlinkSync(driveLog); } catch { /* fresh */ }
    const standIn = spawn(process.execPath, [STAND_IN, "--port", String(fixPort), "--control-port", "0", "--tls", "--tls-cert", certB, "--tls-key", keyB], { stdio: ["ignore", "pipe", "pipe"] });
    lease.children.push(standIn);
    const readyMatch = await waitForStandInReady(standIn, /listening on (\S+) control 127\.0\.0\.1:(\d+)\r?\n/, "TLS direct", 10000, t.signal);
    const controlPort = Number(readyMatch[2]);
    await spawnRelay(INSTRUMENTED, { ...fastEnv(drivePort, fixPort, { DP_BASE_URL: `https://127.0.0.1:${fixPort}` }), ...obsEnv(driveObs.dir, driveObs.runId) }, driveLog, "TLS direct relay", 15000, t.signal, lease);
    const res = await fetch(`http://127.0.0.1:${drivePort}/api/v1/dashboards/00000000-0000-4000-8000-000000000001/runtime/config`, { headers: { "X-Example-User": "person-1" }, signal: t.signal });
    assert.equal(res.status, 502, "the relay answers 502: it cannot verify the fixture's certificate");
    await res.text();
    const control = await fetch(`http://127.0.0.1:${controlPort}/records?id=00000000-0000-4000-8000-000000000001`, { signal: t.signal });
    assert.equal((await control.json()).records.length, 0, "the fixture never saw a completed request: the refusal happens in the relay");
    const records = fs.readFileSync(path.join(driveObs.dir, "records.jsonl"), "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l));
    assert.ok(records.some((r) => (r.events || []).some((e) => e.ev === "tls_refused")), "the observation record shows the refused handshake");
  }, { signal: t.signal });
  // 2b. the fixture says which listener served each record (#1154): a test that owns the fixture —
  //     its main port and its control port both leased — posts straight to it over https three
  //     times, each request under a correlation of its own: before the untrusted window, inside it
  //     (polled BEFORE tls-restore, while the window is still open), and after the restore. Only
  //     the request the untrusted listener served may read untrusted: true, and each record is
  //     matched by the correlation it carries, never by its position.
  await withSlots(1, async (lease) => {
    const fixPort = EXTRA_PORT_BASE + lease.seq;
    const ctlPort = STANDIN_PORT_BASE + lease.seq;
    lease.ports.push(fixPort, ctlPort);
    await assertPortFree(fixPort, "wire fixture stand-in");
    await assertPortFree(ctlPort, "wire fixture control");
    const standIn = spawn(process.execPath, [STAND_IN, "--port", String(fixPort), "--control-port", String(ctlPort), "--tls", "--tls-cert", cert, "--tls-key", key, "--tls-untrusted-cert", certB, "--tls-untrusted-key", keyB], { stdio: ["ignore", "pipe", "pipe"] });
    lease.children.push(standIn);
    await waitForStandInReady(standIn, /listening on \S+ control 127\.0\.0\.1:\d+\r?\n/, "TLS wire", 10000, t.signal);
    const control = async (method, pathname, body) => {
      const res = await fetch(`http://127.0.0.1:${ctlPort}${pathname}`, method === "POST" ? { method, body: JSON.stringify(body), signal: t.signal } : { signal: t.signal });
      assert.equal(res.status, 200, `TLS wire: the fixture's control answered ${res.status} to ${method} ${pathname}`);
      return res.json();
    };
    // one connection per request (agent: false), so no socket outlives a listener swap
    const post = (correlation) => sendHttpRequest(
      https,
      { host: "127.0.0.1", port: fixPort, method: "POST", path: "/api/v1/dashboards/00000000-0000-4000-8000-000000000001/runtime/parameters", rejectUnauthorized: false, agent: false, headers: { "content-type": "application/json", "dp-correlation-id": correlation }, signal: t.signal },
      "{}",
      (res) => res.statusCode,
    );
    const markOf = (records, correlation) => {
      const mine = records.filter((r) => r.headers && r.headers["dp-correlation-id"] === correlation);
      assert.equal(mine.length, 1, `TLS wire: exactly one record carries correlation ${correlation}`);
      return mine[0].untrusted;
    };
    const before = crypto.randomUUID();
    const inside = crypto.randomUUID();
    const afterRestore = crypto.randomUUID();
    assert.equal(await post(before), 200, "TLS wire: the trusted listener serves the request before the window");
    await control("POST", "/control", { cmd: "tls-untrusted-once" });
    assert.equal(await post(inside), 200, "TLS wire: the untrusted listener serves the request inside the window");
    const open = await control("GET", "/records?since=0");
    assert.equal(markOf(open.records, inside), true, "TLS wire: polled while the window is still open, the request the untrusted listener served already reads untrusted: true");
    await control("POST", "/control", { cmd: "tls-restore" });
    assert.equal(await post(afterRestore), 200, "TLS wire: the trusted listener serves the request after the restore");
    const all = (await control("GET", "/records?since=0")).records;
    assert.deepEqual([before, inside, afterRestore].map((c) => markOf(all, c)), [false, true, false], "TLS wire: before, inside and after the window the records read untrusted false, true, false");
    assert.equal(open.untrusted.requests, 1, "TLS wire: the untrusted listener counted the one request it served");
  }, { signal: t.signal });

  // 3. the honest refusal: the relay was NOT given the fixture's certificate, so every TLS
  //    handshake it attempts upstream is refused. R9.tls must FAIL (a relay that cannot verify
  //    its upstream is misconfigured), naming the trust-store fix.
  const refObs = makeObsDir("tls-refused");
  await round("TLS honest refusal", {
    signal: t.signal,
    source: INSTRUMENTED,
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(refObs.dir, refObs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}` }),
    args: ["--only", "R9", "--observations", refObs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", certB, "--stand-in-tls-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 45000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^FAIL R9$/m);
      assert.match(out, /^  FAIL R9\.tls the relay refused the fixture's TLS certificate \(/m, "a relay that cannot verify the fixture's certificate is a FAIL, not an unverified");
      assert.match(out, /— its trust store must include the certificate you passed via --stand-in-tls-cert$/m);
      assert.deepEqual(failLines(out), ["R9"], "the reopened-port 502 is collateral of the same misconfiguration, not a second finding");
    },
  });

  // 4. the acceptance plant: a relay that accepts ANY certificate (rejectUnauthorized removed)
  //    completes the handshake without verifying it. The observation record shows the
  //    authorized=false handshake as CERT_NOT_VERIFIED, and R9.tls must still FAIL.
  const accObs = makeObsDir("tls-acceptance");
  await round("TLS acceptance plant", {
    signal: t.signal,
    source: TLS_ACCEPTANCE,
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(accObs.dir, accObs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
    args: ["--only", "R9", "--observations", accObs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", certB, "--stand-in-tls-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 45000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^FAIL R9$/m);
      assert.match(out, /R9\.tls the relay refused the fixture's TLS certificate \(CERT_NOT_VERIFIED\) — its trust store must include the certificate you passed via --stand-in-tls-cert/, "an unauthorized handshake is a refusal, not a verification");
      assert.deepEqual(failLines(out), ["R9"], "the port-closed reopen succeeds over the unverified handshake: only the TLS finding fails");
    },
  });

  // 5. the fake record: a record that passes every shape check and even claims a verified
  //    handshake, bound to a correlation id this run never saw. A checker that trusts records
  //    by shape alone turns it into a PASS; the correlation binding must make it not judgeable.
  const fakeObs = makeObsDir("tls-fake-record");
  let fakeRelayPort = 0;
  await round("TLS fake record", {
    signal: t.signal,
    source: INSTRUMENTED,
    relayEnv: (relayPort) => { fakeRelayPort = relayPort; return {}; },
    args: ["--only", "R9", "--observations", fakeObs.dir, "--relay-build", BUILD],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    during: async (_child, { signal } = {}) => {
      const claimed = path.join(fakeObs.dir, "manifest.claimed.json");
      const start = Date.now();
      while (Date.now() - start < 30000 && !signal?.aborted) {
        if (fs.existsSync(claimed)) break;
        await delay(25, signal);
      }
      if (signal?.aborted) return;
      assert.ok(fs.existsSync(claimed), "TLS fake record: the check never claimed the observation directory");
      fs.appendFileSync(
        path.join(fakeObs.dir, "records.jsonl"),
        JSON.stringify({
          schema_version: 1,
          kind: "relay-check-observation",
          run_id: fakeObs.runId,
          build: BUILD,
          relay_port: fakeRelayPort,
          token: null,
          correlation_id: "11111111-1111-4111-8111-111111111111",
          route: "api",
          dashboard: null,
          stream: false,
          events: [
            { seq: 0, mono_ms: 1, ev: "dial_start" },
            { seq: 1, mono_ms: 7, ev: "connected", dial_ms: 6 },
            { seq: 2, mono_ms: 9, ev: "tls_verified" },
            { seq: 3, mono_ms: 10, ev: "headers" },
            { seq: 4, mono_ms: 11, ev: "completed", read_bytes: 0, written_bytes: 0 },
            { seq: 5, mono_ms: 12, ev: "released", retained: 0 },
          ],
          at: Date.now(),
        }) + "\n",
      );
    },
    timeoutMs: 45000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.tls /m);
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "a record this run cannot bind to its own exchanges must not count as a verified handshake");
      assert.match(out, /R9\.tls's observation record is not judgeable/);
    },
  });

  // 6. the r3 tls-bound-malformed counterexample: a record that is shape-perfect AND carries a
  //    correlation id this run genuinely saw (copied from the relay's own log), but whose
  //    measurement is corrupt (dial_ms −1000000). Binding alone is not trust: the record must
  //    still validate, and a corrupt measurement is UNVERIFIED, never a PASS, never a FAIL.
  const boundObs = makeObsDir("tls-bound-malformed");
  let boundRelayPort = 0;
  const boundLog = path.join(TMP, "tls-bound-but-malformed-record-relay.log");
  await round("TLS bound but malformed record", {
    signal: t.signal,
    source: INSTRUMENTED,
    relayEnv: (relayPort) => { boundRelayPort = relayPort; return {}; },
    args: ["--only", "R9", "--observations", boundObs.dir, "--relay-build", BUILD],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    during: async (_child, { signal } = {}) => {
      const claimed = path.join(boundObs.dir, "manifest.claimed.json");
      const start = Date.now();
      while (Date.now() - start < 30000 && !signal?.aborted) {
        if (fs.existsSync(claimed)) break;
        await delay(25, signal);
      }
      if (signal?.aborted) return;
      assert.ok(fs.existsSync(claimed), "TLS bound-malformed: the check never claimed the observation directory");
      // a REAL correlation: one the relay itself logged for a request this run served
      let corr = null;
      const logStart = Date.now();
      while (Date.now() - logStart < 30000 && !signal?.aborted) {
        try {
          for (const line of fs.readFileSync(boundLog, "utf8").split("\n")) {
            const trimmed = line.trim();
            if (!trimmed.startsWith("{")) continue;
            try {
              const g = JSON.parse(trimmed);
              if (typeof g.correlation === "string" && g.correlation) { corr = g.correlation; break; }
            } catch { /* not JSON */ }
          }
        } catch { /* not written yet */ }
        if (corr) break;
        await delay(25, signal);
      }
      if (signal?.aborted) return;
      assert.ok(corr, "TLS bound-malformed: the relay never logged a correlation id for this run");
      fs.appendFileSync(
        path.join(boundObs.dir, "records.jsonl"),
        JSON.stringify({
          schema_version: 1,
          kind: "relay-check-observation",
          run_id: boundObs.runId,
          build: BUILD,
          relay_port: boundRelayPort,
          token: null,
          correlation_id: corr,
          route: "api",
          dashboard: null,
          stream: false,
          case: "",
          request_id: "GET /v1/dashboards/00000000-0000-4000-8000-000000000001/runtime/config",
          relay_base: `http://127.0.0.1:${boundRelayPort}`,
          events: [
            { seq: 0, mono_ms: 1, ev: "dial_start" },
            { seq: 1, mono_ms: 7, ev: "connected", dial_ms: -1000000 },
            { seq: 2, mono_ms: 9, ev: "tls_verified" },
            { seq: 3, mono_ms: 10, ev: "headers" },
            { seq: 4, mono_ms: 11, ev: "completed", read_bytes: 0, written_bytes: 0 },
            { seq: 5, mono_ms: 12, ev: "released", retained: 0 },
          ],
          at: Date.now(),
        }) + "\n",
      );
    },
    timeoutMs: 45000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.tls /m, "a corrupt measurement must not become a verified handshake, however real its correlation");
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "binding alone must not make a malformed record count");
      assert.doesNotMatch(out, /^  FAIL R9\.tls /m, "a malformed record is not a broken relay either");
      assert.match(out, /R9\.tls's observation record is not judgeable \(the observation record's connected event has an invalid dial_ms\)/);
    },
  });

  // 6b. the round-5 tls-wrong-exchange counterexample: a record that is shape-perfect, VALID, and
  //     carries a correlation id this run genuinely saw (copied from the relay's own log) — but
  //     whose identity names a DIFFERENT exchange: a wrong route, a wrong dashboard, a request
  //     this run never issued. Binding the correlation to "an answer this run saw" alone let this
  //     record help certify the relay's TLS acceptance; the correlation binds to the exchange it
  //     traveled on, and a record that claims another exchange's handshake is not judgeable in
  //     either direction — never a PASS, never a FAIL. Exactly round 1's topology, so pre-fix the
  //     genuine handshakes and the driven refusal WOULD carry it to a PASS: this round is the
  //     red/green proof that the identity binding is what refuses it.
  const wrongExObs = makeObsDir("tls-wrong-exchange");
  let wrongExRelayPort = 0;
  const wrongExLog = path.join(TMP, "tls-wrong-exchange-relay.log");
  await round("TLS wrong exchange", {
    signal: t.signal,
    source: INSTRUMENTED,
    relayEnv: (relayPort, standInPort) => {
      wrongExRelayPort = relayPort;
      return { ...obsEnv(wrongExObs.dir, wrongExObs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert };
    },
    args: ["--only", "R9", "--observations", wrongExObs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    during: async (_child, { signal } = {}) => {
      const claimed = path.join(wrongExObs.dir, "manifest.claimed.json");
      const start = Date.now();
      while (Date.now() - start < 30000 && !signal?.aborted) {
        if (fs.existsSync(claimed)) break;
        await delay(25, signal);
      }
      if (signal?.aborted) return;
      assert.ok(fs.existsSync(claimed), "TLS wrong exchange: the check never claimed the observation directory");
      // a REAL correlation: one the relay itself logged for a request this run served
      let corr = null;
      const logStart = Date.now();
      while (Date.now() - logStart < 30000 && !signal?.aborted) {
        try {
          for (const line of fs.readFileSync(wrongExLog, "utf8").split("\n")) {
            const trimmed = line.trim();
            if (!trimmed.startsWith("{")) continue;
            try {
              const g = JSON.parse(trimmed);
              if (typeof g.correlation === "string" && g.correlation) { corr = g.correlation; break; }
            } catch { /* not JSON */ }
          }
        } catch { /* not written yet */ }
        if (corr) break;
        await delay(25, signal);
      }
      if (signal?.aborted) return;
      assert.ok(corr, "TLS wrong exchange: the relay never logged a correlation id for this run");
      fs.appendFileSync(
        path.join(wrongExObs.dir, "records.jsonl"),
        JSON.stringify({
          schema_version: 1,
          kind: "relay-check-observation",
          run_id: wrongExObs.runId,
          build: BUILD,
          relay_port: wrongExRelayPort,
          token: null,
          correlation_id: corr,
          route: "wrong-route",
          dashboard: "wrong-dashboard",
          stream: false,
          case: "",
          request_id: "GET /unrelated",
          relay_base: `http://127.0.0.1:${wrongExRelayPort}`,
          events: [
            { seq: 0, mono_ms: 1, ev: "dial_start" },
            { seq: 1, mono_ms: 7, ev: "connected", dial_ms: 6 },
            { seq: 2, mono_ms: 9, ev: "tls_verified" },
            { seq: 3, mono_ms: 10, ev: "headers" },
            { seq: 4, mono_ms: 11, ev: "completed", read_bytes: 0, written_bytes: 0 },
            { seq: 5, mono_ms: 12, ev: "released", retained: 0 },
          ],
          at: Date.now(),
        }) + "\n",
      );
    },
    timeoutMs: 45000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.tls /m, "a record that claims another exchange's handshake must not count as a verified handshake");
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "a real correlation must not let a mislabeled record certify the TLS verdict");
      assert.doesNotMatch(out, /^  FAIL R9\.tls /m, "a mislabeled record is not a broken relay either");
      assert.match(out, /R9\.tls's observation record is not judgeable \(its correlation id [0-9a-f-]+ was seen on a different exchange/);
    },
  });

  // 6c–6e (the round-6 counterexamples: tls-case-only, tls-refused-request-only,
  // tls-missing-connected) moved to their own test() blocks directly below this test — the
  // C7 (r8) correction: a qualification guard's assertion must be reachable ALONE
  // (--test-name-pattern), because inside this test an earlier round's failing assertion
  // would abort the suite before the guard's own assertion ever ran.

  // 6f. the round-7 tls-published-wrong-case counterexample: the tokened records (the R18
  //     exchanges) wear a case this run really published — the driven TLS case — so the
  //     round-6 membership check passes and the trusted handshakes still count. The token and
  //     the case must agree on the record itself: a record wearing one case's token under
  //     another case's name describes a different exchange than either of its halves, and is
  //     never evidence, in any walk. The round runs both R9 and R18 so the lying case is one
  //     this run truly published (the pre-fix state the verdict pinned: R9.tls PASSing on
  //     the corrupted records' strength while the R18 walk refused them for the expectation
  //     alone). The R18 rows refuse the same lying records with the same message — the
  //     record's own identity, before any run-specific binding.
  // 6g. the round-7 tls-unrelated-untokened-case counterexample: the record has no token (an
  //     API exchange the manifest never tokened) but claims a case anyway — a case nothing
  //     can bind, because no token carries it and no manifest ever published it. The
  //     round-6 membership check skipped it (it only inspects tokened records), and the
  //     trusted handshakes still counted.
  // 6h. the round-7 tls-release-invalid-completed counterexample: every completed event
  //     carries measurements that cannot be true — a read_bytes that is not a number, a
  //     written_bytes that is negative. A record that already lied about one measurement
  //     cannot certify a handshake; the verdict must be UNVERIFIED, never a PASS.
  // The three rounds pool: each drives its own relay and stand-in on its own ports, and the
  // per-round cost is real (TLS handshakes, floods), so pooling keeps the wall time bounded.
  await pool([
    ({ signal } = {}) => {
      const obs = makeObsDir("tls-published-wrong-case");
      return round("TLS published wrong case", {
        signal,
        source: faultPath("tls-published-wrong-case"),
        relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
        args: ["--only", "R9,R18", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
        checkEnv: { RELAY_CHECK_PROFILE: "full" },
        timeoutMs: 60000,
        verify: (code, out) => {
          assert.equal(code, 1);
          assert.match(out, /^  UNVERIFIED R9\.tls /m, "a record wearing one case's token under another case's name must not count as a verified handshake");
          assert.doesNotMatch(out, /^  PASS R9\.tls /m, "a lying case member must never certify the TLS verdict");
          assert.doesNotMatch(out, /^  FAIL R9\.tls /m, "a lying record is not a broken relay either");
          assert.match(out, /R9\.tls's observation record is not judgeable \(the observation record's case is "R9\.tls-untrusted", not the case its token names \("R18\.(?:retained|release)"\)\)/);
          // the R18 walk refuses the same lying records on its own rows, with the same message
          assert.match(out, /^  UNVERIFIED R18\.retained .*case is "R9\.tls-untrusted", not the case its token names/m, "the R18 walk binds the record to the exchange its token names too");
        },
      });
    },
    ({ signal } = {}) => {
      const obs = makeObsDir("tls-unrelated-untokened-case");
      return round("TLS unrelated untokened case", {
        signal,
        source: faultPath("tls-unrelated-untokened-case"),
        relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
        args: ["--only", "R9", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
        checkEnv: { RELAY_CHECK_PROFILE: "full" },
        timeoutMs: 45000,
        verify: (code, out) => {
          assert.equal(code, 1);
          assert.match(out, /^  UNVERIFIED R9\.tls /m, "a record with no token claiming a case anyway must not count as a verified handshake");
          assert.doesNotMatch(out, /^  PASS R9\.tls /m, "an unbound case claim must never certify the TLS verdict");
          assert.doesNotMatch(out, /^  FAIL R9\.tls /m, "a lying record is not a broken relay either");
          assert.match(out, /R9\.tls's observation record is not judgeable \(the observation record has no token but claims the case "unrelated-case"\)/);
        },
      });
    },
    ({ signal } = {}) => {
      const obs = makeObsDir("tls-release-invalid-completed");
      return round("TLS release invalid completed", {
        signal,
        source: faultPath("tls-release-invalid-completed"),
        relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
        args: ["--only", "R9", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
        checkEnv: { RELAY_CHECK_PROFILE: "full" },
        timeoutMs: 45000,
        verify: (code, out) => {
          assert.equal(code, 1);
          assert.match(out, /^  UNVERIFIED R9\.tls /m, "a record whose completed events lie about their measurements must not count as a verified handshake");
          assert.doesNotMatch(out, /^  PASS R9\.tls /m, "impossible measurements must never certify the TLS verdict");
          assert.doesNotMatch(out, /^  FAIL R9\.tls /m, "a lying record is not a broken relay either");
          assert.match(out, /R9\.tls's observation record is not judgeable \(a completed event is missing its read\/written byte measurements\)/);
        },
      });
    },
  ], 3, { signal: t.signal });

  // 7. the untrusted half withheld: exactly round 1's topology, but the person did not pass the
  //    untrusted pair, so the check never drove the refusal. Trusted handshakes alone must NOT
  //    certify R9.tls — that is the r3 finding: schema-999-era acceptance was automatic on
  //    trusted handshakes alone. The verdict is UNVERIFIED, with the reason naming the flags.
  const withheldObs = makeObsDir("tls-untrusted-withheld");
  await round("TLS untrusted half withheld", {
    signal: t.signal,
    source: INSTRUMENTED,
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(withheldObs.dir, withheldObs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
    args: ["--only", "R9", "--observations", withheldObs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 40000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.tls the trusted handshakes alone cannot carry R9\.tls /m, "trusted handshakes alone must not certify the TLS verdict");
      assert.match(out, /Pass --stand-in-tls-untrusted-cert\/--stand-in-tls-untrusted-key \(a second certificate the relay must NOT trust\) so the check can drive that refusal too/);
      assert.match(out, /R9\.tls needs the untrusted-certificate half: pass --stand-in-tls-untrusted-cert\/--stand-in-tls-untrusted-key/, "the incomplete reason names the missing half");
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "without the untrusted pair the check must not print a TLS PASS");
      assert.doesNotMatch(out, /^ {2}FAIL /m, "nothing is wrong with the relay — the run is simply incomplete");
    },
  });

  // 8. the untrusted accepted plant: the relay's trust store holds BOTH certificates (Node
  //    accepts a bundle), so the driven exchange completes a VERIFIED handshake with the
  //    fixture's untrusted certificate and sends HTTP after it. R9.tls must FAIL on that half —
  //    an upstream whose certificate everyone trusts cannot certify the refusal. The plant is
  //    env-only (NODE_EXTRA_CA_CERTS): the source is the unmodified instrumented relay.
  const bothCerts = path.join(TMP, "standin-certs-both.pem");
  fs.writeFileSync(bothCerts, fs.readFileSync(cert, "utf8") + fs.readFileSync(certB, "utf8"));
  const accBothObs = makeObsDir("tls-untrusted-accepted");
  await round("TLS untrusted accepted", {
    signal: t.signal,
    source: INSTRUMENTED,
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(accBothObs.dir, accBothObs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: bothCerts }),
    args: ["--only", "R9", "--observations", accBothObs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 40000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^FAIL R9$/m);
      assert.match(out, /^  FAIL R9\.tls the relay verified the fixture's UNTRUSTED certificate /m, "a relay that trusts the untrusted certificate fails the refusal half");
      assert.match(out, /an upstream whose certificate everyone trusts cannot certify the refusal half$/m);
      assert.doesNotMatch(out, /^  PASS R9\.tls /m);
      assert.deepEqual(failLines(out), ["R9"], "only the TLS finding fails: everything else about the relay is correct");
    },
  });
});

// The TLS qualification guards (C7, r8): each counterexample round whose verify pins one of
// the checker's refusals is its OWN test, so --test-name-pattern reaches it alone and no other
// assertion can abort the suite before the guard's own assertion runs. Inside the TLS test
// above they were sequential awaits — a failure of an earlier round's assertion would have
// hidden the guard's state entirely, which is exactly how the r7 review's guard audit went
// unfalsified. The certificates come from the shared lazy helper; each round drives its own
// relay and stand-in on its own leased ports, exactly as it did inside the parent test.

// 6c. the round-6 tls-case-only counterexample: a REAL record — real events, a real
//     correlation, the exchange's own handshake — whose case member claims a case the
//     exchange never carried. Every record this build writes carries the lie, so the trusted
//     handshakes are as disqualified as the driven refusal; a checker that binds the
//     correlation but not the case counts a lying record as a verified handshake.
test("TLS qualification guard: tls-case-only", { timeout: 90000 }, async () => {
  const { cert, key, certB, keyB } = tlsCerts();
  const caseObs = makeObsDir("tls-case-only");
  await round("TLS case-only", {
    source: faultPath("tls-case-only"),
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(caseObs.dir, caseObs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
    args: ["--only", "R9", "--observations", caseObs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 45000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.tls /m, "a record claiming a case its exchange never carried must not count as a verified handshake");
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "a lying case member must never certify the TLS verdict");
      assert.doesNotMatch(out, /^  FAIL R9\.tls /m, "a lying record is not a broken relay either");
      assert.match(out, /R9\.tls's observation record is not judgeable \(.*case/);
    },
  });
});

// 6d. the round-6 tls-refused-request-only counterexample: the driven refusal record is real
//     — real events, a real correlation, the exchange's own refusal — but its request_id
//     names a request this run never issued. Only the driven record lies (the plant is scoped
//     to its token), so the trusted handshakes stay clean: a checker that qualifies the
//     trusted half but not the driven half lets a mislabeled refusal record certify the
//     refusal.
test("TLS qualification guard: tls-refused-request-only", { timeout: 90000 }, async () => {
  const { cert, key, certB, keyB } = tlsCerts();
  const reqObs = makeObsDir("tls-refused-request-only");
  await round("TLS refused request only", {
    source: faultPath("tls-refused-request-only"),
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(reqObs.dir, reqObs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
    args: ["--only", "R9", "--observations", reqObs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 45000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.tls /m, "a refusal record that names a request this run never issued must not certify the refusal");
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "a mislabeled refusal record must never certify the TLS verdict");
      assert.doesNotMatch(out, /^  FAIL R9\.tls /m, "a mislabeled record is not a broken relay either");
      assert.match(out, /R9\.tls's observation record is not judgeable \(the observation record's request_id is "GET \/unrelated", not "POST \/api\/v1\/dashboards\/[0-9a-f-]+\/runtime\/parameters"\)/);
    },
  });
});

// 6e. the round-6 tls-missing-connected counterexample: every TLS record this build writes
//     skips the connected stage — a handshake verdict with no dial that ever completed, a
//     lifecycle that cannot have happened. A checker that counts verdict events without
//     walking the lifecycle certifies handshakes that never dialed.
test("TLS qualification guard: tls-missing-connected", { timeout: 90000 }, async () => {
  const { cert, key, certB, keyB } = tlsCerts();
  const missObs = makeObsDir("tls-missing-connected");
  await round("TLS missing connected", {
    source: faultPath("tls-missing-connected"),
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(missObs.dir, missObs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
    args: ["--only", "R9", "--observations", missObs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 45000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.tls /m, "a record whose TLS lifecycle never completed a dial must not count as a verified handshake");
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "a missing lifecycle stage must never certify the TLS verdict");
      assert.doesNotMatch(out, /^  FAIL R9\.tls /m, "a lifecycle gap is not a broken relay either");
      assert.match(out, /R9\.tls's observation record is not judgeable \(its TLS lifecycle never shows dial_start, connected, the handshake verdict and released in order\)/);
    },
  });
});

// The r8 counterexample (the r7 verdict's C4 remainder, correction 1): a record whose token
// names a case this run really published, but whose UUID half no run ever issued — the
// manifest's published-case membership stood in for exact binding, and the forged records
// certified the trusted handshakes while the R18 walk refused them for the tokens alone. The
// binding is the run's own token ledger: every token the checker itself published, one per
// case, as it declared each case. A tokened record wearing a token outside that ledger
// describes an exchange this run never drove, and is not judgeable, in any walk.
test("TLS qualification guard: tls-unpublished-token (the r8 counterexample)", { timeout: 120000 }, async () => {
  const { cert, key, certB, keyB } = tlsCerts();
  const obs = makeObsDir("tls-unpublished-token");
  await round("TLS unpublished token", {
    source: faultPath("tls-unpublished-token"),
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
    args: ["--only", "R9,R18", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 60000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.tls /m, "a record whose token this run never published must not count as a verified handshake");
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "a forged token must never certify the TLS verdict");
      assert.doesNotMatch(out, /^  FAIL R9\.tls /m, "a lying record is not a broken relay either");
      assert.match(out, /R9\.tls's observation record is not judgeable \(its token "R18\.(?:retained|release):00000000-0000-4000-8000-000000000000" is not one this run published\)/);
      // the R18 walk refuses the same forged records on its own rows: its tokens never matched either
      assert.match(out, /^  UNVERIFIED R18\.retained .*token never matched/m, "the forged token is not the token the R18 walk waited for either");
    },
  });
});

// The r9 counterexample (the r8 verdict's correction 1): the release record re-wears the
// RETAINED exchange's genuine token — read from the run's own tokens.json, its case
// following the stolen token so the record fully impersonates the retained exchange's
// evidence — while its correlation, exchange fields and events stay its own genuine ones.
// Every run-level binding stood: the case was published, the token was issued, the
// correlation was seen, the exchange fields matched the correlation's exchange. The
// checker certified the release dial as a trusted handshake (pre-fix: "5 verified TLS
// handshake(s)"). Only the token's own exchange — the scope publishToken minted it for —
// can refuse it, and the refusal must name exactly the member that gives the record away:
// the correlation the release exchange traveled under was never seen on the exchange the
// token was published for.
test("TLS qualification guard: tls-issued-token-wrong-exchange (the r9 counterexample)", { timeout: 120000 }, async () => {
  const { cert, key, certB, keyB } = tlsCerts();
  const obs = makeObsDir("tls-issued-token-wrong-exchange");
  await round("TLS issued token wrong exchange", {
    source: faultPath("tls-issued-token-wrong-exchange"),
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
    args: ["--only", "R9,R18", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 60000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.tls /m, "a record wearing another exchange's genuine token must not count as a verified handshake");
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "an impersonated record must never certify the TLS verdict");
      assert.doesNotMatch(out, /^  FAIL R9\.tls /m, "a lying record is not a broken relay either");
      assert.match(out, /R9\.tls's observation record is not judgeable \(its token was published for another exchange: the record claims correlation_id "[^"]+" which was not seen on the exchange the token was published for\)/);
      // the release exchange's own record is gone (it wears the retained token now), so the
      // R18.release row refuses it for the missing token — the retained row is not over-pinned
      assert.match(out, /^  UNVERIFIED R18\.release .*token never matched/m, "the release token's own record never arrived: the dial's row is honestly unverified");
    },
  });
});

// The r10 counterexample (the r9 verdict's C4): an earlier genuine parameters record — this
// run's own request, dial, verified handshake and HTTP completion, riding a correlation the
// run genuinely saw — re-wears the DRIVEN untrusted-certificate token the checker itself
// published for its own refusal dial. Every run-level binding the record can carry is true;
// the one member it cannot have is the driven dial's correlation, because the handshake it
// rides was refused before any HTTP byte, and the relay's log is the only independent
// account of that one dial. The token's scope — bound to exactly the correlations the
// untrusted window's log slice found — must refuse it as not judgeable: never a FAIL on
// measurements that were not the driven exchange's own (the r9 defect), never a PASS.
// The round is R7,R9,R18: R7's parameters POST is the earlier genuine record the plant
// copies, and the R18.release write is where it fires — after every exchange it needs is
// already on disk.
test("TLS qualification guard: tls-driven-token-wrong-exchange (the r10 counterexample)", { timeout: 120000 }, async () => {
  const { cert, key, certB, keyB } = tlsCerts();
  const obs = makeObsDir("tls-driven-token-wrong-exchange");
  await round("TLS driven token wrong exchange", {
    source: faultPath("tls-driven-token-wrong-exchange"),
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
    args: ["--only", "R7,R9,R18", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 60000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.tls /m, "a record re-wearing the driven token must not be measured as the driven exchange's evidence");
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "an impersonated record must never certify the TLS verdict");
      assert.doesNotMatch(out, /^  FAIL R9\.tls /m, "a lying record is not a broken relay either — the r9 defect must not return");
      assert.match(out, /R9\.tls's observation record is not judgeable \(its token was published for another exchange: the record claims correlation_id "[^"]+" which was not seen on the exchange the token was published for\)/);
      // the substitution is proven to have landed: the plant's own copy, re-wearing the
      // driven token, is the record the refusal names — without it this guard would be
      // vacuously green on the honest UNVERIFIED (the connect-timer row) instead
      const recs = fs.readFileSync(path.join(obs.dir, "records.jsonl"), "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l));
      const worn = recs.filter((r) => typeof r.token === "string" && r.token.startsWith("R9.tls-untrusted:"));
      assert.equal(worn.length, 2, "the driven exchange's own record and the plant's copy both wear the token");
      const tokens = JSON.parse(fs.readFileSync(path.join(obs.dir, "tokens.json"), "utf8"));
      const drivenToken = tokens.findLast((x) => x.case === "R9.tls-untrusted").token;
      const copy = worn.find((r) => r.token === drivenToken && r.events.some((e) => e.ev === "tls_verified") && r.events.every((e) => e.ev !== "tls_refused"));
      assert.ok(copy, "the plant's copy is an HTTP-completed record: no tls_refused, a verified handshake");
      assert.notEqual(copy.correlation_id, null, "the copy claims a genuine correlation from the exchange it came from");
      // the genuine driven record (the refused dial) is still there and still judged: the
      // refusal is what the PASS would certify were the record not substituted
      assert.ok(worn.some((r) => r !== copy && r.events.some((e) => e.ev === "tls_refused")), "the driven dial's own refused record stays on disk");
      // the R18 rows are not over-pinned: the release record's write fired the plant, and
      // the release row itself still resolves on its own genuine record
      assert.match(out, /^  PASS R18\.release /m, "the genuine release record is untouched: only the appended copy wears the driven token");
    },
  });
});

// The r10 mutation red: the same plant against the checker copy whose driven-token binding
// is removed (both the walk's missing-binding refusals and the binding that sets the
// window's correlations). The scope's correlations stays null — the r9 shape — the member
// is never judged, the substituted record QUALIFIES, and the verdict measures HTTP the
// driven exchange never sent: the r9 defect text, a FAIL where the guard above pins an
// UNVERIFIED refusal. This is that guard's assertion turning red under the exact removal
// it exists to pin; the committed checker's green is the guard above.
test("TLS qualification mutation red: binding removed, the r9 defect returns", { timeout: 120000 }, async () => {
  const { cert, key, certB, keyB } = tlsCerts();
  const obs = makeObsDir("tls-driven-token-wrong-exchange-mutated");
  await round("TLS driven token wrong exchange mutated", {
    source: faultPath("tls-driven-token-wrong-exchange"),
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
    args: ["--only", "R7,R9,R18", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    exe: R10_BINDING_REMOVED,
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 60000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  FAIL R9\.tls /m, "with the binding removed the substituted record is measured, not refused");
      assert.match(out, /the relay sent HTTP upstream after the fixture's untrusted certificate was rejected — it must refuse the handshake before any HTTP byte/m, "the exact r9 defect: measurements that were not the driven exchange's own");
      assert.doesNotMatch(out, /^  UNVERIFIED R9\.tls /m, "the guard's own pinned verdict is gone under the mutation — this is the assertion that flips");
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "the mutation degrades to FAIL, never to a silent PASS");
    },
  });
});

// The r11 driver: the genuine concurrent exchange. It polls the delay fault's marker (written
// the moment the driven record's write is scheduled), waits 150 ms — tls-restore is a control
// round-trip away, so this second request rides trusted TLS again — then POSTs the same
// parameters route the driven dial used, and leaves its own evidence for the verify steps:
// the request's outcome and the issue window the substitution must fall inside.
const tlsSecondExchange = (obs, getRp) => async (_child, { signal } = {}) => {
  const deadline = Date.now() + 10000;
  while (!fs.existsSync(path.join(obs.dir, "delayed")) && !signal?.aborted) {
    if (Date.now() > deadline) throw new Error("no driven dial: the delay marker never landed");
    await delay(5, signal);
  }
  if (signal?.aborted) return;
  await delay(150, signal);
  if (signal?.aborted) return;
  const driven = JSON.parse(fs.readFileSync(path.join(obs.dir, "tokens.json"), "utf8")).findLast((x) => x.case === "R9.tls-untrusted");
  const issuedAt = Date.now();
  // the accept header is the browser's own duty: R7.closed-set inspects every API request of
  // the run (the relay forwards the browser's accept upstream), so a driver request without
  // one would manufacture a violation the relay never made
  const res = await sendHttpRequest(
    http,
    { hostname: "127.0.0.1", port: getRp(), path: driven.request_id.slice(5), method: "POST", headers: { "x-example-user": "person-1", "accept": "application/json", "content-type": "application/json" }, signal },
    "{}",
    (r) => r,
  );
  assert.equal(res.statusCode, 200, "the second genuine request rides trusted TLS: it must complete");
  fs.writeFileSync(path.join(obs.dir, "extra-request.json"), JSON.stringify({ status: res.statusCode, issuedAt, completedAt: Date.now() }));
};

// The r11 counterexample (the r10 verdict's correction 2): a genuine concurrent exchange —
// this run's own request, dial, verified handshake and HTTP completion over trusted TLS,
// landing INSIDE the untrusted window because the delay fault holds the driven record's
// write back — has its record re-worn with the driven token at the release write. Every
// run-level binding the copy carries is true, and unlike the r10 substitution its
// correlation genuinely landed inside the window: only the pairing with the driven
// exchange's own response status (r11's correction) keeps the copy's correlation out of the
// token's scope, so the copy is refused as not judgeable — never a FAIL on measurements
// that were not the driven dial's own, never a PASS.
test("TLS qualification guard: tls-driven-token-concurrent-exchange (the r11 counterexample)", { timeout: 120000 }, async () => {
  const { cert, key, certB, keyB } = tlsCerts();
  const obs = makeObsDir("tls-driven-token-concurrent-exchange");
  let rp;
  await round("TLS driven token concurrent exchange", {
    source: faultPath("tls-driven-token-concurrent-exchange"),
    relayEnv: (relayPort, standInPort) => { rp = relayPort; return { ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }; },
    args: ["--only", "R7,R9,R18", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 60000,
    during: tlsSecondExchange(obs, () => rp),
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.tls /m, "a record re-wearing the driven token over a concurrent exchange must not be measured as the driven exchange's evidence");
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "an impersonated record must never certify the TLS verdict");
      assert.doesNotMatch(out, /^  FAIL R9\.tls /m, "the r11 defect is the r9 defect's return: a FAIL on measurements that were not the driven exchange's own");
      assert.match(out, /R9\.tls's observation record is not judgeable \(its token was published for another exchange: the record claims correlation_id "[^"]+" which was not seen on the exchange the token was published for\)/, "the copy's correlation is the concurrent exchange's own — the status pairing keeps it out of the driven scope");
      // the substitution is proven to have landed, and to be the CONCURRENT exchange's own
      // record: without this the guard would be vacuously green on the honest UNVERIFIED
      const recs = fs.readFileSync(path.join(obs.dir, "records.jsonl"), "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l));
      const worn = recs.filter((r) => typeof r.token === "string" && r.token.startsWith("R9.tls-untrusted:"));
      assert.equal(worn.length, 2, "the driven exchange's own record and the plant's copy both wear the token");
      const tokens = JSON.parse(fs.readFileSync(path.join(obs.dir, "tokens.json"), "utf8"));
      const drivenToken = tokens.findLast((x) => x.case === "R9.tls-untrusted").token;
      const copy = worn.find((r) => r.token === drivenToken && r.events.some((e) => e.ev === "tls_verified") && r.events.every((e) => e.ev !== "tls_refused"));
      assert.ok(copy, "the plant's copy is an HTTP-completed record: no tls_refused, a verified handshake");
      const extra = JSON.parse(fs.readFileSync(path.join(obs.dir, "extra-request.json"), "utf8"));
      assert.ok(copy.at >= extra.issuedAt && copy.at <= extra.completedAt + 50, "the substituted record IS the concurrent request issued inside the window");
      const real = worn.find((r) => r !== copy);
      assert.ok(real && real.events.some((e) => e.ev === "tls_refused"), "the driven dial's own refused record stays on disk");
      assert.notEqual(real.correlation_id, copy.correlation_id, "the two exchanges' correlations are genuinely different");
      // the R18 rows are not over-pinned: the release record's write fired the plant, and the
      // release row itself still resolves on its own genuine record
      assert.match(out, /^  PASS R18\.release /m, "the genuine release record is untouched: only the appended copy wears the driven token");
    },
  });
});

// The r11 honest control: the same delay, the same genuine concurrent exchange inside the
// window, but NO re-wear — the honest shape the counterexample was carved out of. The
// corrected scan pairs the driven exchange's own response status, so the concurrent line
// (a 200) never enters the driven scope and the driven dial's refusal verdict stands: the
// correction must cost the honest flow nothing.
test("TLS qualification guard: tls-driven-record-delayed (the r11 honest control)", { timeout: 120000 }, async () => {
  const { cert, key, certB, keyB } = tlsCerts();
  const obs = makeObsDir("tls-driven-record-delayed");
  let rp;
  await round("TLS driven record delayed", {
    source: faultPath("tls-driven-record-delayed"),
    relayEnv: (relayPort, standInPort) => { rp = relayPort; return { ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }; },
    args: ["--only", "R7,R9,R18", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 60000,
    during: tlsSecondExchange(obs, () => rp),
    verify: (code, out) => {
      // no exit-code assertion: the round is partial (--only), so like every counterexample
      // round above it exits 1 — R9.connect-timer needs --expect-pending-connect and
      // R9.no-headers needs --slow, and the honest control pins the R9.tls row itself, the
      // verdict the counterexample would have stolen (the reviewer's control recorded the
      // same shape: code 1, R9.tls PASS)
      assert.match(out, /^  PASS R9\.tls the relay completed \d+ verified TLS handshake\(s\) upstream, each bound to an answer this run saw, and refused the fixture's untrusted certificate before any HTTP byte$/m, "a genuine concurrent exchange inside the window must not unseat the driven dial's own refusal verdict");
      assert.doesNotMatch(out, /^  (UNVERIFIED|FAIL) R9\.tls /m, "the honest flow keeps its verdict");
      // the concurrent exchange really happened inside the window: its own untokened record
      // is on disk — without this the control would prove nothing about the window itself
      const recs = fs.readFileSync(path.join(obs.dir, "records.jsonl"), "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l));
      const extra = JSON.parse(fs.readFileSync(path.join(obs.dir, "extra-request.json"), "utf8"));
      assert.ok(recs.some((r) => r.token === null && Array.isArray(r.events) && r.events.some((e) => e.ev === "tls_verified") && r.at >= extra.issuedAt && r.at <= extra.completedAt + 50), "the concurrent request's own record is on disk inside the window");
    },
  });
});

// The r11 ambiguity refusal: a second line with the driven exchange's own response status
// lands inside the window (the driver writes it straight into the relay's log — the
// checker's only independent account). The scan cannot tell which completion line is the
// request it drove, so the association itself is ambiguous — and an ambiguous association
// is never over-admitted: the token's record is refused as unbound, never bound to a
// guessed line. (A positive test of the corrected checker: the r9-era checker bound the
// multi-member set, and a set-binding over a same-status pair judges the wrong member.)
test("TLS qualification guard: a second same-status line in the window (the r11 ambiguity refusal)", { timeout: 120000 }, async () => {
  const { cert, key, certB, keyB } = tlsCerts();
  const obs = makeObsDir("tls-driven-window-ambiguous");
  const name = "TLS driven window ambiguous";
  await round(name, {
    source: faultPath("tls-driven-record-delayed"),
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
    args: ["--only", "R7,R9,R18", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 60000,
    during: async (_child, { signal } = {}) => {
      const deadline = Date.now() + 10000;
      while (!fs.existsSync(path.join(obs.dir, "delayed")) && !signal?.aborted) {
        if (Date.now() > deadline) throw new Error("no driven dial: the delay marker never landed");
        await delay(5, signal);
      }
      if (signal?.aborted) return;
      await delay(150, signal);
      if (signal?.aborted) return;
      // a second line with the driven request's own response status lands inside the window:
      // the log alone cannot tell which completion is the request the checker drove
      const driven = JSON.parse(fs.readFileSync(path.join(obs.dir, "tokens.json"), "utf8")).findLast((x) => x.case === "R9.tls-untrusted");
      fs.appendFileSync(path.join(TMP, `${slug(name)}-relay.log`), JSON.stringify({ route: driven.route, dashboard: driven.dashboard, status: 502, ms: 12, bytes: 0, correlation: crypto.randomUUID(), left: false }) + "\n");
    },
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.tls /m, "an ambiguous window must not produce a verdict on the driven dial either way");
      assert.match(out, /R9\.tls's observation record is not judgeable \(its token's exchange was never bound to its correlation: the untrusted window's log scan found 2 parameters lines for dashboard .+ completing with status 502, and the driver observed exactly one request — which line is that request's own completion cannot be told apart, and an ambiguous association is never over-admitted\)/, "the refusal names the ambiguity itself: two same-status lines, one observed request");
      assert.doesNotMatch(out, /^  (PASS|FAIL) R9\.tls /m, "a guessed line must never certify or convict");
    },
  });
});

// The r11 mutation red: the same concurrent plant against the checker copy minus the
// association (the scan's status pairing AND the ambiguity refusal). The re-worn copy's
// correlation is IN the window's set, the copy QUALIFIES, and the verdict measures HTTP
// the driven exchange never sent: the r9 defect text, a FAIL where the guards above pin
// UNVERIFIED refusals. This is those guards' assertion turning red under the exact removal
// it exists to pin; the committed checker's green is the guards above.
test("TLS qualification mutation red: association removed, the concurrent copy is measured", { timeout: 120000 }, async () => {
  const { cert, key, certB, keyB } = tlsCerts();
  const obs = makeObsDir("tls-driven-token-concurrent-exchange-mutated");
  let rp;
  await round("TLS driven token concurrent exchange mutated", {
    source: faultPath("tls-driven-token-concurrent-exchange"),
    relayEnv: (relayPort, standInPort) => { rp = relayPort; return { ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }; },
    args: ["--only", "R7,R9,R18", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
    exe: R11_ASSOCIATION_REMOVED,
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 60000,
    during: tlsSecondExchange(obs, () => rp),
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  FAIL R9\.tls /m, "with the association removed the concurrent copy is measured, not refused");
      assert.match(out, /the relay sent HTTP upstream after the fixture's untrusted certificate was rejected — it must refuse the handshake before any HTTP byte/m, "the exact r9 defect: measurements that were not the driven exchange's own");
      assert.doesNotMatch(out, /^  UNVERIFIED R9\.tls /m, "the guards' own pinned verdict is gone under the mutation — this is the assertion that flips");
      assert.doesNotMatch(out, /^  PASS R9\.tls /m, "the mutation degrades to FAIL, never to a silent PASS");
    },
  });
});

// ------------------------------------------------------------------------------------------------ the connect-deadline probe

test("R9.connect-timer: the --expect-pending-connect probe measures the ceiling honestly", { timeout: 3 * 60 * 1000 }, async (t) => currentSignalStore.run(t.signal, async () => {
  // The tool hosts the pending listener itself: a loopback child with backlog 1 and a blocked
  // event loop, its accept queue filled with held connections, so the relay's dials stay
  // pending — deterministically, on any network, without dialing any external address. The
  // duration is measured from the relay's own monotonic observation record (dial_start →
  // released), never from browser wall time.
  const probeSchedule = [{ case: "R9.connect-timer" }];

  // 1. the honest measurement: the relay cuts its pending dial at its 100 ms fast ceiling and
  //    the duration lands inside the window; the record itself shows a dial that never
  //    completed, which is what makes the measurement connect-deadline evidence.
  {
    const obs = makeObsDir("probe-in-window", { schedule: probeSchedule });
    await roundWithExtraPort("probe in window", (p) => ({
      source: INSTRUMENTED,
      relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
      args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
      timeoutMs: 30000,
      verify: (code, out) => {
        assert.equal(code, 1, "the probe PASS still exits 1: the run is honestly incomplete (it stopped after the probe)");
        assert.match(out, /^  PASS R9\.connect-timer /m);
        assert.match(out, /stayed pending \d+ ms before the relay abandoned it with 502 proxy\.upstream_unreachable \(expected 100 ± 10\/100, measured from the relay's own monotonic dial_start → released events\)/);
        assert.match(out, /the run stopped after the connect-deadline probe \(--expect-pending-connect\)/);
        // #1124 E-1: the probe's report carries the end user's obligation too, as R7's only row.
        assert.match(out, /^MANUAL R7$/m, "E-1: the probe's R7 line holds only the MANUAL row");
        assert.deepEqual(r7HumanRows(out), [{ id: "R7.end-user", status: "MANUAL", text: R7_END_USER_TEXT }], "E-1: one MANUAL R7.end-user line with its sentence");
        assert.match(out, /^RESULT: .* — INCOMPLETE: the run stopped after the connect-deadline probe \(--expect-pending-connect\)$/m, "E-1: the probe's one incomplete reason, as before");
      },
    }));
    const records = fs.readFileSync(path.join(obs.dir, "records.jsonl"), "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l));
    const mine = records.filter((r) => r.case === "R9.connect-timer");
    assert.equal(mine.length, 1, "exactly one record is tokened to the probe's case");
    const evs = mine[0].events.map((e) => e.ev);
    assert.equal(evs[0], "dial_start", "the record begins with the dial");
    assert.ok(evs.includes("released"), "the record shows the dial's release");
    assert.ok(!evs.includes("connected"), "the dial stayed pending: no connected event, or the measurement is not deadline evidence");
  }

  // 2. a deadline shorter than the profile's ceiling: the duration lands before the window
  //    opens, and the probe must call the deadline misconfigured instead of crediting it.
  {
    const obs = makeObsDir("probe-too-short", { schedule: probeSchedule });
    await roundWithExtraPort("probe deadline too short", (p) => ({
      source: INSTRUMENTED,
      relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}`, RELAY_CONNECT_MS: "50" }),
      args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
      timeoutMs: 30000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  FAIL R9\.connect-timer /m);
        assert.match(out, /too early for the 100 ms ceiling \(± 10\/100\) — either the connect deadline is configured too short, or the upstream refused instantly instead of staying pending/);
      },
    }));
  }

  // 3. an answer deadline shorter than the connect ceiling: the total-answer timer fires first
  //    and the browser gets a 504 while the dial is still pending — a different misconfiguration,
  //    and the probe must name it instead of reading the 504 as a connect-deadline PASS.
  {
    const obs = makeObsDir("probe-answer-first", { schedule: probeSchedule });
    await roundWithExtraPort("probe answer deadline first", (p) => ({
      source: INSTRUMENTED,
      relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}`, RELAY_CONNECT_MS: "600" }),
      args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
      timeoutMs: 30000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  FAIL R9\.connect-timer /m);
        assert.match(out, /cut its pending dial after \d+ ms with 504 proxy\.upstream_timeout — the total-answer deadline fired first/);
      },
    }));
  }

  // 4. a deadline that never fires: the relay holds the dial past the probe's bound. Every relay
  //    timer is stretched, not just the connect one: a relay that still holds an answer deadline
  //    would answer 504 from that timer and the probe would report the wrong finding (a foreign
  //    deadline fired) instead of no deadline at all.
  {
    await roundWithExtraPort("probe deadline removed", (p) => ({
      relayEnv: () => ({ DP_BASE_URL: `http://127.0.0.1:${p}`, RELAY_CONNECT_MS: "600000", RELAY_HEADERS_MS: "600000", RELAY_ANSWER_MS: "600000", RELAY_SILENCE_MS: "600000" }),
      args: ["--expect-pending-connect", String(p)],
      timeoutMs: 30000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  FAIL R9\.connect-timer /m);
        assert.match(out, /the relay never gave up within 5200 ms — the connect deadline looks removed/);
      },
    }));
  }

  // 5a. no --observations: the 502 arrives but the duration cannot be measured without the
  //     relay's record, and the check must say UNVERIFIED instead of guessing (D6).
  {
    await roundWithExtraPort("probe without observations", (p) => ({
      source: INSTRUMENTED,
      relayEnv: () => ({ DP_BASE_URL: `http://127.0.0.1:${p}` }),
      args: ["--expect-pending-connect", String(p)],
      timeoutMs: 30000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  UNVERIFIED R9\.connect-timer /m);
        assert.match(out, /the dial's duration could not be measured without the relay's observation record — re-run with --observations/);
      },
    }));
  }

  // 5b. an uninstrumented relay (the reference build) with --observations: it answers the 502 in
  //     window but leaves no observation record, and the duration stays unmeasured — UNVERIFIED,
  //     not a wall-time guess.
  {
    const obs = makeObsDir("probe-no-record", { schedule: probeSchedule });
    await roundWithExtraPort("probe without a record", (p) => ({
      relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
      args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
      timeoutMs: 30000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  UNVERIFIED R9\.connect-timer /m);
        assert.match(out, /but no observation record was left for this dial/);
      },
    }));
  }

  // 5c–5f (the round-5/6/7 counterexamples: probe-wrong-request, probe-wrong-correlation,
  // probe-negative-release, probe-no-log) moved to their own test() blocks directly below
  // this test — the C7 (r8) correction: a qualification guard's assertion must be reachable
  // ALONE (--test-name-pattern), because inside this test an earlier round's failing
  // assertion would abort the suite before the guard's own assertion ever ran.

  // 6. the full profile's own ceiling: production timers on both sides (the relay's built-in
  //    5 s connect, the check's full-profile tolerances), measured the same way. This round
  //    runs in BOTH suites: it is the one that proves the production number, not the fast one.
  {
    const obs = makeObsDir("probe-full-profile", { schedule: probeSchedule });
    await roundWithExtraPort("probe full profile in window", (p) => ({
      source: INSTRUMENTED,
      fast: false,
      relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
      args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
      checkEnv: { RELAY_CHECK_PROFILE: "full" },
      timeoutMs: 90000,
      verify: (code, out) => {
        assert.equal(code, 1, "the probe PASS still exits 1: the run is honestly incomplete (it stopped after the probe)");
        assert.match(out, /^  PASS R9\.connect-timer /m);
        assert.match(out, /stayed pending \d+ ms before the relay abandoned it with 502 proxy\.upstream_unreachable \(expected 5000 ± 100\/1000, measured from the relay's own monotonic dial_start → released events\)/);
      },
    }));
  }

  // 7. the wiring fault: the relay's upstream is an answering stand-in (this round starts one
  //    itself; a probe-mode check never starts its own), so the dial never pends and the probe
  //    must refuse to measure — naming the fix, not blaming the deadline.
  await withSlots(2, async (leaseA, leaseB) => {
    const p = EXTRA_PORT_BASE + leaseA.seq;
    const ansPort = EXTRA_PORT_BASE + leaseB.seq;
    leaseA.ports.push(p);
    leaseB.ports.push(ansPort);
    await assertPortFree(p, "pending fixture");
    await assertPortFree(ansPort, "answering stand-in");
    const standIn = spawn(process.execPath, [STAND_IN, "--port", String(ansPort), "--control-port", "0"], { stdio: ["ignore", "pipe", "pipe"] });
    leaseB.children.push(standIn);
    await waitForStandInReady(standIn, /listening on [^\r\n]*\r?\n/, "probe wiring", 10000, t.signal);
    await roundOn(leaseA, "probe wiring fault", {
      signal: t.signal,
      relayEnv: () => ({ DP_BASE_URL: `http://127.0.0.1:${ansPort}` }),
      args: ["--expect-pending-connect", String(p)],
      timeoutMs: 30000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^  FAIL R9\.connect-timer /m);
        assert.match(out, /its upstream answered instead of staying pending; point the relay's upstream \(DP_BASE_URL\) at http:\/\/127\.0\.0\.1:\d+/);
      },
    });
  }, { signal: t.signal });
}));

// The probe qualification guards (C7, r8): each counterexample round whose verify pins one of
// the probe's refusals is its OWN test, so --test-name-pattern reaches it alone and no other
// assertion can abort the suite before the guard's own assertion runs. Each guard leases its
// pending-fixture port alongside its relay/stand-in ports on one slot through roundWithExtraPort.
const probeGuardSchedule = [{ case: "R9.connect-timer" }];

// 5c. the round-5 probe-wrong-request counterexample: the record arrives, tokened and caseed
//     for this dial, but it names a different exchange — a wrong route, a wrong dashboard, a
//     request this run never issued. Binding to the token alone would measure another
//     exchange's timeline and call it this dial's deadline; the probe binds the record to the
//     dial it actually made, and the verdict is UNVERIFIED, never a PASS.
test("R9.connect-timer qualification guard: probe-wrong-request", { timeout: 60000 }, async () => {
  const obs = makeObsDir("probe-wrong-request", { schedule: probeGuardSchedule });
  await roundWithExtraPort("probe wrong request", (p) => ({
    source: faultPath("probe-wrong-request"),
    relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
    args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
    timeoutMs: 30000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.connect-timer /m);
      assert.match(out, /the observation record's request_id is "GET \/unrelated", not "POST \/api\/v1\/dashboards\/[^"]+\/runtime\/parameters"/);
      assert.doesNotMatch(out, /^  PASS R9\.connect-timer /m, "a record from another exchange must never certify this dial's deadline");
    },
  }));
});

// 5d. the round-6 probe-wrong-correlation counterexample: the record arrives, tokened and
//     caseed for this dial, its request exactly this dial's — but it wears a correlation id
//     this run never issued. The pending upstream never answers, so the 502 envelope the
//     dial received carries no correlation id to read back; the only independent account of
//     which correlation this dial owned is the relay's own log, and the record must be bound
//     to it. Measuring a fabricated (or another exchange's) timeline would certify a
//     deadline this run never observed.
test("R9.connect-timer qualification guard: probe-wrong-correlation", { timeout: 60000 }, async () => {
  const obs = makeObsDir("probe-wrong-correlation", { schedule: probeGuardSchedule });
  await roundWithExtraPort("probe wrong correlation", (p) => ({
    source: faultPath("probe-wrong-correlation"),
    relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
    args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
    timeoutMs: 30000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.connect-timer /m);
      assert.match(out, /the observation record's correlation_id "unrelated-correlation" is not one this run saw for this exchange/);
      assert.doesNotMatch(out, /^  PASS R9\.connect-timer /m, "a record wearing a correlation this run never issued must never certify this dial's deadline");
    },
  }));
});

// 5e. the round-6 probe-negative-release counterexample: the record is this dial's own —
//     tokened, caseed, its correlation exactly one the relay logged — but its released event
//     reports a negative retained byte count, a measurement that cannot be true. A record
//     that lied about one measurement is not evidence of anything: a checker that subtracts
//     dial_start from released without qualifying the measurement certifies a deadline from
//     a record that already lied.
test("R9.connect-timer qualification guard: probe-negative-release", { timeout: 60000 }, async () => {
  const obs = makeObsDir("probe-negative-release", { schedule: probeGuardSchedule });
  await roundWithExtraPort("probe negative release", (p) => ({
    source: faultPath("probe-negative-release"),
    relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
    args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
    timeoutMs: 30000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.connect-timer /m);
      assert.match(out, /released event carries an invalid retained byte count \(-1\)/);
      assert.doesNotMatch(out, /^  PASS R9\.connect-timer /m, "a negative release measurement must never certify this dial's deadline");
    },
  }));
});

// 5f. the round-7 no-log counterexample: exactly 5d's wrong-correlation producer, but the
//     check was not pointed at the relay's log. The pending upstream never answers, so the
//     502 envelope the dial received carries no correlation id to read back — the record's
//     own timeline is the only account left, and a record that already wears a correlation
//     this run never issued cannot be cross-checked against anything. Without the log the
//     dial's applicable identity cannot be independently bound, and the verdict must be
//     UNVERIFIED — never a PASS measured from the record's own clock (the pre-fix state:
//     the wrong-correlation record measured 101 ms and certified the deadline).
test("R9.connect-timer qualification guard: probe-no-log", { timeout: 60000 }, async () => {
  const obs = makeObsDir("probe-no-log", { schedule: probeGuardSchedule });
  await roundWithExtraPort("probe without the relay's log", (p) => ({
    source: faultPath("probe-wrong-correlation"),
    relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
    args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
    omitLog: true,
    timeoutMs: 30000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.connect-timer /m, "a dial whose correlation cannot be independently bound must not certify the deadline");
      assert.match(out, /the dial's correlation could not be independently bound/, "the reason names the missing independent account");
      assert.match(out, /the relay's log \(--log <file>, with the parameters line for this dashboard\) is the only independent account/, "the reason says what to re-run with");
      assert.doesNotMatch(out, /^  PASS R9\.connect-timer /m, "a record that cannot be cross-checked must never measure the deadline");
    },
  }));
});

// The r8 counterexamples (the r7 verdict's C4 remainders, correction 2): a record that is
// this dial's own — tokened, caseed, bound, its correlation one the relay logged — but
// carrying an event with a measurement that cannot be true: a completed answer for a dial
// that never left the pending state (its read/written byte counts are not numbers), and a
// completed read whose byte count is not a number. The schema helper the TLS walk already
// applied (validateEventMeasurements) was never applied on the pending path, so the dial's
// deadline was measured from a record that had already lied. The plants re-seq and re-mono
// the events so every other validation still passes: ONLY the measurement schema fires.
test("R9.connect-timer qualification guard: probe-invalid-completed (the r8 counterexample)", { timeout: 60000 }, async () => {
  const obs = makeObsDir("probe-invalid-completed", { schedule: probeGuardSchedule });
  await roundWithExtraPort("probe invalid completed measurement", (p) => ({
    source: faultPath("probe-invalid-completed"),
    relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
    args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
    timeoutMs: 30000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.connect-timer /m, "a record carrying an impossible measurement must not certify this dial's deadline");
      assert.match(out, /the relay answered 502 proxy\.upstream_unreachable but its record is not judgeable evidence of this dial: a completed event is missing its read\/written byte measurements/);
      assert.doesNotMatch(out, /^  PASS R9\.connect-timer /m, "a lying measurement must never certify this dial's deadline");
    },
  }));
});

test("R9.connect-timer qualification guard: probe-invalid-read (the r8 counterexample)", { timeout: 60000 }, async () => {
  const obs = makeObsDir("probe-invalid-read", { schedule: probeGuardSchedule });
  await roundWithExtraPort("probe invalid read measurement", (p) => ({
    source: faultPath("probe-invalid-read"),
    relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
    args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
    timeoutMs: 30000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.connect-timer /m, "a record carrying an impossible measurement must not certify this dial's deadline");
      assert.match(out, /the relay answered 502 proxy\.upstream_unreachable but its record is not judgeable evidence of this dial: a read_completed event carries an invalid byte count/);
      assert.doesNotMatch(out, /^  PASS R9\.connect-timer /m, "a lying measurement must never certify this dial's deadline");
    },
  }));
});

// The r9 probe counterexamples (the r8 verdict's correction 2): a record that is this
// dial's own — tokened, caseed, bound, its correlation one the relay logged — but whose
// pending lifecycle is not ONE dial at all. A pending dial is exactly one dial_start and
// one released with nothing between and nothing after: the dial never connected, so there
// is no writer to pause, no headers to arrive, no read to complete. The first plant puts a
// released twin carrying a byte count that cannot be true AHEAD of the genuine release —
// the old consumer measured the LAST released, and measured it clean; the schema helper now
// judges every released the record carries. The second adds a second dial_start: two dials
// in one record, measured as one dial's own timeline. The third appends a writer_paused
// after the release — a stage a dial that never connected cannot have. None is a
// measurement of anything, so the verdict is UNVERIFIED in every case.
test("R9.connect-timer qualification guard: probe-duplicate-release-invalid (the r9 counterexample)", { timeout: 60000 }, async () => {
  const obs = makeObsDir("probe-duplicate-release-invalid", { schedule: probeGuardSchedule });
  await roundWithExtraPort("probe duplicate release invalid", (p) => ({
    source: faultPath("probe-duplicate-release-invalid"),
    relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
    args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
    timeoutMs: 30000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.connect-timer /m, "a record carrying a second release that lies must not certify this dial's deadline");
      assert.match(out, /the relay answered 502 proxy\.upstream_unreachable but its record is not judgeable evidence of this dial: a released event carries an invalid retained byte count \(-1\)/);
      assert.doesNotMatch(out, /^  PASS R9\.connect-timer /m, "a lying measurement must never certify this dial's deadline");
    },
  }));
});

test("R9.connect-timer qualification guard: probe-duplicate-dial (the r9 counterexample)", { timeout: 60000 }, async () => {
  const obs = makeObsDir("probe-duplicate-dial", { schedule: probeGuardSchedule });
  await roundWithExtraPort("probe duplicate dial", (p) => ({
    source: faultPath("probe-duplicate-dial"),
    relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
    args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
    timeoutMs: 30000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.connect-timer /m, "a record showing two dials must not certify this dial's deadline");
      assert.match(out, /the relay answered 502 proxy\.upstream_unreachable but its record for this dial shows 2 dial_start and 1 released events — a pending dial is exactly one dial_start and one release, so the record is not judgeable evidence of its duration/);
      assert.doesNotMatch(out, /^  PASS R9\.connect-timer /m, "a record that is not one dial must never measure the deadline");
    },
  }));
});

test("R9.connect-timer qualification guard: probe-write-after-release (the r9 counterexample)", { timeout: 60000 }, async () => {
  const obs = makeObsDir("probe-write-after-release", { schedule: probeGuardSchedule });
  await roundWithExtraPort("probe write after release", (p) => ({
    source: faultPath("probe-write-after-release"),
    relayEnv: () => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `http://127.0.0.1:${p}` }),
    args: ["--expect-pending-connect", String(p), "--observations", obs.dir, "--relay-build", BUILD],
    timeoutMs: 30000,
    verify: (code, out) => {
      assert.equal(code, 1);
      assert.match(out, /^  UNVERIFIED R9\.connect-timer /m, "a record carrying a stage a pending dial cannot have must not certify this dial's deadline");
      assert.match(out, /the relay answered 502 proxy\.upstream_unreachable but its record for this dial shows a writer_paused event a pending dial cannot carry — the dial never connected, so there is no writer to pause and no stage may sit between dial_start and released or follow the release; the record is not judgeable evidence of its duration/);
      assert.doesNotMatch(out, /^  PASS R9\.connect-timer /m, "a record with a stage the dial never reached must never measure the deadline");
    },
  }));
});
}

// ------------------------------------------------------------------------------------------------ the full profile (standalone only)

// The historical rounds cannot live in the fast suite: against the pre-#1119 relay the
// combined run itself takes ~5 minutes (the old relay's undici fetch hangs 300 s on the
// no-headers exchange and dies of an unhandled rejection, and the check keeps reporting
// through it - R16 arrives after the death and is honestly unverified). The bug #1119
// actually fixed needs the heartbeat stimulus to flow, so it gets its own scoped round
// where the old relay stays alive.
if (FULL) {
  const full = test; // the alias is outside editorJsTest's ^\s*test\( floor on purpose
  full("A.4 historical relay: the pre-#1119 build must fail (full section only)", { timeout: 8 * 60 * 1000 }, async () => {
    await round("A.4 historical relay", {
      source: OLDPROXY,
      args: ["--only", "R9,R12,R16"],
      timeoutMs: 7 * 60 * 1000,
      verify: (code, out) => {
        assert.equal(code, 1, "the pre-#1119 relay must fail the run");
        assert.match(out, /R16 is unverified: the heartbeat stimulus never flowed in this run/, "the old relay is dead by the time R16's case runs, and the check says so instead of guessing");
        assert.match(out, /partial run \(--only R9,R12,R16\)/);
      },
    });
    await round("A.4 historical R16", {
      source: OLDPROXY,
      args: ["--only", "R16"],
      timeoutMs: 60000,
      verify: (code, out) => {
        assert.equal(code, 1, "the pre-#1119 relay must fail the R16 run");
        assert.match(out, /^  FAIL R16 the relay never closed the upstream within 3000 ms after the browser left/m, "R16 is the bug #1119 fixed - the tool must still catch it");
        assert.match(out, /partial run \(--only R16\)/);
      },
    });
  });
  full("A.1 full profile: production timers, --slow, --observations, TLS upstream", { timeout: 11 * 60 * 1000 }, async () => {
    const obsDir = makeObsDir("full-profile");
    // a TLS upstream, so the full profile's mandatory R9.tls is judged in this run too — the
    // trusted pair the relay verifies, and the untrusted pair the check drives a refusal with
    const cert = path.join(TMP, "full-profile-cert.pem");
    const key = path.join(TMP, "full-profile-key.pem");
    const certB = path.join(TMP, "full-profile-cert-b.pem");
    const keyB = path.join(TMP, "full-profile-key-b.pem");
    for (const [c, k] of [[cert, key], [certB, keyB]]) {
      execFileSync(
        "openssl",
        ["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", k, "-out", c, "-days", "2", "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1"],
        { stdio: "pipe" },
      );
    }
    await round("A.1 full", {
      source: INSTRUMENTED,
      fast: false,
      relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obsDir.dir, obsDir.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
      args: ["--slow", "--json", "--observations", obsDir.dir, "--relay-build", BUILD, "--second-sign-in-header", "X-Example-User: person-2", "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
      checkEnv: { RELAY_CHECK_PROFILE: "full" },
      timeoutMs: 10 * 60 * 1000,
      verify: (code, out, ctx) => {
        assert.equal(code, 1, "the connect ceiling cannot be measured without the probe: the run is honestly incomplete");
        const j = parseJson(ctx.stdout, "A.1 full");
        assert.deepEqual(j.incomplete_reasons, ["R9.connect-timer did not pass (UNVERIFIED) — a complete verdict requires it"], "the connect row is mandatory in the full profile (the r4 review's C2 correction): its nonpassing verdict is carried by the report's central did-not-pass loop, not an ad hoc string");
        assert.equal(j.rules.find((r) => r.rule === "R9").status, "SKIP", "R9.tls passes (both halves: bound handshakes and the driven refusal); the timer subproperty is unverified without the probe");
        assert.equal(j.rules.find((r) => r.rule === "R18").status, "PASS");
        assert.equal(j.rules.find((r) => r.rule === "S5").status, "PASS");
        // #1124: the end user's id is fixture-owned in the full profile too — one MANUAL row, nothing judged.
        const r7 = j.rules.find((r) => r.rule === "R7");
        assert.equal(r7.status, "PASS");
        assert.deepEqual(r7.subchecks.map((x) => `${x.id} ${x.status}`), ["R7.closed-set PASS", "R7.end-user MANUAL"]);
      },
    });
  });

  // ---------------------------------------------------------------------------------------------- #1154
  // The driven exchange bound from the fixture's own account (#1154). The fixture's record is an
  // HTTP request it OBSERVED: exactly one correlation that carried the driven request to the
  // untrusted listener names the exchange, and a scanned correlation the trusted listener alone
  // served as another request leaves the window's set (or, with a body the fixture did not keep
  // whole, refuses the binding). A refused handshake leaves the fixture no record, so its line's
  // match to the request is INFERRED, and the verdict chain certifies it only behind both FAIL
  // branches, at one dial with no handshake and no request, by one line the final read of the
  // window shows under the bound correlation (the owner's ruling of 2026-12-01). Fifteen tests,
  // full profile only (#1178 owns the fast profile's time). Every checker copy below is made
  // inside its own test, so a copy's missing anchor fails that test alone and the file still
  // loads on a checker that predates the step (the base comparison runs the guards there).
  const TLS1154_BOTH = path.join(TMP, "standin-certs-both-1154.pem");
  const tls1154Line = (out) => (out.match(/^ {2}(?:PASS|FAIL|UNVERIFIED|SKIP|MANUAL) R9\.tls .*$/m) || ["(no R9.tls line)"])[0];
  const TLS1154_FAIL_UNTRUSTED = /^ {2}FAIL R9\.tls the relay verified the fixture's UNTRUSTED certificate /m;
  const TLS1154_NEVER_BOUND = /^ {2}UNVERIFIED R9\.tls R9\.tls's observation record is not judgeable \(its token's exchange was never bound to its correlation: /m;
  const TLS1154_NEW_TEXTS = /the fixture's own record shows that correlation is another exchange|kept no complete request body to compare|the final read of the untrusted window's log/;
  // One round of the #1154 family: the instrumented relay with a fault (or none), the check in the
  // full profile over R7, R9 and R18 (the omission and re-wear fire at the R18.release write), the
  // trusted pair (or both pairs) in the relay's CA store, and a driver that sees the round's
  // observation directory, relay port and log.
  const tls1154Round = (name, { fault = null, trustBoth = false, exe = CHECK, checkEnv = {}, omitLog = false, relayEnv = {}, during, verify }) => {
    const { cert, key, certB, keyB } = tlsCerts();
    if (trustBoth && !fs.existsSync(TLS1154_BOTH)) fs.writeFileSync(TLS1154_BOTH, fs.readFileSync(cert, "utf8") + fs.readFileSync(certB, "utf8"));
    const obs = makeObsDir(name);
    const log = path.join(TMP, `${slug(name)}-relay.log`);
    let rp;
    return round(name, {
      source: fault ? faultPath(fault) : INSTRUMENTED,
      exe,
      omitLog,
      relayEnv: (relayPort, standInPort) => { rp = relayPort; return { ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: trustBoth ? TLS1154_BOTH : cert, ...relayEnv }; },
      args: ["--only", "R7,R9,R18", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key, "--stand-in-tls-untrusted-cert", certB, "--stand-in-tls-untrusted-key", keyB],
      checkEnv: { RELAY_CHECK_PROFILE: "full", ...checkEnv },
      timeoutMs: 60000,
      during: during ? (_child, { signal } = {}) => during({ obs, rp: () => rp, log, signal }) : undefined,
      verify: (code, out) => {
        assert.equal(code, 1, "a partial run (--only) exits 1");
        return verify(out, { obs, log });
      },
    });
  };
  // The delay fault's marker (the driven record's write is scheduled, held a second) and 150 ms:
  // tls-restore is a control round-trip away, so whatever the driver does next lands inside the
  // checker's scan window and before the scan starts (it waits for the held record).
  const tls1154AfterMarker = async (obs, signal = null) => {
    const deadline = Date.now() + 10000;
    while (!fs.existsSync(path.join(obs.dir, "delayed")) && !signal?.aborted) {
      if (Date.now() > deadline) throw new Error("no driven dial: the delay marker never landed");
      await delay(5, signal);
    }
    if (signal?.aborted) return null;
    await delay(150, signal);
    if (signal?.aborted) return null;
    const driven = JSON.parse(fs.readFileSync(path.join(obs.dir, "tokens.json"), "utf8")).findLast((x) => x.case === "R9.tls-untrusted");
    assert.ok(driven?.token, "the delay marker was published without its driven R9.tls-untrusted token");
    return driven;
  };
  // A genuine second exchange on the driven route, through the relay; the accept header is the
  // browser's own duty (R7.closed-set inspects every API request of the run).
  const tls1154Post = (rp, driven, body, extraHeaders = {}, signal = null) => sendHttpRequest(
    http,
    { host: "127.0.0.1", port: rp, path: driven.request_id.slice(5), method: "POST", headers: { "x-example-user": "person-1", accept: "application/json", "content-type": "application/json", ...extraHeaders }, signal },
    body,
    (res) => res.statusCode,
  );
  const tls1154DrivenCorrelation = (obs) => JSON.parse(fs.readFileSync(path.join(obs.dir, "driven-original.json"), "utf8")).correlation_id;
  const tls1154LogLines = (log) => fs.readFileSync(log, "utf8").split("\n").filter(Boolean);
  const tls1154CorrOf = (line) => { try { return JSON.parse(line).correlation; } catch { return null; } };
  // The driven exchange's own log line, removed (the harness writes the relay's log in this process,
  // so the read and the write are one step between two of its appends).
  const tls1154OmitLine = (obs, log) => {
    const corr = tls1154DrivenCorrelation(obs);
    const lines = tls1154LogLines(log);
    const kept = lines.filter((l) => tls1154CorrOf(l) !== corr);
    assert.equal(kept.length, lines.length - 1, "the driven exchange's own log line was there once, and is removed");
    fs.writeFileSync(log, kept.join("\n") + "\n");
  };
  // The driven exchange's own log line, appended once more (one correlation, two physical lines).
  const tls1154DupLine = (obs, log) => {
    const corr = tls1154DrivenCorrelation(obs);
    const mine = tls1154LogLines(log).filter((l) => tls1154CorrOf(l) === corr);
    assert.equal(mine.length, 1, "the driven exchange's own log line, once");
    fs.appendFileSync(log, mine[0] + "\n");
  };
  const tls1154Records = (obs) => fs.readFileSync(path.join(obs.dir, "records.jsonl"), "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l));
  // The counterexample's driver: a second genuine exchange answers the driven refusal's own status
  // (502) through the trusted listener, then the driven exchange's own line is omitted.
  const tls1154ResidualThenOmit = (body) => async ({ obs, rp, log, signal }) => {
    const driven = await tls1154AfterMarker(obs, signal);
    if (!driven || signal?.aborted) return;
    assert.equal(await tls1154Post(rp(), driven, body, { "x-check-residual": "yes" }, signal), 502, "the second genuine exchange answers 502 through the trusted listener");
    await delay(100, signal);
    if (signal?.aborted) return;
    tls1154OmitLine(obs, log);
  };
  const tls1154OmissionLanded = (obs, rewear) => {
    const om = JSON.parse(fs.readFileSync(path.join(obs.dir, "omission.json"), "utf8"));
    assert.equal(om.rewear, rewear);
    assert.ok(om.earlier, "the second exchange's genuine record was on disk at the release write");
    const corr = tls1154DrivenCorrelation(obs);
    const recs = tls1154Records(obs);
    assert.ok(!recs.some((r) => r.correlation_id === corr), "the driven exchange's own record is omitted");
    assert.equal(recs.filter((r) => r.token === om.driven.token).length, rewear ? 1 : 0, rewear ? "one record wears the driven token: the re-worn copy" : "no record wears the driven token");
  };

  full("TLS qualification guard: a second exchange re-wears the driven token, its line and record omitted (the #1154 counterexample)", { timeout: 120000 }, async () => {
    await tls1154Round("TLS 1154 counterexample", {
      fault: "tls-1154-counterexample",
      during: tls1154ResidualThenOmit("{}"),
      verify: (out, { obs }) => {
        assert.match(out, TLS1154_NEVER_BOUND, `the copy's correlation is the second exchange's: the binding is refused (${tls1154Line(out)})`);
        assert.match(out, /never bound to its correlation: the untrusted window's log scan found one correlation for dashboard .+ completing with status 502, and the fixture's own record shows that correlation is another exchange, served on its trusted listener — the driven exchange's own line is missing\)$/m);
        assert.doesNotMatch(out, /^ {2}(?:PASS|FAIL) R9\.tls /m, "the false accusation never returns, and nothing is certified");
        tls1154OmissionLanded(obs, true);
      },
    });
  });

  full("TLS qualification guard: the same omissions, nothing re-worn (the #1154 omission control)", { timeout: 120000 }, async () => {
    await tls1154Round("TLS 1154 omission control", {
      fault: "tls-1154-omission-control",
      during: tls1154ResidualThenOmit("{}"),
      verify: (out, { obs }) => {
        assert.match(out, /^ {2}UNVERIFIED R9\.tls the relay's refusal of the untrusted certificate is unobserved: the exchange's record shows no TLS refusal to judge$/m, tls1154Line(out));
        tls1154OmissionLanded(obs, false);
      },
    });
  });

  full("TLS qualification guard: a second same-status exchange the fixture served on its trusted listener (the #1154 two-line window)", { timeout: 120000 }, async () => {
    await tls1154Round("TLS 1154 two-line window", {
      fault: "tls-1154-two-line",
      during: async ({ obs, rp, signal }) => {
        const driven = await tls1154AfterMarker(obs, signal);
        if (!driven || signal?.aborted) return;
        assert.equal(await tls1154Post(rp(), driven, "{}", { "x-check-residual": "yes" }, signal), 502, "the second genuine exchange answers 502 through the trusted listener");
      },
      verify: (out) => {
        assert.match(out, /R9\.tls's observation record is not judgeable \(its token's exchange was never bound to its correlation: the untrusted window's log scan found 2 parameters lines for dashboard .+ completing with status 502, and the driver observed exactly one request — which line is that request's own completion cannot be told apart, and an ambiguous association is never over-admitted\)$/m, `the log's own ambiguity refusal runs before the fixture is asked (${tls1154Line(out)})`);
        assert.doesNotMatch(out, /^ {2}(?:PASS|FAIL) R9\.tls /m);
      },
    });
  });

  full("TLS qualification guard: an honest refusal whose log line stands twice (the #1154 duplicate line)", { timeout: 120000 }, async () => {
    await tls1154Round("TLS 1154 duplicate line", {
      fault: "tls-driven-record-delayed",
      during: async ({ obs, log, signal }) => {
        if (!(await tls1154AfterMarker(obs, signal)) || signal?.aborted) return;
        await delay(100, signal);
        if (signal?.aborted) return;
        tls1154DupLine(obs, log);
      },
      verify: (out) => {
        assert.match(out, /^ {2}UNVERIFIED R9\.tls the relay's refusal of the untrusted certificate is unobserved: the final read of the untrusted window's log holds 2 parameters lines for dashboard .+ completing with status 502 under the bound correlation, and the driver observed exactly one request — one request completes on one line, and a refusal is certified only by one line$/m, tls1154Line(out));
      },
    });
  });

  full("TLS qualification guard: the relay trusts both certificates and its line stands twice (the #1154 duplicate line, accepted certificate)", { timeout: 120000 }, async () => {
    await tls1154Round("TLS 1154 duplicate line accepted", {
      fault: "tls-driven-record-delayed",
      trustBoth: true,
      during: async ({ obs, log, signal }) => {
        if (!(await tls1154AfterMarker(obs, signal)) || signal?.aborted) return;
        await delay(100, signal);
        if (signal?.aborted) return;
        tls1154DupLine(obs, log);
      },
      verify: (out) => {
        assert.match(out, TLS1154_FAIL_UNTRUSTED, `a duplicate line never costs the measured FAIL (${tls1154Line(out)})`);
      },
    });
  });

  full("TLS qualification guard: a second request on the untrusted listener only contains the token (the #1154 incidental token)", { timeout: 120000 }, async () => {
    await tls1154Round("TLS 1154 incidental token", {
      fault: "tls-1154-incidental-token",
      trustBoth: true,
      verify: (out) => {
        assert.match(out, TLS1154_FAIL_UNTRUSTED, tls1154Line(out));
      },
    });
  });

  full("TLS qualification guard: the incidental token with the driven line omitted (the #1154 incidental token, line omitted)", { timeout: 120000 }, async () => {
    await tls1154Round("TLS 1154 incidental token line omitted", {
      fault: "tls-1154-incidental-token-delayed",
      trustBoth: true,
      during: async ({ obs, log, signal }) => {
        if (!(await tls1154AfterMarker(obs, signal)) || signal?.aborted) return;
        await delay(100, signal);
        if (signal?.aborted) return;
        tls1154OmitLine(obs, log);
      },
      verify: (out) => {
        assert.match(out, TLS1154_FAIL_UNTRUSTED, `exactly one correlation carried the driven request to the untrusted listener: it names the exchange (${tls1154Line(out)})`);
      },
    });
  });

  full("TLS qualification guard: the exact driven body sent twice, the driven line omitted (the #1154 two exact matches, line omitted)", { timeout: 120000 }, async () => {
    await tls1154Round("TLS 1154 two exact matches line omitted", {
      fault: "tls-1154-two-exact-delayed",
      trustBoth: true,
      during: async ({ obs, log, signal }) => {
        if (!(await tls1154AfterMarker(obs, signal)) || signal?.aborted) return;
        await delay(100, signal);
        if (signal?.aborted) return;
        tls1154OmitLine(obs, log);
      },
      verify: (out) => {
        assert.match(out, /never bound to its correlation: the untrusted window's scan of the relay's log found no parameters line for dashboard .+ pairing with the driven exchange's own response status\)$/m, `two correlations carried the driven request: no single fact names the exchange (${tls1154Line(out)})`);
        assert.doesNotMatch(out, /^ {2}(?:PASS|FAIL) R9\.tls /m);
      },
    });
  });

  full("TLS qualification guard: an exact match beside a trusted record the fixture did not keep whole (the #1154 exact match beside an undecidable record)", { timeout: 120000 }, async () => {
    await tls1154Round("TLS 1154 exact match beside undecidable", {
      fault: "tls-driven-record-delayed",
      trustBoth: true,
      during: async ({ obs, rp, log, signal }) => {
        const driven = await tls1154AfterMarker(obs, signal);
        if (!driven || signal?.aborted) return;
        assert.equal(await tls1154Post(rp(), driven, JSON.stringify({ pad: "x".repeat(70000) }), {}, signal), 200, "the second exchange (a 70,000-byte body) completes through the trusted listener");
        await delay(100, signal);
        if (signal?.aborted) return;
        tls1154OmitLine(obs, log);
      },
      verify: (out) => {
        assert.match(out, TLS1154_FAIL_UNTRUSTED, `one exact match on the untrusted listener outranks the undecidable refusal (${tls1154Line(out)})`);
      },
    });
  });

  full("TLS qualification guard: the counterexample with a body the fixture did not keep whole (the #1154 undecidable body)", { timeout: 120000 }, async () => {
    await tls1154Round("TLS 1154 undecidable body", {
      fault: "tls-1154-counterexample",
      during: tls1154ResidualThenOmit(JSON.stringify({ pad: "x".repeat(70000) })),
      verify: (out, { obs }) => {
        assert.match(out, /never bound to its correlation: the fixture served correlation [0-9a-f-]+ on its trusted listener and kept no complete request body to compare with the driven request — a binding the fixture cannot settle is never guessed\)$/m, tls1154Line(out));
        assert.doesNotMatch(out, /^ {2}(?:PASS|FAIL) R9\.tls /m, "the false accusation never returns, and nothing is certified");
        tls1154OmissionLanded(obs, true);
      },
    });
  });

  full("TLS qualification guard: an honest refusal checked without the relay's log (the #1154 run without a log)", { timeout: 120000 }, async () => {
    await tls1154Round("TLS 1154 run without a log", {
      omitLog: true,
      verify: (out) => {
        assert.match(out, /^ {2}UNVERIFIED R9\.tls R9\.tls's observation record is not judgeable \(its correlation id [0-9a-f-]+ matches no answer this run saw\)$/m, tls1154Line(out));
        assert.doesNotMatch(out, TLS1154_NEW_TEXTS, "without a log nothing of the fixture's account or the final read is spoken");
      },
    });
  });

  full("TLS qualification guard: a refusal is certified only by the one line the final read shows (the #1154 final read)", { timeout: 10 * 60 * 1000 }, async () => {
    // Five checker copies, each replacing ONE expression — the source of the final read — so a
    // disagreement between the scan and the last read of the log is deterministic: nothing races
    // a file. The late replay's signal is a sixth pair in every copy: right after the fixture
    // acknowledges tls-restore (its trusted listener listens again), the copy lets the relay's late
    // replay go and waits for its answer before the fixture is polled — by signal, never a timer.
    const readAnchor = `            const finalText = fs.readFileSync(OPT.logFile).subarray(drivenLogStart).toString("utf8"); // the final read (#1154)`;
    const real = `fs.readFileSync(OPT.logFile).subarray(drivenLogStart).toString("utf8")`;
    const other = `"ffffffff-0000-4000-8000-00000000beef"`;
    const reads = {
      empty: `""`,
      other: `${real}.split([...drivenCorrelations][0] ?? "\\u0000").join(${other})`,
      both: `((t) => t + "\\n" + t.split([...drivenCorrelations][0] ?? "\\u0000").join(${other}))(${real})`,
      dup: `((t) => t + "\\n" + t)(${real})`,
      fail: `(() => { throw new Error("the final read fails (stand-in)"); })()`,
    };
    const signal = [
      `      await controlPost({ cmd: "tls-restore" });\n`,
      `      await controlPost({ cmd: "tls-restore" });
      if (process.env.RELAY_CHECK_1154_LATE === "on") { // TEST-ONLY (#1154 final read): the restore is acknowledged; the late replay goes, and its answer is awaited before the fixture is polled
        fs.writeFileSync(path.join(OPT.observations, "late-go"), "go");
        const lateDeadline = Date.now() + 10000;
        while (!fs.existsSync(path.join(OPT.observations, "late-done")) && Date.now() < lateDeadline) await delay(10);
      }
`,
    ];
    const copies = Object.fromEntries(Object.entries(reads).map(([k, expr]) => [k, checkCopy(`1154-read-${k}`, [signal, [readAnchor, `            const finalText = ${expr}; // STAND-IN (#1154 final read: ${k})`]])]));
    const signalOnly = checkCopy("1154-read-signal", [signal]);
    const seen = {
      empty: /the final read of the untrusted window's log holds no such line — /,
      other: /the final read of the untrusted window's log holds 1 such line\(s\) under 1 correlation id\(s\), none of them the bound one — /,
      both: /the final read of the untrusted window's log holds 2 such line\(s\) under 2 correlation id\(s\), the bound one among them — /,
      dup: /the final read of the untrusted window's log holds 2 parameters lines for dashboard .+ completing with status 502 under the bound correlation, and the driver observed exactly one request — one request completes on one line/,
      fail: /the final read of the untrusted window's log failed — /,
    };
    const lateLanded = (obs) => {
      const done = JSON.parse(fs.readFileSync(path.join(obs.dir, "late-done"), "utf8"));
      const tokens = JSON.parse(fs.readFileSync(path.join(obs.dir, "tokens.json"), "utf8"));
      const token = tokens.findLast((x) => x.case === "R9.tls-untrusted").token;
      const own = tls1154Records(obs).find((r) => r.token === token);
      assert.equal(done.status, 200, "the late replay completed through the trusted listener");
      assert.equal(done.correlation, own.correlation_id, "the late replay rode the driven exchange's own correlation: the fixture then holds a trusted-listener record that IS the driven request (row C2)");
    };
    // Every round runs and is judged on its own; the test fails once, at the end, naming each round
    // that failed and the R9.tls line it printed — so a red shows every copy's verdict, not the first.
    const failures = [];
    const each = async (name, options) => {
      try {
        await tls1154Round(name, options);
      } catch (e) {
        failures.push(String(e.message).split("\n---- check output")[0].replace(/\n/g, " | "));
      }
    };
    const PASS_TLS = /^ {2}PASS R9\.tls the relay completed \d+ verified TLS handshake\(s\) upstream, each bound to an answer this run saw, and refused the fixture's untrusted certificate before any HTTP byte$/m;
    // the controls: the unchanged checker over the honest refusal, the signal-only copy over the late replay
    await each("TLS 1154 final read honest unchanged", { verify: (out) => assert.match(out, PASS_TLS, tls1154Line(out)) });
    await each("TLS 1154 final read late unchanged", {
      fault: "tls-1154-late-replay",
      exe: signalOnly,
      checkEnv: { RELAY_CHECK_1154_LATE: "on" },
      verify: (out, { obs }) => { assert.match(out, PASS_TLS, tls1154Line(out)); lateLanded(obs); },
    });
    for (const [k, exe] of Object.entries(copies)) {
      const judged = (out) => {
        assert.match(out, /^ {2}UNVERIFIED R9\.tls the relay's refusal of the untrusted certificate is unobserved: /m, `${k}: ${tls1154Line(out)}`);
        assert.match(tls1154Line(out), seen[k], `${k}: the sentence says what that read shows`);
        if (k === "both") {
          assert.doesNotMatch(tls1154Line(out), /one correlation|lines .* under the bound correlation, and/, "the two-correlation read never reads as one correlation, nor as both lines under the bound one");
        }
      };
      await each(`TLS 1154 final read honest ${k}`, { exe, verify: (out) => judged(out) });
      await each(`TLS 1154 final read late ${k}`, {
        fault: "tls-1154-late-replay",
        exe,
        checkEnv: { RELAY_CHECK_1154_LATE: "on" },
        verify: (out, { obs }) => { judged(out); lateLanded(obs); },
      });
      await each(`TLS 1154 final read accepted ${k}`, {
        fault: "tls-driven-record-delayed",
        trustBoth: true,
        exe,
        during: async ({ obs, log, signal }) => {
          if (!(await tls1154AfterMarker(obs, signal)) || signal?.aborted) return;
          await delay(100, signal);
          if (signal?.aborted) return;
          tls1154DupLine(obs, log);
        },
        verify: (out) => assert.match(out, TLS1154_FAIL_UNTRUSTED, `${k}: the final read never costs a measured FAIL (${tls1154Line(out)})`),
      });
    }
    assert.deepEqual(failures, [], `${failures.length} of 17 final-read rounds did not read as pinned:\n${failures.join("\n")}`);
  });

  full("TLS qualification guard: the relay dials the fixture twice for the driven request (the #1154 second dial)", { timeout: 120000 }, async () => {
    await tls1154Round("TLS 1154 second dial", {
      fault: "tls-1154-second-dial",
      verify: (out) => {
        assert.match(out, /^ {2}UNVERIFIED R9\.tls the relay's refusal of the untrusted certificate is unobserved: the fixture counted 2 dial\(s\), 0 completed handshake\(s\) and 0 request\(s\) on its untrusted listener in the window, and one refused dial with no handshake and no request is the only count that names this exchange$/m, tls1154Line(out));
        assert.doesNotMatch(out, /cannot be told apart/, "one request, one line: the ambiguity refusal is not what refuses it");
      },
    });
  });

  full("TLS qualification guard: the driven request is dialed to another server the relay does not trust (the #1154 zero dials)", { timeout: 120000 }, async () => {
    const { certB, keyB } = tlsCerts();
    await withSlots(1, async (lease) => {
      const altPort = EXTRA_PORT_BASE + lease.seq;
      lease.ports.push(altPort);
      await assertPortFree(altPort, "zero-dial TLS server");
      let refused = 0;
      const alt = tls.createServer({ cert: fs.readFileSync(certB), key: fs.readFileSync(keyB) }, (sock) => sock.destroy());
      alt.on("tlsClientError", () => { refused++; });
      await new Promise((resolve, reject) => { alt.once("error", reject); alt.listen(altPort, "127.0.0.1", resolve); });
      try {
        await tls1154Round("TLS 1154 zero dials", {
          fault: "tls-1154-elsewhere",
          relayEnv: { RELAY_1154_ALT_ORIGIN: `https://127.0.0.1:${altPort}` },
          verify: (out) => {
            assert.match(out, /^ {2}UNVERIFIED R9\.tls the relay's refusal of the untrusted certificate is unobserved: the relay never dialed the fixture while it presented the untrusted certificate$/m, tls1154Line(out));
            assert.ok(refused >= 1, "the relay's driven dial reached the other server and was refused there");
          },
        });
      } finally {
        await new Promise((resolve) => alt.close(() => resolve()));
      }
    });
  });

  full("TLS qualification mutation red: the fixture's removal cut out, the counterexample is measured (#1154)", { timeout: 120000 }, async () => {
    // Only row C3's removal is cut out: the scanned correlation — the second exchange, which the
    // trusted listener alone served — stays bound, the re-worn copy qualifies, and the verdict
    // measures HTTP the driven exchange never sent: the r9 defect text, where the counterexample's
    // guard pins the refusal.
    const exe = checkCopy("1154-removal-cut", [[
      `              } else { // C3: every record complete, so it is another exchange: the correlation leaves the set (#1154)`,
      `              } else if (false) { // MUTATION (#1154 red): row C3's removal is cut out`,
    ]]);
    await tls1154Round("TLS 1154 counterexample mutated", {
      fault: "tls-1154-counterexample",
      exe,
      during: tls1154ResidualThenOmit("{}"),
      verify: (out, { obs }) => {
        assert.match(out, /^ {2}FAIL R9\.tls the relay sent HTTP upstream after the fixture's untrusted certificate was rejected — it must refuse the handshake before any HTTP byte$/m, tls1154Line(out));
        assert.doesNotMatch(out, /^ {2}(?:UNVERIFIED|PASS) R9\.tls /m, "the guard's own refusal is gone under the mutation");
        tls1154OmissionLanded(obs, true);
      },
    });
  });
}
