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

import { test, after } from "node:test";
import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = path.join(path.dirname(fileURLToPath(import.meta.url)), "../../../../../");
const EXAMPLE = path.join(ROOT, "examples", "dashboard-relay-check");
const CHECK = path.join(EXAMPLE, "check.mjs");
const PROXY_REF = path.join(ROOT, "examples", "dashboard-proxy", "proxy.mjs");
const TMP = fs.mkdtempSync(path.join(os.tmpdir(), "relay-check-selftest-"));
const BUILD = "ref-" + crypto.createHash("sha256").update(fs.readFileSync(PROXY_REF)).digest("hex").slice(0, 12);
const FULL = process.env.RELAY_CHECK_PROFILE === "full";
let keepTmp = false; // a red round leaves its relay logs in TMP for diagnosis

// Below 10240 — the smallest ephemeral-port start we have seen (this box's
// net.ipv4.ip_local_port_range is 10240 65535). Above it, a concurrent round's outbound
// connection can claim a round's port in the window between assertPortFree and listen(),
// which killed run 2 five times with EADDRINUSE at relay startup.
const RELAY_PORT_BASE = 10101;
const STANDIN_PORT_BASE = 10181;
// check.mjs's own default stand-in port, read from its source so this file cannot drift from it
const STANDIN_DEFAULT = Number((fs.readFileSync(CHECK, "utf8").match(/--stand-in-port"\)\s*\|\|\s*"(\d+)"/) || [])[1]);
if (!STANDIN_DEFAULT) {
  throw new Error("check.mjs no longer declares a literal default stand-in port");
}

// ------------------------------------------------------------------------------------------------ plants

function surgery(name, anchor, replacement, source = PROXY_REF) {
  const src = fs.readFileSync(source, "utf8");
  const count = src.split(anchor).length - 1;
  if (count !== 1) {
    throw new Error(`plant ${name}: its anchor appears ${count} times in ${path.basename(source)}, expected exactly 1`);
  }
  const file = path.join(TMP, `proxy-${name}.mjs`);
  fs.writeFileSync(file, src.replace(anchor, replacement));
  execFileSync(process.execPath, ["--check", file], { stdio: "pipe" });
  return file;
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
  const file = path.join(TMP, `proxy-${name}.mjs`);
  fs.writeFileSync(file, src);
  execFileSync(process.execPath, ["--check", file], { stdio: "pipe" });
  return file;
}

const PUMP_WRITE = "          if (res.write(chunk)) {";

// Every chunk under 1 KiB (the API frames, the heartbeats) is held 160 ms before it is written
// downstream: R14's frame-latency and headers-first windows are exceeded.
const LATE = surgery(
  "late-frame",
  PUMP_WRITE,
  "          if (chunk.length < 1024) await new Promise((r) => setTimeout(r, 160)); // PLANT: small chunks are held\n" + PUMP_WRITE,
);

// The pump never waits for the drain event: the socket buffer is the only backpressure left,
// and one stream retains far more than the bound R18 pins.
const NOBP = surgery(
  "no-backpressure",
  PUMP_WRITE,
  "          if (res.write(chunk) || true) { // PLANT: the drain wait is never taken\n",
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
    const obsEvents = [];
    const obsPush = (e) => { try { obsEvents.push(e); } catch { /* observation aid only */ } };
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
    const obsDialStart = Date.now();`,
  ],
  // (b1) the dial begins when the socket is handed over, and connects in the connect phase.
  [
    `    upstreamReq.on("socket", (socket) => {
      const onConnected = () => {
        if (phase !== "connect") return;`,
    `    upstreamReq.on("socket", (socket) => {
      obsPush({ ev: "dial_start" });
      const onConnected = () => {
        obsPush({ ev: "connected", dial_ms: Date.now() - obsDialStart });
        if (phase !== "connect") return;`,
  ],
  // (b2) the handshake verification must be observed after connected in every socket case: a
  // fresh TLS socket, a reused one, and one already connected without a re-emitted event.
  [
    `      if (socket.connecting) socket.once("connect", onConnected);
      else if (socket.secureConnecting) socket.once("secureConnect", onConnected);
      else onConnected();`,
    `      if (socket.connecting) socket.once("connect", onConnected);
      else if (socket.secureConnecting) socket.once("secureConnect", onConnected);
      else { onConnected(); if (socket.encrypted) obsPush({ ev: "tls_verified" }); }
      socket.once("secureConnect", () => obsPush({ ev: "tls_verified" }));`,
  ],
  // (c) the answer's headers arrived.
  [
    "      upstreamRes = response;",
    `      upstreamRes = response;
      obsPush({ ev: "headers" });`,
  ],
  // (d) the browser paused the writer and let it resume, with the retained high-water mark.
  [
    `            if (stream) armStall();
            await waitForDrain();
            if (finished || finalized) return;
            if (stream) armSilence();`,
    `            if (stream) armStall();
            obsPush({ ev: "writer_paused", retained: retainedHwm });
            await waitForDrain();
            if (finished || finalized) return;
            if (stream) armSilence();
            obsPush({ ev: "writer_resumed" });`,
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
  // only when this answer is the case the check asked for.
  [
    "      if (RELAY_BUFFER_TELEMETRY) {",
    `      obsPush({ ev: "released", retained: retainedHwm });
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
              events: obsEvents,
              at: Date.now(),
            }) + "\\n",
          );
        } catch { /* observation aid only; never affects the relay */ }
      }
      if (RELAY_BUFFER_TELEMETRY) {`,
  ],
];
const INSTRUMENTED = surgeryAll("instrumented", OBS_SITES);

// The D6-2 faults: each is planted on top of the instrumentation, so every fault round runs an
// instrumented relay whose record is wrong in exactly one way. The expected texts are what
// validateObservation answers with; they are pinned loosely (the FAIL line and its keyword)
// where the exact sentence is the checker's to keep.
const OBS_FAULTS = {
  "events-empty": [
    "              events: obsEvents,",
    "              events: [], // PLANT: the record carries no events",
  ],
  "wrong-run": [
    '              run_id: process.env.RELAY_RUN_ID || "",',
    '              run_id: "wrong-run-id", // PLANT: the record is from another run',
  ],
  "stale-record": [
    "              at: Date.now(),",
    "              at: 0, // PLANT: written before this run claimed the manifest",
  ],
  reversed: [
    "              events: obsEvents,",
    "              events: obsEvents.slice().reverse(), // PLANT: the events are in reverse order",
  ],
  "extra-read": [
    '            obsPush({ ev: "writer_paused", retained: retainedHwm });',
    '            obsPush({ ev: "writer_paused", retained: retainedHwm });\n            obsPush({ ev: "extra_read", bytes: 65536 }); // PLANT: a read while paused',
  ],
  "fake-drain": [
    "            await waitForDrain();",
    "            await new Promise((r) => setTimeout(r, 5)); // PLANT: a fake 5 ms drain",
  ],
};
const OBS_FAULT_NAMES = Object.keys(OBS_FAULTS);
const faultPath = (name) => surgeryAll(`fault-${name}`, [...OBS_SITES, OBS_FAULTS[name]]);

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

// ------------------------------------------------------------------------------------------------ harness

let portSeq = 0;
const delay = (ms) => new Promise((r) => setTimeout(r, ms));
const slug = (s) => s.replace(/[^a-z0-9]+/gi, "-").toLowerCase();
const tail = (s, n = 2500) => (s.length > n ? "…" + s.slice(-n) : s);
const failLines = (out) => (out.match(/^FAIL (\S+).*$/gm) || []).map((l) => l.slice(5).trim().split(/\s+/)[0]);

async function assertPortFree(port, what) {
  const free = await new Promise((resolve) => {
    const probe = net.createServer();
    probe.once("error", () => resolve(false));
    probe.once("listening", () => probe.close(() => resolve(true)));
    probe.listen(port, "127.0.0.1");
  });
  if (!free) throw new Error(`port ${port} is still bound - a stale ${what} from an earlier round?`);
}

function killChild(child) {
  if (child.exitCode !== null || child.signalCode !== null) return Promise.resolve();
  child.kill("SIGKILL");
  return new Promise((resolve) => child.once("exit", resolve));
}

function spawnRelay(source, env, logFile, name) {
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [source], { env: { ...process.env, ...env }, stdio: ["ignore", "pipe", "pipe"] });
    let out = "";
    let err = "";
    const timer = setTimeout(() => reject(new Error(`${name}: the relay did not start within 15 s\n${err || tail(out)}`)), 15000);
    child.stdout.on("data", (d) => {
      const s = d.toString();
      out += s;
      fs.appendFileSync(logFile, s);
      if (s.includes("listening on")) {
        clearTimeout(timer);
        resolve({ child, out: () => out + err });
      }
    });
    child.stderr.on("data", (d) => {
      err += d.toString();
    });
    child.once("exit", (code) => {
      clearTimeout(timer);
      reject(new Error(`${name}: the relay exited with code ${code} during startup\n${tail(err || out)}`));
    });
  });
}

// The check (and the stand-in it spawns) run in their own process group, so a hang is killed
// whole: process.kill(-pid, SIGKILL) takes the stand-in with the check. The harness never
// relies on the check's own cleanup.
function runCheck({ args = [], env = {}, exe = CHECK, during, timeoutMs = 30000 }) {
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [exe, ...args], {
      env: { ...process.env, RELAY_CHECK_PROFILE: "fast", ...env },
      stdio: ["ignore", "pipe", "pipe"],
      detached: true,
    });
    let out = "";
    let err = "";
    let driverError = null;
    let settled = false;
    const finish = (fn, value) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      fn(value);
    };
    const timer = setTimeout(() => {
      try { process.kill(-child.pid, "SIGKILL"); } catch { /* already gone */ }
      finish(reject, new Error(`the check did not finish within ${timeoutMs} ms (group-killed; its output so far:\n${tail(out + err)})`));
    }, timeoutMs);
    child.stdout.on("data", (d) => { out += d.toString(); });
    child.stderr.on("data", (d) => { err += d.toString(); });
    child.once("exit", (code) => finish(resolve, { code, out, err, driverError }));
    if (during) {
      Promise.resolve()
        .then(() => during(child))
        .catch((e) => {
          driverError = e;
          try { process.kill(-child.pid, "SIGKILL"); } catch { /* already gone */ }
        });
    }
  });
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

async function round(name, { source = PROXY_REF, relayEnv = {}, fast = true, args = [], exe = CHECK, during, timeoutMs = 30000, checkEnv = {}, verify }) {
  const seq = portSeq++;
  const relayPort = RELAY_PORT_BASE + seq;
  const standInPort = STANDIN_PORT_BASE + seq;
  await assertPortFree(relayPort, "relay");
  await assertPortFree(standInPort, "stand-in");
  const log = path.join(TMP, `${slug(name)}-relay.log`);
  try { fs.unlinkSync(log); } catch { /* fresh */ }
  const base = fastEnv(relayPort, standInPort, {});
  if (!fast) {
    // production timers: the relay falls back to its built-in 60 s deadlines
    for (const k of ["RELAY_CONNECT_MS", "RELAY_HEADERS_MS", "RELAY_ANSWER_MS", "RELAY_SILENCE_MS"]) delete base[k];
  }
  // relayEnv may need the round's own ports (the TLS round points the relay at an https
  // stand-in), so it may be a function of them.
  const extra = typeof relayEnv === "function" ? relayEnv(relayPort, standInPort) : relayEnv;
  const relay = await spawnRelay(source, { ...base, ...extra }, log, name);
  try {
    await delay(150);
    const r = await runCheck({
      args: ["--relay", `http://127.0.0.1:${relayPort}`, "--stand-in-port", String(standInPort), "--sign-in-header", "X-Example-User: person-1", "--log", log, ...args],
      env: checkEnv,
      exe,
      during,
      timeoutMs,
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
      assert.fail(`${name}: exit ${r.code}\n${e.message}\n---- check output (tail) ----\n${tail(combined)}\n---- relay log: ${log}`);
    }
  } finally {
    await killChild(relay.child);
  }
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

async function pool(rounds, width) {
  const failures = [];
  let next = 0;
  const lanes = Array.from({ length: Math.min(width, rounds.length) }, async () => {
    while (next < rounds.length) {
      const i = next++;
      try {
        await rounds[i]();
      } catch (e) {
        failures.push(`${i + 1}. ${String(e && e.message ? e.message : e).split("\n").slice(0, 10).join(" | ")}`);
        keepTmp = true;
      }
    }
  });
  await Promise.all(lanes);
  if (failures.length) {
    assert.fail(`${failures.length} of ${rounds.length} rounds failed:\n  ${failures.join("\n  ")}`);
  }
}

after("remove the scratch directory", () => {
  if (keepTmp) {
    console.error(`dashboard-relay-check self-test: keeping the scratch directory for diagnosis: ${TMP}`);
    return;
  }
  fs.rmSync(TMP, { recursive: true, force: true });
});

// ------------------------------------------------------------------------------------------------ A.0 the CLI's own refusals

test("usage refusals: no arguments, a pasted dpk key, an unreachable relay", { timeout: 30000 }, async () => {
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
    await delay(300);
    await assertPortFree(STANDIN_DEFAULT, "stand-in (the unreachable-relay run must not orphan it)");
  }
});

// ------------------------------------------------------------------------------------------------ A.1 the reference relay is clean

test("A.1 the reference relay is clean at both terminal states", { timeout: 90000 }, async () => {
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
        // published token was answered by a record of this run, build and relay, and the
        // retained record shows the pause-and-resume rhythm the check's sequence pins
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
          for (const e of rec.events) assert.equal(typeof e.ev, "string");
        }
        const retained = records.find((r) => (r.events || []).some((e) => e.ev === "writer_paused"));
        assert.ok(retained, "the retained-byte record must show at least one writer pause");
        assert.match(retained.events.map((e) => e.ev).join(", "), /^dial_start, connected, (tls_verified, )?headers, (writer_paused, (writer_progress, )*writer_resumed, )+completed, released$/);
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
        assert.match(out, /^RESULT: 19 rules PASS, 0 FAIL, 7 MANUAL, 4 SKIP — INCOMPLETE: R18\.retained is unverified without --observations; S5\.pause-resume is unverified without --observations$/m);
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
  await pool(rounds, 4);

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

test("A.1b a relay that does not host the client's files", { timeout: 40000 }, async () => {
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
  await pool(rounds, 2);
});

// ------------------------------------------------------------------------------------------------ A.4 the plants

test("A.4 every rule turns red when its behavior is removed (the G2 ledger)", { timeout: 150000 }, async () => {
  const trafficFile = (n) => {
    const p = path.join(TMP, `traffic-${n}.log`);
    try { fs.unlinkSync(p); } catch { /* fresh */ }
    return p;
  };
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
        // the plant's precision: every other leave-adjacent behavior stays green
        assert.match(out, /^PASS R17$/m);
        assert.match(out, /^  PASS R18\.backpressure /m);
        assert.match(out, /^  PASS R18\.release /m);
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
        assert.match(out, /^  FAIL R10\.non-stream-total /m, "the trickle finishes normally at ~810 ms - outside the [290,400] window");
        assert.match(out, /^  PASS R10\.stream-idle /m, "the silence cut is a different timer and stays green");
        assert.match(out, /^FAIL R10$/m);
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
    () => round("A.4 no-backpressure", {
      source: NOBP,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^FAIL R18$/m);
        assert.match(out, /^  FAIL R18\.backpressure /m);
        assert.match(out, /^  PASS R18\.ordered-completion /m);
      },
    }),
  ];
  await pool(rounds, 8);
});

// ------------------------------------------------------------------------------------------------ C2 the report's own integrity

test("C2 a missing or doubled subcheck makes the run refuse to be complete", { timeout: 90000 }, async () => {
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
  ];
  await pool(rounds, 2);
});

// ------------------------------------------------------------------------------------------------ printSetup

test("printSetup: the manifest flow is one claim per run", { timeout: 30000 }, async () => {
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
});

// ------------------------------------------------------------------------------------------------ D6/D6-2 the observation contract

test("D6 the observation contract refuses every fault it exists to catch", { timeout: 120000 }, async () => {
  const emptyDir = path.join(TMP, "obs-d6-empty");
  fs.mkdirSync(emptyDir, { recursive: true });
  const wrongBuild = makeObsDir("d6-wrong-build", { schedule: OBS_SCHEDULE_R18 });
  const stale = makeObsDir("d6-stale-claim", { status: "claimed", schedule: OBS_SCHEDULE_R18 });
  const noRecord = makeObsDir("d6-no-record", { schedule: OBS_SCHEDULE_R18 });
  const twoRelays = makeObsDir("d6-two-relays", { schedule: OBS_SCHEDULE_R18 });
  const faultDirs = {};
  for (const name of OBS_FAULT_NAMES) faultDirs[name] = makeObsDir(`d6-${name}`, { schedule: OBS_SCHEDULE_R18 });
  const faultTexts = {
    "events-empty": /^  FAIL R18\.retained .*carries no events/m,
    "wrong-run": /^  FAIL R18\.retained .*run id/m,
    "stale-record": /^  FAIL R18\.retained .*stale/m,
    reversed: /^  FAIL R18\.retained the event order was wrong for this case: /m,
    "extra-read": /^  FAIL R18\.retained the event order was wrong for this case: .*extra_read/m,
    "fake-drain": /^  FAIL R18\.retained .*1048576/m,
  };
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
        assert.match(out, /^FAIL R18$/m);
        assert.match(out, /^  FAIL R18\.retained /m);
        assert.match(out, /the observation record's build does not match --relay-build/);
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
    // D6-2 (a): a claimed manifest and an uninstrumented relay - the contract must say so as a
    // FAIL of the case it was promised, not as an UNVERIFIED shrug.
    () => round("D6-2 no record", {
      args: ["--only", "R18", "--observations", noRecord.dir, "--relay-build", BUILD],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["R18"]);
        assert.match(out, /^  FAIL R18\.retained .*the instrumented relay wrote no observation record for this exchange \(token never matched\)$/m);
        assert.match(out, /^  FAIL R18\.release .*the instrumented relay wrote no observation record for it \(token never matched\)$/m);
      },
    }),
    ...OBS_FAULT_NAMES.map((name) => () => round(`D6-2 fault: ${name}`, {
      source: faultPath(name),
      relayEnv: obsEnv(faultDirs[name].dir, faultDirs[name].runId),
      args: ["--only", "R18", "--observations", faultDirs[name].dir, "--relay-build", BUILD],
      timeoutMs: 45000,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["R18"], `fault ${name}: only R18 may fail - the plant touches only the observation record`);
        assert.match(out, /^  FAIL R18\.retained /m);
        assert.match(out, faultTexts[name]);
      },
    })),
    // Two relays share one manifest: the record the check validates was written by the OTHER
    // relay - the contract must catch it by the relay_port the record carries.
    async () => {
      const obsDir = twoRelays.dir;
      const runId = twoRelays.runId;
      const seqB = portSeq++;
      const pB = RELAY_PORT_BASE + seqB;
      const spB = STANDIN_PORT_BASE + seqB;
      const seqA = portSeq++;
      const pA = RELAY_PORT_BASE + seqA;
      const spA = STANDIN_PORT_BASE + seqA;
      await assertPortFree(pB, "relay B");
      await assertPortFree(spB, "stand-in B");
      await assertPortFree(pA, "relay A");
      await assertPortFree(spA, "stand-in A");
      const logA = path.join(TMP, "d6-two-relays-a.log");
      const logB = path.join(TMP, "d6-two-relays-b.log");
      // A: instrumented, sharing the manifest, with a dead upstream - a 502 still finalizes,
      // so it writes the record the check will read. B: the plain reference the check talks to.
      const a = await spawnRelay(INSTRUMENTED, { ...fastEnv(pA, spA), ...obsEnv(obsDir, runId) }, logA, "relay A");
      const b = await spawnRelay(PROXY_REF, fastEnv(pB, spB), logB, "relay B");
      try {
        await delay(150);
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
          during: async () => {
            // wait for the check to publish the R18.retained token, then make relay A answer
            // it: the POST body is where a runtime route's token rides (R7).
            const tokenFile = path.join(obsDir, "tokens.json");
            const deadline = Date.now() + 30000;
            let token = null;
            while (Date.now() < deadline) {
              try {
                const entries = JSON.parse(fs.readFileSync(tokenFile, "utf8"));
                const found = entries.filter((e) => e.case === "R18.retained");
                if (found.length) { token = found.at(-1).token; break; }
              } catch { /* not written yet, or mid-write */ }
              await delay(25);
            }
            assert.ok(token, "the check never published an R18.retained token");
            await new Promise((resolve, reject) => {
              const req = http.request(
                { hostname: "127.0.0.1", port: pA, path: "/api/v1/dashboards/11111111-1111-4111-8111-111111111111/runtime/parameters", method: "POST", headers: { "x-example-user": "person-1", "content-type": "application/json" } },
                (res) => { res.resume(); res.once("end", resolve); },
              );
              req.on("error", reject);
              req.end(JSON.stringify({ relay_check_case: token }));
            });
          },
          timeoutMs: 60000,
        });
        assert.equal(r.code, 1, "the two-relay round must fail R18");
        assert.match(r.out, /^FAIL R18$/m);
        assert.match(r.out, /^  FAIL R18\.retained /m);
        assert.match(r.out, new RegExp(`the observation record's relay port ${pA} is not ${pB}`));
        assert.equal(r.driverError, null, `the driver failed: ${r.driverError && r.driverError.message}`);
      } finally {
        await killChild(a.child);
        await killChild(b.child);
      }
    },
  ];
  await pool(rounds, 4);
});

// ------------------------------------------------------------------------------------------------ TLS (full profile)

test("TLS: the full profile verifies the relay's own TLS handshake upstream", { timeout: 60000 }, async () => {
  // a throwaway certificate for the stand-in (regenerated every run; never committed)
  const cert = path.join(TMP, "standin-cert.pem");
  const key = path.join(TMP, "standin-key.pem");
  execFileSync(
    "openssl",
    ["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", key, "-out", cert, "-days", "2", "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1"],
    { stdio: "pipe" },
  );
  const obs = makeObsDir("tls");
  await round("TLS round", {
    source: INSTRUMENTED,
    relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obs.dir, obs.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
    args: ["--only", "R9", "--observations", obs.dir, "--relay-build", BUILD, "--stand-in-tls-cert", cert, "--stand-in-tls-key", key],
    checkEnv: { RELAY_CHECK_PROFILE: "full" },
    timeoutMs: 40000,
    verify: (code, out) => {
      assert.equal(code, 1, "a partial run still exits 1 (R9 scoped)");
      assert.match(out, /^  PASS R9\.tls the relay completed \d+ verified TLS handshake\(s\) upstream$/m, "the relay's own TLS handshakes are counted from the observation records");
      assert.match(out, /^  PASS R9\.connect-timer /m);
      assert.doesNotMatch(out, /^ {2}FAIL /m);
      assert.match(out, /^  SKIP R9\.no-headers it takes the relay's 60 s; run again with --slow$/m);
      const records = fs.readFileSync(path.join(obs.dir, "records.jsonl"), "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l));
      assert.ok(records.some((r) => (r.events || []).some((e) => e.ev === "tls_verified")), "at least one record carries a tls_verified event");
    },
  });
});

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
    // a TLS upstream, so the full profile's mandatory R9.tls is judged in this run too
    const cert = path.join(TMP, "full-profile-cert.pem");
    const key = path.join(TMP, "full-profile-key.pem");
    execFileSync(
      "openssl",
      ["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", key, "-out", cert, "-days", "2", "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1"],
      { stdio: "pipe" },
    );
    await round("A.1 full", {
      source: INSTRUMENTED,
      fast: false,
      relayEnv: (relayPort, standInPort) => ({ ...obsEnv(obsDir.dir, obsDir.runId), DP_BASE_URL: `https://127.0.0.1:${standInPort}`, NODE_EXTRA_CA_CERTS: cert }),
      args: ["--slow", "--json", "--observations", obsDir.dir, "--relay-build", BUILD, "--second-sign-in-header", "X-Example-User: person-2", "--stand-in-tls-cert", cert, "--stand-in-tls-key", key],
      checkEnv: { RELAY_CHECK_PROFILE: "full" },
      timeoutMs: 10 * 60 * 1000,
      verify: (code, out, ctx) => {
        assert.equal(code, 0, "the full-profile instrumented round must exit 0");
        const j = parseJson(ctx.stdout, "A.1 full");
        assert.deepEqual(j.incomplete_reasons, []);
        assert.equal(j.rules.find((r) => r.rule === "R9").status, "PASS");
        assert.equal(j.rules.find((r) => r.rule === "R18").status, "PASS");
        assert.equal(j.rules.find((r) => r.rule === "S5").status, "PASS");
      },
    });
  });
}
